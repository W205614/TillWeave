CREATE OR REPLACE FUNCTION tw.claim_recompute() RETURNS TABLE (
    company uuid, job uuid, attempt uuid, expires timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    chosen uuid;
BEGIN
    -- Lock one tenant at a time. Another worker may have drained it since
    -- the ordering snapshot, or its last job may be locked.
    FOR chosen IN
        SELECT t.tenant_id
        FROM tw.tenant t
        WHERE t.active AND EXISTS (
            SELECT FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
              AND (j.state='queued' OR (j.state='running' AND j.lease_until<=clock_timestamp()))
        )
        AND (SELECT count(*) FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
             AND j.state='running' AND j.lease_until>clock_timestamp()) < 2
        ORDER BY (SELECT max(j.claimed_at) FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
                  AND j.claimed_at IS NOT NULL) NULLS FIRST,t.tenant_id
    LOOP
        PERFORM 1 FROM tw.tenant WHERE tenant_id=chosen AND active FOR UPDATE SKIP LOCKED;
        IF NOT FOUND THEN CONTINUE; END IF;
        IF (SELECT count(*) FROM tw.recompute WHERE tenant_id=chosen
            AND state='running' AND lease_until>clock_timestamp()) >= 2 THEN
            CONTINUE;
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
        IF FOUND THEN RETURN; END IF;
    END LOOP;
END $$;
