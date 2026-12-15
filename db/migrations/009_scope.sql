CREATE TABLE tw.region_grant (
    tenant_id uuid NOT NULL,
    account_id uuid NOT NULL,
    region_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,account_id,region_id),
    FOREIGN KEY (tenant_id,account_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,region_id) REFERENCES tw.region
);
CREATE TABLE tw.store_grant (
    tenant_id uuid NOT NULL,
    account_id uuid NOT NULL,
    store_id uuid NOT NULL,
    PRIMARY KEY (tenant_id,account_id,store_id),
    FOREIGN KEY (tenant_id,account_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store
);
ALTER TABLE tw.region_grant ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.store_grant ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.region_grant USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.store_grant USING (tenant_id=tw.current_tenant());
GRANT SELECT,INSERT,DELETE ON tw.region_grant,tw.store_grant TO tw_api;
CREATE FUNCTION tw.companies(identifier text) RETURNS TABLE (id uuid, name text)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    SELECT t.tenant_id,t.name FROM tw.account a JOIN tw.member m USING (account_id)
    JOIN tw.tenant t USING (tenant_id)
    WHERE a.login=identifier AND a.active AND m.active AND t.active
    ORDER BY t.name,t.tenant_id
$$;
GRANT EXECUTE ON FUNCTION tw.companies(text) TO tw_api;
REVOKE ALL ON FUNCTION tw.companies(text) FROM PUBLIC;
