-- Each link names the exact immutable observation that contributed to a publication.
CREATE TABLE tw.event_link (
    tenant_id uuid NOT NULL,
    version_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    kind text NOT NULL,
    event_key text NOT NULL,
    sale_at timestamptz,
    catalog_at timestamptz,
    PRIMARY KEY (tenant_id,version_id,kind,event_key),
    FOREIGN KEY (tenant_id,version_id) REFERENCES tw.metric_version,
    FOREIGN KEY (tenant_id,delivery_id,kind,event_key) REFERENCES tw.observation
);
ALTER TABLE tw.event_link ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.event_link USING (tenant_id=tw.current_tenant());
GRANT INSERT,SELECT ON tw.event_link TO tw_worker;

-- The API may read linked observations only. Filter the tenant explicitly as the view owner.
CREATE VIEW tw.version_event WITH (security_barrier=true) AS
SELECT m.tenant_id,m.version_id,m.store_id,o.delivery_id,o.revision,o.kind,o.event_key,o.order_id,
       o.occurred_at,o.amount_fen,o.units,e.sale_at,s.code AS sku,v.name,v.category,v.on_sale,
       o.occurred_at >= m.starts_at AND o.occurred_at < m.ends_at AS in_window
FROM tw.event_link e
JOIN tw.metric_version m USING (tenant_id,version_id)
JOIN tw.observation o USING (tenant_id,delivery_id,kind,event_key,store_id,source)
LEFT JOIN tw.sku s ON s.tenant_id=o.tenant_id AND s.sku_id=o.sku_id
LEFT JOIN tw.sku_version v ON v.tenant_id=o.tenant_id AND v.sku_id=o.sku_id AND v.effective_at=e.catalog_at
WHERE m.tenant_id=tw.current_tenant();
GRANT SELECT ON tw.version_event TO tw_api,tw_worker;
