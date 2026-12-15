CREATE FUNCTION tw.linkable_account(identifier uuid) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    SELECT account_id FROM tw.account WHERE account_id=identifier AND active AND NOT platform_admin FOR SHARE
$$;
REVOKE ALL ON FUNCTION tw.linkable_account(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.linkable_account(uuid) TO tw_api;
