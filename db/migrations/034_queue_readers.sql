-- Serialize claimers across both queues without excluding report readers.
-- The tenant share lock still prevents deactivation during the lease grant.
CREATE OR REPLACE FUNCTION tw.claim_recompute() RETURNS TABLE (
    company uuid, job uuid, attempt uuid, expires timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    chosen uuid;
    last_claim timestamptz;
BEGIN
    FOR chosen,last_claim IN
        SELECT t.tenant_id,(SELECT max(j.claimed_at) FROM tw.recompute j
                            WHERE j.tenant_id=t.tenant_id AND j.claimed_at IS NOT NULL) AS recent
        FROM tw.tenant t
        WHERE t.active AND EXISTS (
            SELECT FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
              AND (j.state='queued' OR (j.state='running' AND j.lease_until<=clock_timestamp()))
        )
        AND (SELECT count(*) FROM tw.recompute j WHERE j.tenant_id=t.tenant_id
             AND j.state='running' AND j.lease_until>clock_timestamp()) < 2
        ORDER BY recent NULLS FIRST,t.tenant_id
    LOOP
        IF NOT pg_try_advisory_xact_lock(hashtextextended('tw.claim:' || chosen::text,0)) THEN
            CONTINUE;
        END IF;
        PERFORM 1 FROM tw.tenant WHERE tenant_id=chosen AND active FOR SHARE SKIP LOCKED;
        IF NOT FOUND THEN CONTINUE; END IF;
        -- A competing claim can commit between sorting and taking the lock.
        -- Do not use that stale priority to grant both slots ahead of another tenant.
        IF last_claim IS DISTINCT FROM (SELECT max(claimed_at) FROM tw.recompute
                                        WHERE tenant_id=chosen AND claimed_at IS NOT NULL)
            OR (SELECT count(*) FROM tw.recompute WHERE tenant_id=chosen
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

CREATE OR REPLACE FUNCTION tw.claim_upload() RETURNS TABLE (
    company uuid, job uuid, attempt uuid, expires timestamptz
)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    chosen uuid;
BEGIN
    FOR chosen IN
        SELECT t.tenant_id FROM tw.tenant t
        WHERE t.active AND EXISTS (SELECT FROM tw.upload j WHERE j.tenant_id=t.tenant_id
            AND (j.state='queued' OR (j.state='running' AND j.lease_until<=clock_timestamp())))
        AND NOT EXISTS (SELECT FROM tw.upload j WHERE j.tenant_id=t.tenant_id
            AND j.state='running' AND j.lease_until>clock_timestamp())
        ORDER BY (SELECT max(j.claimed_at) FROM tw.upload j WHERE j.tenant_id=t.tenant_id) NULLS FIRST,
                 t.tenant_id
    LOOP
        IF NOT pg_try_advisory_xact_lock(hashtextextended('tw.claim:' || chosen::text,0)) THEN
            CONTINUE;
        END IF;
        PERFORM 1 FROM tw.tenant WHERE tenant_id=chosen AND active FOR SHARE SKIP LOCKED;
        IF NOT FOUND THEN CONTINUE; END IF;
        IF EXISTS (SELECT FROM tw.upload WHERE tenant_id=chosen
                   AND state='running' AND lease_until>clock_timestamp()) THEN
            CONTINUE;
        END IF;

        RETURN QUERY UPDATE tw.upload j SET state='running',claimed_at=clock_timestamp(),
                lease_until=clock_timestamp()+interval '5 minutes',attempt_id=gen_random_uuid()
            WHERE j.tenant_id=chosen AND j.upload_id=(
                SELECT q.upload_id FROM tw.upload q WHERE q.tenant_id=chosen
                  AND (q.state='queued' OR (q.state='running' AND q.lease_until<=clock_timestamp()))
                ORDER BY q.created_at,q.upload_id LIMIT 1 FOR UPDATE SKIP LOCKED)
            RETURNING j.tenant_id,j.upload_id,j.attempt_id,j.lease_until;
        IF FOUND THEN RETURN; END IF;
    END LOOP;
END $$;
