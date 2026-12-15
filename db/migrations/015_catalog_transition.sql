CREATE INDEX observation_sku ON tw.observation(tenant_id,sku_id,store_id)
    WHERE sku_id IS NOT NULL;

-- Retroactive changes must invalidate affected publications without mutating their evidence.
CREATE FUNCTION tw.catalog_changed() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    shop uuid;
BEGIN
    FOR shop IN SELECT DISTINCT o.store_id
        FROM tw.observation o JOIN tw.delivery d USING(tenant_id,delivery_id)
        WHERE o.tenant_id=NEW.tenant_id AND o.sku_id=NEW.sku_id
          AND (d.manifest->>'end')::timestamptz > NEW.effective_at
        ORDER BY o.store_id
    LOOP
        UPDATE tw.input_clock SET generation=generation+1
        WHERE tenant_id=NEW.tenant_id AND store_id=shop;
    END LOOP;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION tw.catalog_changed() FROM PUBLIC;
CREATE TRIGGER catalog_clock AFTER INSERT ON tw.sku_version
    FOR EACH ROW EXECUTE FUNCTION tw.catalog_changed();

CREATE TABLE tw.catalog_transition (
    tenant_id uuid NOT NULL,
    version_id uuid NOT NULL,
    sku_id uuid NOT NULL,
    effective_at timestamptz NOT NULL,
    PRIMARY KEY (tenant_id,version_id,sku_id,effective_at),
    FOREIGN KEY (tenant_id,version_id) REFERENCES tw.metric_version,
    FOREIGN KEY (tenant_id,sku_id,effective_at) REFERENCES tw.sku_version
);
ALTER TABLE tw.catalog_transition ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.catalog_transition USING (tenant_id=tw.current_tenant());
GRANT INSERT ON tw.catalog_transition TO tw_worker;
GRANT SELECT ON tw.catalog_transition TO tw_api;
