CREATE TABLE tw.notice_read (
    tenant_id uuid NOT NULL,
    recipient_id uuid NOT NULL,
    alert_id uuid NOT NULL,
    version integer NOT NULL,
    kind text NOT NULL CHECK (kind IN ('assigned','overdue','day','week')),
    read_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,recipient_id,alert_id,version,kind),
    FOREIGN KEY (tenant_id,recipient_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,alert_id,version) REFERENCES tw.handling
);
ALTER TABLE tw.notice_read ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.notice_read USING (tenant_id=tw.current_tenant());
GRANT SELECT, INSERT (tenant_id,recipient_id,alert_id,version,kind) ON tw.notice_read TO tw_api;
