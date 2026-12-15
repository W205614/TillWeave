-- Calendar changes, partial arrivals and successful postings all invalidate a calculation.
CREATE TABLE tw.input_clock (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    generation bigint NOT NULL DEFAULT 0,
    PRIMARY KEY (tenant_id,store_id),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store
);
INSERT INTO tw.input_clock(tenant_id,store_id) SELECT tenant_id,store_id FROM tw.store;

CREATE FUNCTION tw.advance_clock() RETURNS trigger
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    location uuid;
BEGIN
    IF TG_TABLE_NAME IN ('delivery_part','posting') THEN
        SELECT store_id INTO STRICT location FROM tw.delivery
        WHERE tenant_id=NEW.tenant_id AND delivery_id=NEW.delivery_id;
    ELSE
        location := NEW.store_id;
    END IF;
    INSERT INTO tw.input_clock(tenant_id,store_id,generation)
    VALUES (NEW.tenant_id,location,1)
    ON CONFLICT (tenant_id,store_id) DO UPDATE SET generation=tw.input_clock.generation+1;
    RETURN NULL;
END $$;
REVOKE ALL ON FUNCTION tw.advance_clock() FROM PUBLIC;

CREATE TRIGGER store_clock AFTER INSERT ON tw.store
    FOR EACH ROW EXECUTE FUNCTION tw.advance_clock();
CREATE TRIGGER calendar_clock AFTER INSERT ON tw.store_calendar
    FOR EACH ROW EXECUTE FUNCTION tw.advance_clock();
CREATE TRIGGER delivery_clock AFTER INSERT ON tw.delivery
    FOR EACH ROW EXECUTE FUNCTION tw.advance_clock();
CREATE TRIGGER part_clock AFTER INSERT ON tw.delivery_part
    FOR EACH ROW EXECUTE FUNCTION tw.advance_clock();
CREATE TRIGGER posting_clock AFTER INSERT ON tw.posting
    FOR EACH ROW EXECUTE FUNCTION tw.advance_clock();

CREATE FUNCTION tw.lock_generation(location uuid) RETURNS bigint
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    SELECT generation FROM tw.input_clock
    WHERE tenant_id=tw.current_tenant() AND store_id=location FOR SHARE
$$;
REVOKE ALL ON FUNCTION tw.lock_generation(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.lock_generation(uuid) TO tw_worker;

CREATE TABLE tw.metric_version (
    tenant_id uuid NOT NULL,
    version_id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    source text NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL CHECK (ends_at>starts_at),
    definition integer NOT NULL,
    generation bigint NOT NULL,
    result jsonb NOT NULL,
    published_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,version_id),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store,
    UNIQUE (tenant_id,store_id,source,starts_at,ends_at,definition,generation)
);
ALTER TABLE tw.input_clock ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.metric_version ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.input_clock USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.metric_version USING (tenant_id=tw.current_tenant());
GRANT SELECT ON tw.input_clock, tw.metric_version TO tw_worker,tw_api;
GRANT INSERT ON tw.metric_version TO tw_worker;

CREATE VIEW tw.latest_metric WITH (security_invoker=true) AS
SELECT DISTINCT ON (tenant_id,store_id,source,starts_at,ends_at,definition)
    m.*, m.generation<>c.generation AS stale
FROM tw.metric_version m JOIN tw.input_clock c USING (tenant_id,store_id)
ORDER BY tenant_id,store_id,source,starts_at,ends_at,definition,m.generation DESC;
GRANT SELECT ON tw.latest_metric TO tw_api,tw_worker;
