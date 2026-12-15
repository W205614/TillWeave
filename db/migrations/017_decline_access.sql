ALTER TABLE tw.member ADD COLUMN can_configure_rules boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT configure_role CHECK (NOT can_configure_rules OR role='DATA');
GRANT UPDATE (can_configure_rules) ON tw.member TO tw_api;

ALTER TABLE tw.decline_rule ADD COLUMN rule_id uuid NOT NULL DEFAULT gen_random_uuid(),
    ADD UNIQUE (tenant_id,rule_id);
GRANT INSERT (tenant_id,effective_on,drop_bps,min_orders) ON tw.decline_rule TO tw_api;
CREATE INDEX publication_time ON tw.metric_version(tenant_id,starts_at DESC);
