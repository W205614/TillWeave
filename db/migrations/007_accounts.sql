-- Global identities only. Organization membership is a separate tenant concern.
CREATE TABLE tw.account (
    account_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    login text NOT NULL UNIQUE CHECK (login ~ '^[a-z0-9_.-]{3,64}$'),
    password_hash text NOT NULL,
    active boolean NOT NULL DEFAULT true,
    platform_admin boolean NOT NULL DEFAULT false
);

CREATE FUNCTION tw.login_account(identifier text)
RETURNS TABLE (password_hash text,active boolean)
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    SELECT a.password_hash,a.active FROM tw.account a WHERE login=identifier
$$;
CREATE FUNCTION tw.active_account(identifier text) RETURNS uuid
LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog,pg_temp AS $$
    SELECT account_id FROM tw.account WHERE login=identifier AND active
$$;
REVOKE ALL ON FUNCTION tw.login_account(text), tw.active_account(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION tw.login_account(text), tw.active_account(text) TO tw_api;
