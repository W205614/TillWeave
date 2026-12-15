CREATE TABLE tw.recompute (
    tenant_id uuid NOT NULL,
    job_id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    source text NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (ends_at>starts_at),
    generation bigint NOT NULL,
    definition integer NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    state text NOT NULL DEFAULT 'queued'
        CHECK (state IN ('queued','running','succeeded','failed','stale')),
    attempt_id uuid,
    lease_until timestamptz,
    claimed_at timestamptz,
    version_id uuid,
    PRIMARY KEY (tenant_id,job_id),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store,
    FOREIGN KEY (tenant_id,version_id) REFERENCES tw.metric_version,
    CHECK ((state='running') = (lease_until IS NOT NULL)),
    CHECK ((state='succeeded') = (version_id IS NOT NULL))
);
CREATE UNIQUE INDEX one_calculation ON tw.recompute
    (tenant_id,store_id,source,starts_at,ends_at,generation,definition)
    WHERE state IN ('queued','running','succeeded');
CREATE INDEX ready_jobs ON tw.recompute (tenant_id,created_at) WHERE state IN ('queued','running');
CREATE INDEX last_claim ON tw.recompute (tenant_id,claimed_at DESC) WHERE claimed_at IS NOT NULL;
ALTER TABLE tw.recompute ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.recompute USING (tenant_id=tw.current_tenant());
GRANT INSERT (tenant_id,store_id,source,starts_at,ends_at,generation,definition),
      UPDATE (state,lease_until,version_id), SELECT ON tw.recompute TO tw_worker;

-- Serialize only the claim step per tenant. No organization or financial rows leave this function.
CREATE FUNCTION tw.claim_recompute() RETURNS TABLE (
    company uuid, job uuid, attempt uuid, expires timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    chosen uuid;
BEGIN
    SELECT t.tenant_id INTO chosen
    FROM tw.tenant t
    WHERE t.active AND EXISTS (
        SELECT FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
          AND (j.state='queued' OR (j.state='running' AND j.lease_until<=clock_timestamp()))
    )
    AND (SELECT count(*) FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
         AND j.state='running' AND j.lease_until>clock_timestamp()) < 2
    ORDER BY (SELECT max(j.claimed_at) FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
              AND j.claimed_at IS NOT NULL) NULLS FIRST,t.tenant_id
    LIMIT 1 FOR UPDATE OF t SKIP LOCKED;

    IF chosen IS NULL OR (SELECT count(*) FROM tw.recompute WHERE tenant_id=chosen
                          AND state='running' AND lease_until>clock_timestamp()) >= 2 THEN
        RETURN;
    END IF;
    RETURN QUERY
        UPDATE tw.recompute j SET state='running',attempt_id=gen_random_uuid(),
            lease_until=clock_timestamp()+interval '2 minutes',claimed_at=clock_timestamp()
        WHERE j.tenant_id=chosen AND j.job_id=(
            SELECT q.job_id FROM tw.recompute q
            WHERE q.tenant_id=chosen
              AND (q.state='queued' OR (q.state='running' AND q.lease_until<=clock_timestamp()))
            ORDER BY q.created_at,q.job_id LIMIT 1 FOR UPDATE SKIP LOCKED
        )
        RETURNING j.tenant_id,j.job_id,j.attempt_id,j.lease_until;
END $$;
REVOKE ALL ON FUNCTION tw.claim_recompute() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.claim_recompute() TO tw_worker;
