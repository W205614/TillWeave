CREATE TABLE tw.primary_source (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    version integer NOT NULL CHECK (version>0),
    effective_date date NOT NULL,
    source text NOT NULL CHECK (source ~ '^[A-Za-z0-9_-]{1,80}$'),
    inventory text NOT NULL CHECK (inventory IN ('NONE','SNAPSHOT','CHANGES')),
    actor_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,store_id,version),
    UNIQUE (tenant_id,store_id,effective_date),
    FOREIGN KEY (tenant_id,store_id) REFERENCES tw.store,
    FOREIGN KEY (tenant_id,actor_id) REFERENCES tw.member
);
ALTER TABLE tw.primary_source ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.primary_source USING (tenant_id=tw.current_tenant());
GRANT SELECT,INSERT ON tw.primary_source TO tw_api;
GRANT SELECT (tenant_id,store_id,version,effective_date,source) ON tw.primary_source TO tw_worker;

-- Historical assignments invalidate this store's publications. Future days cannot yet be published.
CREATE TRIGGER source_clock AFTER INSERT ON tw.primary_source
    FOR EACH ROW WHEN (NEW.effective_date <= (clock_timestamp() AT TIME ZONE 'Asia/Shanghai')::date)
    EXECUTE FUNCTION tw.advance_clock();

-- The endorsement belongs to the publication, never to an old snapshot or to a different source.
ALTER TABLE tw.metric_version ADD COLUMN primary_version integer,
    ADD FOREIGN KEY (tenant_id,store_id,primary_version) REFERENCES tw.primary_source;
CREATE FUNCTION tw.bind_primary_source() RETURNS trigger
LANGUAGE plpgsql SET search_path=pg_catalog,pg_temp AS $$
BEGIN
    SELECT CASE WHEN source=NEW.source THEN version END INTO NEW.primary_version
    FROM tw.primary_source
    WHERE tenant_id=NEW.tenant_id AND store_id=NEW.store_id
      AND effective_date<=(NEW.starts_at AT TIME ZONE 'Asia/Shanghai')::date
    ORDER BY effective_date DESC LIMIT 1;
    RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION tw.bind_primary_source() FROM PUBLIC;
CREATE TRIGGER bind_primary_source BEFORE INSERT ON tw.metric_version
    FOR EACH ROW EXECUTE FUNCTION tw.bind_primary_source();

-- Keep fixture provenance distinct. A new declaration must never certify an earlier ordinary snapshot.
CREATE FUNCTION tw.has_change_series(publication uuid, article text) RETURNS boolean
LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
    WITH observations AS (
        SELECT e.sku=article chosen,e.occurred_at=m.starts_at opening,e.units,
               m.primary_version IS NULL AND c.delivery_id IS NOT NULL AS fixture,
               p.inventory='CHANGES' AND p.created_at<=m.starts_at
                   AND jsonb_exists(m.result->'deliveries',e.delivery_id::text) AS configured,
               (m.result->>'inventory_rows')::bigint expected
        FROM tw.version_event e JOIN tw.metric_version m USING(tenant_id,store_id,version_id)
        LEFT JOIN tw.continuous_inventory c USING(tenant_id,delivery_id)
        LEFT JOIN tw.primary_source p ON p.tenant_id=m.tenant_id AND p.store_id=m.store_id
            AND p.version=m.primary_version
        WHERE m.version_id=publication AND e.kind='inventory'
            AND m.result#>>'{sources,inventory,posted}'='true'
    )
    SELECT coalesce(bool_or(chosen AND opening) AND (
        bool_and(fixture) FILTER (WHERE chosen) OR
        (bool_and(configured IS TRUE) AND count(*)=max(expected)
            AND count(DISTINCT units) FILTER (WHERE chosen)>1)
    ),false) FROM observations
$$;
REVOKE ALL ON FUNCTION tw.has_change_series(uuid,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.has_change_series(uuid,text) TO tw_api;
