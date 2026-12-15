CREATE TABLE tw.tenant (
    tenant_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name text NOT NULL CHECK (btrim(name) <> ''),
    active boolean NOT NULL DEFAULT true
);

CREATE TABLE tw.region (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    region_id uuid NOT NULL DEFAULT gen_random_uuid(),
    code text NOT NULL CHECK (code <> '' AND btrim(code) = code),
    name text NOT NULL CHECK (btrim(name) <> ''),
    PRIMARY KEY (tenant_id, region_id),
    UNIQUE (tenant_id, code)
);

CREATE TABLE tw.store (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL DEFAULT gen_random_uuid(),
    region_id uuid NOT NULL,
    code text NOT NULL CHECK (code <> '' AND btrim(code) = code),
    name text NOT NULL CHECK (btrim(name) <> ''),
    PRIMARY KEY (tenant_id, store_id),
    UNIQUE (tenant_id, code),
    FOREIGN KEY (tenant_id, region_id) REFERENCES tw.region
);
CREATE INDEX store_by_region ON tw.store (tenant_id, region_id);

-- SET LOCAL may leave an empty string after connection reuse.
CREATE FUNCTION tw.current_tenant() RETURNS uuid LANGUAGE sql STABLE AS $$
    SELECT nullif(current_setting('tw.tenant_id', true), '')::uuid
$$;

ALTER TABLE tw.tenant ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.region ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.store ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.tenant USING (tenant_id = tw.current_tenant());
CREATE POLICY region_scope ON tw.region USING (tenant_id = tw.current_tenant());
CREATE POLICY store_scope ON tw.store USING (tenant_id = tw.current_tenant());

GRANT USAGE ON SCHEMA tw TO tw_api, tw_worker;
GRANT SELECT ON tw.tenant, tw.region, tw.store TO tw_api, tw_worker;
GRANT INSERT, UPDATE (name, active) ON tw.tenant TO tw_api;
GRANT INSERT, UPDATE (name, code) ON tw.region TO tw_api;
GRANT INSERT, UPDATE (name, code, region_id) ON tw.store TO tw_api;
