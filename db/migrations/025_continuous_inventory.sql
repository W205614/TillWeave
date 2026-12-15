-- The fixture loader records provenance at initial acceptance. Old deliveries stay unclassified.
CREATE TABLE tw.continuous_inventory (
    tenant_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,delivery_id),
    FOREIGN KEY (tenant_id,delivery_id) REFERENCES tw.delivery
);
ALTER TABLE tw.continuous_inventory ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.continuous_inventory USING (tenant_id=tw.current_tenant());
GRANT SELECT ON tw.continuous_inventory TO tw_api,tw_worker;
GRANT INSERT ON tw.continuous_inventory TO tw_worker;
