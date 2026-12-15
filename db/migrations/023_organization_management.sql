ALTER TABLE tw.store ADD COLUMN statistics_start date;
GRANT UPDATE (statistics_start) ON tw.store TO tw_api;

ALTER TABLE tw.audit ADD COLUMN request_digest bytea, ADD COLUMN result_version bigint;
CREATE UNIQUE INDEX audit_change ON tw.audit(tenant_id,actor_id,request_id)
    WHERE request_digest IS NOT NULL;
