CREATE TABLE tw.window_selection (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    business_date date NOT NULL,
    revision integer NOT NULL CHECK (revision>0),
    source text NOT NULL,
    source_version integer NOT NULL,
    calendar_revision integer NOT NULL,
    definition integer NOT NULL,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    reason text NOT NULL CHECK (btrim(reason)<>'' AND length(reason)<=500),
    selected_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,store_id,business_date,revision),
    FOREIGN KEY (tenant_id,store_id,business_date,calendar_revision) REFERENCES tw.store_calendar,
    FOREIGN KEY (tenant_id,store_id,source_version) REFERENCES tw.primary_source,
    FOREIGN KEY (tenant_id,actor_id) REFERENCES tw.member
);
CREATE TABLE tw.window_choice (
    tenant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    business_date date NOT NULL,
    revision integer NOT NULL,
    version_id uuid NOT NULL,
    selected boolean NOT NULL,
    PRIMARY KEY (tenant_id,store_id,business_date,revision,version_id),
    FOREIGN KEY (tenant_id,store_id,business_date,revision) REFERENCES tw.window_selection,
    FOREIGN KEY (tenant_id,version_id) REFERENCES tw.metric_version
);
ALTER TABLE tw.window_selection ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.window_choice ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.window_selection USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.window_choice USING (tenant_id=tw.current_tenant());
GRANT SELECT,INSERT (tenant_id,store_id,business_date,revision,source,source_version,
    calendar_revision,definition,actor_id,request_id,reason) ON tw.window_selection TO tw_api;
GRANT SELECT,INSERT ON tw.window_choice TO tw_api;

-- A change of input generation alone may preserve the decision, but changed observations may not.
CREATE FUNCTION tw.same_evidence(previous uuid, current_version uuid) RETURNS boolean
LANGUAGE sql STABLE SET search_path=pg_catalog,pg_temp AS $$
    SELECT EXISTS (
        SELECT FROM tw.metric_version a JOIN tw.metric_version b
        USING (tenant_id,store_id,source,definition,starts_at,ends_at)
        WHERE a.version_id=previous AND b.version_id=current_version
          AND a.primary_version=b.primary_version AND a.result=b.result
          AND NOT EXISTS (
              SELECT FROM tw.version_event e WHERE version_id IN (previous,current_version)
              GROUP BY to_jsonb(e)-'version_id' HAVING count(*)<>2
          )
          AND NOT EXISTS (
              SELECT FROM tw.catalog_transition c WHERE version_id IN (previous,current_version)
              GROUP BY sku_id,effective_at HAVING count(*)<>2
          )
    )
$$;
REVOKE ALL ON FUNCTION tw.same_evidence(uuid,uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.same_evidence(uuid,uuid) TO tw_api;
