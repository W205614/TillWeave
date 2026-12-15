ALTER TABLE tw.member
    ADD COLUMN can_assign boolean NOT NULL DEFAULT false,
    ADD COLUMN can_handle boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT handling_role CHECK (
        NOT (can_assign OR can_handle) OR role IN ('HQ','REGION','ANALYST')
    );
GRANT UPDATE (can_assign,can_handle) ON tw.member TO tw_api;
GRANT EXECUTE ON FUNCTION tw.lock_generation(uuid) TO tw_api;

CREATE TABLE tw.handling (
    tenant_id uuid NOT NULL,
    alert_id uuid NOT NULL,
    version integer NOT NULL CHECK (version>0),
    evidence integer NOT NULL,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    operation text NOT NULL CHECK (operation IN ('ASSIGN','CONFIRM','RESOLVE','DISMISS','CORRECT')),
    status text NOT NULL CHECK (status IN ('OPEN','CONFIRMED','RESOLVED','DISMISSED')),
    owner_id uuid NOT NULL,
    note text NOT NULL CHECK (length(note)<=500),
    effective_at timestamptz,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,alert_id,version),
    UNIQUE (tenant_id,alert_id,actor_id,request_id),
    FOREIGN KEY (tenant_id,actor_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,owner_id) REFERENCES tw.member,
    FOREIGN KEY (tenant_id,alert_id,evidence) REFERENCES tw.decline_evidence,
    CHECK ((status='RESOLVED')=(effective_at IS NOT NULL)),
    CHECK (operation IN ('ASSIGN','CONFIRM') OR btrim(note)<>'')
);
ALTER TABLE tw.handling ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.handling USING (tenant_id=tw.current_tenant());
GRANT SELECT, INSERT ON tw.handling TO tw_api;

-- Only expose eligible handlers for the selected tenant and store.
CREATE FUNCTION tw.handlers(location uuid) RETURNS TABLE (id uuid, login text)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    SELECT a.account_id,a.login FROM tw.account a
    JOIN tw.member m USING(account_id)
    JOIN tw.store s USING(tenant_id)
    WHERE m.tenant_id=tw.current_tenant() AND s.store_id=location
      AND a.active AND m.active AND (m.role='MANAGER' OR m.can_handle)
      AND (EXISTS (SELECT FROM tw.store_grant g WHERE g.tenant_id=m.tenant_id
                   AND g.account_id=a.account_id AND g.store_id=s.store_id)
        OR EXISTS (SELECT FROM tw.region_grant g WHERE g.tenant_id=m.tenant_id
                   AND g.account_id=a.account_id AND g.region_id=s.region_id))
    ORDER BY a.login FOR SHARE OF m,a
$$;
REVOKE ALL ON FUNCTION tw.handlers(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.handlers(uuid) TO tw_api;
