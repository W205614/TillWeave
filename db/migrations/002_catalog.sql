ALTER TABLE tw.region ADD COLUMN active boolean NOT NULL DEFAULT true;
ALTER TABLE tw.store ADD COLUMN active boolean NOT NULL DEFAULT true;
GRANT UPDATE (active) ON tw.region, tw.store TO tw_api;

CREATE TABLE tw.sku (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    sku_id uuid NOT NULL DEFAULT gen_random_uuid(),
    code text NOT NULL CHECK (code <> '' AND btrim(code) = code),
    PRIMARY KEY (tenant_id, sku_id),
    UNIQUE (tenant_id, code)
);

CREATE TABLE tw.sku_version (
    tenant_id uuid NOT NULL,
    sku_id uuid NOT NULL,
    effective_at timestamptz NOT NULL,
    name text NOT NULL CHECK (btrim(name) <> ''),
    category text NOT NULL CHECK (btrim(category) <> ''),
    on_sale boolean NOT NULL,
    PRIMARY KEY (tenant_id, sku_id, effective_at),
    FOREIGN KEY (tenant_id, sku_id) REFERENCES tw.sku
);

-- Preserve the full shift, including its identity across midnight.
CREATE TABLE tw.store_calendar (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    business_date date NOT NULL,
    revision integer NOT NULL CHECK (revision > 0),
    region_id uuid NOT NULL,
    shift_hours tstzrange[] NOT NULL,
    PRIMARY KEY (tenant_id, store_id, business_date, revision),
    FOREIGN KEY (tenant_id, store_id) REFERENCES tw.store,
    FOREIGN KEY (tenant_id, region_id) REFERENCES tw.region
);

CREATE FUNCTION tw.valid_shifts(shifts tstzrange[], d date) RETURNS boolean
LANGUAGE sql IMMUTABLE AS $$
    SELECT coalesce(array_ndims(shifts), 1) = 1 AND NOT EXISTS (
        SELECT FROM (
            SELECT s, lag(upper(s)) OVER (ORDER BY pos) AS prior_end
            FROM unnest(shifts) WITH ORDINALITY AS hours(s, pos)
        ) ordered
        WHERE s IS NULL OR isempty(s) OR lower(s) < prior_end
           OR NOT lower_inc(s) OR upper_inc(s) OR upper_inf(s)
           OR NOT isfinite(lower(s)) OR NOT isfinite(upper(s))
           OR lower(s) >= (d+1)::timestamp AT TIME ZONE 'Asia/Shanghai'
           OR upper(s) <= d::timestamp AT TIME ZONE 'Asia/Shanghai'
    )
$$;
ALTER TABLE tw.store_calendar ADD CHECK (tw.valid_shifts(shift_hours, business_date));

ALTER TABLE tw.sku ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.sku_version ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.store_calendar ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.sku USING (tenant_id = tw.current_tenant());
CREATE POLICY tenant_scope ON tw.sku_version USING (tenant_id = tw.current_tenant());
CREATE POLICY tenant_scope ON tw.store_calendar USING (tenant_id = tw.current_tenant());

CREATE VIEW tw.calendar_day WITH (security_invoker = true) AS
SELECT DISTINCT ON (tenant_id, store_id, business_date)
    tenant_id, store_id, business_date, revision, region_id, shift_hours,
    coalesce((SELECT range_agg(s) FROM unnest(shift_hours) s), '{}') * tstzmultirange(tstzrange(
        business_date::timestamp AT TIME ZONE 'Asia/Shanghai',
        (business_date+1)::timestamp AT TIME ZONE 'Asia/Shanghai', '[)'
    )) AS open_hours
FROM tw.store_calendar
ORDER BY tenant_id, store_id, business_date, revision DESC;

GRANT SELECT ON tw.sku, tw.sku_version, tw.store_calendar, tw.calendar_day TO tw_worker, tw_api;
GRANT INSERT ON tw.sku, tw.sku_version, tw.store_calendar TO tw_api;
