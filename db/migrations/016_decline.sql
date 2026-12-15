CREATE TABLE tw.decline_rule (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    effective_on date NOT NULL DEFAULT DATE '0001-01-01',
    drop_bps integer NOT NULL DEFAULT 2000 CHECK (drop_bps BETWEEN 1 AND 10000),
    min_orders integer NOT NULL DEFAULT 30 CHECK (min_orders>0),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,effective_on)
);
INSERT INTO tw.decline_rule(tenant_id) SELECT tenant_id FROM tw.tenant;
CREATE FUNCTION tw.seed_decline_rule() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    INSERT INTO tw.decline_rule(tenant_id) VALUES (NEW.tenant_id);
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION tw.seed_decline_rule() FROM PUBLIC;
CREATE TRIGGER default_rule AFTER INSERT ON tw.tenant
    FOR EACH ROW EXECUTE FUNCTION tw.seed_decline_rule();

-- A decline is always store-wide net sales vs the same window one week earlier.
CREATE TABLE tw.decline (
    tenant_id uuid NOT NULL,
    alert_id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    source text NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (ends_at>starts_at),
    PRIMARY KEY (tenant_id,alert_id),
    UNIQUE (tenant_id,store_id,source,starts_at,ends_at),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store
);
CREATE TABLE tw.decline_evidence (
    tenant_id uuid NOT NULL,
    alert_id uuid NOT NULL,
    revision integer NOT NULL CHECK (revision>0),
    current_id uuid NOT NULL,
    baseline_id uuid NOT NULL,
    effective_on date NOT NULL,
    conclusion text NOT NULL CHECK (conclusion IN ('active','pending','withdrawn')),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,alert_id,revision),
    UNIQUE (tenant_id,alert_id,current_id,baseline_id,effective_on),
    FOREIGN KEY (tenant_id,alert_id) REFERENCES tw.decline,
    FOREIGN KEY (tenant_id,current_id) REFERENCES tw.metric_version,
    FOREIGN KEY (tenant_id,baseline_id) REFERENCES tw.metric_version,
    FOREIGN KEY (tenant_id,effective_on) REFERENCES tw.decline_rule
);
ALTER TABLE tw.decline_rule ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.decline ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.decline_evidence ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.decline_rule USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.decline USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.decline_evidence USING (tenant_id=tw.current_tenant());
GRANT SELECT ON tw.decline_rule,tw.decline,tw.decline_evidence TO tw_worker,tw_api;
GRANT INSERT ON tw.decline,tw.decline_evidence TO tw_worker;

-- A new input invalidates both periods immediately, before a replacement is ready.
CREATE VIEW tw.latest_decline WITH (security_invoker=true) AS
SELECT d.*,e.revision,e.current_id,e.baseline_id,e.effective_on,e.recorded_at,
       CASE WHEN m.generation<>c.generation THEN 'pending' ELSE e.conclusion END AS conclusion
FROM tw.decline d
JOIN tw.input_clock c USING(tenant_id,store_id)
CROSS JOIN LATERAL (
    SELECT * FROM tw.decline_evidence ev
    WHERE ev.tenant_id=d.tenant_id AND ev.alert_id=d.alert_id
    ORDER BY ev.revision DESC LIMIT 1
) e
JOIN tw.metric_version m ON m.tenant_id=d.tenant_id AND m.version_id=e.current_id;
GRANT SELECT ON tw.latest_decline TO tw_api;
