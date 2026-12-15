CREATE TABLE tw.inquiry_run (
    tenant_id uuid NOT NULL,
    inquiry_id uuid NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    cancelled boolean NOT NULL DEFAULT false,
    result jsonb,
    PRIMARY KEY (tenant_id,inquiry_id),
    FOREIGN KEY (tenant_id,inquiry_id) REFERENCES tw.inquiry
);
ALTER TABLE tw.inquiry_run ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.inquiry_run USING (tenant_id=tw.current_tenant());
GRANT SELECT, INSERT (tenant_id,inquiry_id), UPDATE (cancelled,result) ON tw.inquiry_run TO tw_api;
