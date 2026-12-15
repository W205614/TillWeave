CREATE TABLE tw.inquiry (
    tenant_id uuid NOT NULL,
    inquiry_id uuid NOT NULL DEFAULT gen_random_uuid(),
    actor_id uuid NOT NULL,
    previous_id uuid,
    scope jsonb NOT NULL,
    opened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,inquiry_id),
    FOREIGN KEY (tenant_id,actor_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,previous_id) REFERENCES tw.inquiry
);
ALTER TABLE tw.inquiry ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.inquiry USING (tenant_id=tw.current_tenant());
GRANT SELECT,INSERT (tenant_id,actor_id,previous_id,scope) ON tw.inquiry TO tw_api;
