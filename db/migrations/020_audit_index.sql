ALTER TABLE tw.audit ADD COLUMN request_id uuid;
CREATE INDEX audit_timeline ON tw.audit(tenant_id,happened_at DESC,event_id DESC);
CREATE INDEX audit_target ON tw.audit(tenant_id,target);
CREATE INDEX audit_request ON tw.audit(tenant_id,request_id) WHERE request_id IS NOT NULL;
