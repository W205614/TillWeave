ALTER TABLE tw.member ADD COLUMN can_import boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT import_role CHECK (NOT can_import OR role='DATA');
GRANT UPDATE (can_import) ON tw.member TO tw_api;

CREATE TABLE tw.upload (
    tenant_id uuid NOT NULL,
    upload_id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    requested_by uuid NOT NULL,
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    state text NOT NULL DEFAULT 'queued'
        CHECK (state IN ('queued','running','waiting','succeeded','rejected','failed')),
    claimed_at timestamptz,
    lease_until timestamptz,
    attempt_id uuid,
    result jsonb,
    PRIMARY KEY (tenant_id,upload_id),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store,
    FOREIGN KEY (tenant_id,requested_by) REFERENCES tw.member(tenant_id,account_id),
    CHECK ((state='running') = (lease_until IS NOT NULL))
);
CREATE UNIQUE INDEX upload_dedup ON tw.upload (tenant_id,store_id,digest)
    WHERE state IN ('queued','running','waiting','succeeded');
CREATE INDEX upload_by_store ON tw.upload (tenant_id,store_id,created_at DESC);
CREATE INDEX upload_queue ON tw.upload (tenant_id,created_at) WHERE state IN ('queued','running');

CREATE TABLE tw.upload_file (
    tenant_id uuid NOT NULL,
    upload_id uuid NOT NULL,
    filename text NOT NULL,
    digest text NOT NULL CHECK (digest ~ '^[0-9a-f]{64}$'),
    content bytea CHECK (octet_length(content)<=16777216),
    PRIMARY KEY (tenant_id,upload_id,filename),
    FOREIGN KEY (tenant_id,upload_id) REFERENCES tw.upload
);
ALTER TABLE tw.upload ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.upload_file ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.upload USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.upload_file USING (tenant_id=tw.current_tenant());
GRANT SELECT ON tw.upload TO tw_api,tw_worker;
GRANT INSERT (tenant_id,store_id,requested_by,digest) ON tw.upload TO tw_api;
GRANT INSERT ON tw.upload_file TO tw_api;
GRANT SELECT,UPDATE (content) ON tw.upload_file TO tw_worker;
GRANT UPDATE (state,lease_until,result) ON tw.upload TO tw_worker;

-- Serialize uploads within a tenant while allowing other tenants to proceed.
CREATE FUNCTION tw.claim_upload() RETURNS TABLE (
    company uuid, job uuid, attempt uuid, expires timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    chosen uuid;
BEGIN
    SELECT t.tenant_id INTO chosen FROM tw.tenant t
    WHERE t.active AND EXISTS (SELECT FROM tw.upload j WHERE j.tenant_id=t.tenant_id
        AND (j.state='queued' OR (j.state='running' AND j.lease_until<=clock_timestamp())))
    AND NOT EXISTS (SELECT FROM tw.upload j WHERE j.tenant_id=t.tenant_id
        AND j.state='running' AND j.lease_until>clock_timestamp())
    ORDER BY (SELECT max(j.claimed_at) FROM tw.upload j WHERE j.tenant_id=t.tenant_id) NULLS FIRST,
             t.tenant_id LIMIT 1 FOR UPDATE OF t SKIP LOCKED;
    IF chosen IS NULL OR EXISTS (SELECT FROM tw.upload WHERE tenant_id=chosen
            AND state='running' AND lease_until>clock_timestamp()) THEN
        RETURN;
    END IF;
    RETURN QUERY UPDATE tw.upload j SET state='running',claimed_at=clock_timestamp(),
            lease_until=clock_timestamp()+interval '5 minutes',attempt_id=gen_random_uuid()
        WHERE j.tenant_id=chosen AND j.upload_id=(
            SELECT q.upload_id FROM tw.upload q WHERE q.tenant_id=chosen
              AND (q.state='queued' OR (q.state='running' AND q.lease_until<=clock_timestamp()))
            ORDER BY q.created_at,q.upload_id LIMIT 1 FOR UPDATE SKIP LOCKED)
        RETURNING j.tenant_id,j.upload_id,j.attempt_id,j.lease_until;
END $$;
REVOKE ALL ON FUNCTION tw.claim_upload() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.claim_upload() TO tw_worker;

CREATE FUNCTION tw.may_process(actor uuid, location uuid, operation text) RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    PERFORM 1 FROM tw.member WHERE tenant_id=tw.current_tenant() AND account_id=actor FOR SHARE;
    RETURN EXISTS (
        SELECT FROM tw.member m JOIN tw.account a USING(account_id)
        JOIN tw.tenant t USING(tenant_id)
        JOIN tw.store s USING(tenant_id)
        JOIN tw.region r USING(tenant_id,region_id)
        WHERE m.tenant_id=tw.current_tenant() AND m.account_id=actor AND s.store_id=location
          AND m.role='DATA' AND CASE operation WHEN 'import' THEN m.can_import
              WHEN 'recompute' THEN m.can_recompute ELSE false END
          AND a.active AND m.active AND t.active AND s.active AND r.active
          AND (EXISTS (SELECT FROM tw.store_grant g WHERE g.tenant_id=m.tenant_id
                       AND g.account_id=actor AND g.store_id=location)
            OR EXISTS (SELECT FROM tw.region_grant g WHERE g.tenant_id=m.tenant_id
                       AND g.account_id=actor AND g.region_id=s.region_id))
        FOR SHARE OF m,a,t,s,r
    );
END $$;
REVOKE ALL ON FUNCTION tw.may_process(uuid,uuid,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.may_process(uuid,uuid,text) TO tw_worker;


CREATE OR REPLACE FUNCTION tw.may_recompute(actor uuid, location uuid) RETURNS boolean
LANGUAGE sql SET search_path = pg_catalog, pg_temp AS $$
    SELECT tw.may_process(actor,location,'recompute')
$$;
