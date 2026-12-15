CREATE TABLE tw.delivery (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    source text NOT NULL,
    batch text NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    digest text NOT NULL,
    manifest jsonb NOT NULL,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, delivery_id),
    FOREIGN KEY (tenant_id, store_id) REFERENCES tw.store,
    UNIQUE (tenant_id, store_id, source, batch, revision)
);

CREATE TABLE tw.delivery_part (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    filename text NOT NULL,
    digest text NOT NULL,
    content bytea NOT NULL,
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id, delivery_id, filename),
    FOREIGN KEY (tenant_id, delivery_id) REFERENCES tw.delivery
);

CREATE TABLE tw.delivery_error (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    attempt_id uuid NOT NULL DEFAULT gen_random_uuid(),
    received_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    manifest_digest text NOT NULL,
    filename text NOT NULL,
    row_number integer NOT NULL,
    reason text NOT NULL,
    PRIMARY KEY (tenant_id, attempt_id)
);

ALTER TABLE tw.delivery ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.delivery_part ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.delivery_error ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.delivery USING (tenant_id = tw.current_tenant());
CREATE POLICY tenant_scope ON tw.delivery_part USING (tenant_id = tw.current_tenant());
CREATE POLICY tenant_scope ON tw.delivery_error USING (tenant_id = tw.current_tenant());
GRANT SELECT, INSERT ON tw.delivery, tw.delivery_part, tw.delivery_error TO tw_worker;

-- Hold status stable until commit without granting UPDATE on organization tables.
CREATE FUNCTION tw.lock_active_store(store_code text) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT s.store_id FROM tw.tenant t
    JOIN tw.store s USING (tenant_id)
    JOIN tw.region r USING (tenant_id, region_id)
    WHERE t.tenant_id = tw.current_tenant() AND s.code = store_code
      AND t.active AND r.active AND s.active
    FOR SHARE OF t, s, r
$$;
REVOKE ALL ON FUNCTION tw.lock_active_store(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.lock_active_store(text) TO tw_worker;
