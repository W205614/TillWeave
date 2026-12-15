CREATE TABLE tw.member (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    account_id uuid NOT NULL REFERENCES tw.account,
    role text NOT NULL CHECK (role IN ('ADMIN','HQ','REGION','ANALYST','MANAGER','DATA','AUDITOR')),
    active boolean NOT NULL DEFAULT true,
    PRIMARY KEY (tenant_id,account_id)
);
CREATE INDEX member_by_account ON tw.member(account_id,tenant_id);
CREATE TABLE tw.audit (
    tenant_id uuid NOT NULL REFERENCES tw.tenant,
    event_id uuid NOT NULL DEFAULT gen_random_uuid(),
    actor_id uuid NOT NULL REFERENCES tw.account,
    action text NOT NULL,
    target uuid NOT NULL,
    happened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (tenant_id,event_id)
);
ALTER TABLE tw.member ENABLE ROW LEVEL SECURITY;
ALTER TABLE tw.audit ENABLE ROW LEVEL SECURITY;
CREATE POLICY tenant_scope ON tw.member USING (tenant_id=tw.current_tenant());
CREATE POLICY tenant_scope ON tw.audit USING (tenant_id=tw.current_tenant());
GRANT SELECT, INSERT, UPDATE (active,role) ON tw.member TO tw_api;
GRANT SELECT, INSERT ON tw.audit TO tw_api;

CREATE FUNCTION tw.platform_actor(identifier text) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    SELECT account_id FROM tw.account WHERE login=identifier AND active AND platform_admin FOR SHARE
$$;

-- New tenant administrators cannot replace credentials of existing accounts.
CREATE FUNCTION tw.register_account(identifier text, encoded text) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    INSERT INTO tw.account(login,password_hash) VALUES (identifier,encoded) RETURNING account_id
$$;
REVOKE ALL ON FUNCTION tw.platform_actor(text),tw.register_account(text,text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.platform_actor(text),tw.register_account(text,text) TO tw_api;
