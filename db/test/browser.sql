\set ON_ERROR_STOP on
\getenv test_password TW_BROWSER_PASS
CREATE EXTENSION pgcrypto WITH SCHEMA public;
INSERT INTO tw.account(login,password_hash) VALUES ('viewer',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role)
SELECT tenant_id,account_id,'HQ' FROM tw.tenant CROSS JOIN tw.account
WHERE name IN ('甲企业','乙企业') AND login='viewer';
INSERT INTO tw.region_grant
SELECT tenant_id,account_id,region_id FROM tw.region CROSS JOIN tw.account
WHERE code='E' AND login='viewer';
