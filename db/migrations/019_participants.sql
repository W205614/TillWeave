-- Only resolve accounts already recorded in the selected tenant's handling history.
CREATE FUNCTION tw.participants(alert uuid) RETURNS TABLE (id uuid, login text)
LANGUAGE sql SECURITY DEFINER SET search_path=pg_catalog,pg_temp AS $$
    SELECT a.account_id,a.login FROM tw.account a JOIN (
        SELECT actor_id FROM tw.handling WHERE tenant_id=tw.current_tenant() AND alert_id=alert
        UNION SELECT owner_id FROM tw.handling WHERE tenant_id=tw.current_tenant() AND alert_id=alert
    ) p ON a.account_id=p.actor_id
$$;
REVOKE ALL ON FUNCTION tw.participants(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.participants(uuid) TO tw_api;
