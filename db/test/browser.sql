\set ON_ERROR_STOP on
\getenv test_password TW_BROWSER_PASS
CREATE EXTENSION pgcrypto WITH SCHEMA public;
UPDATE tw.account SET password_hash=public.crypt(:'test_password',public.gen_salt('bf',10))
WHERE login IN ('daily_reader','daily_selector','daily_peer','period_reader','period_manager','region_reader');
UPDATE tw.member m SET can_export=a.login='daily_reader',can_import=a.login='daily_peer'
FROM tw.account a WHERE m.account_id=a.account_id AND a.login IN ('daily_reader','daily_peer')
    AND m.tenant_id='d0000000-0000-0000-0000-000000000030';
INSERT INTO tw.account(login,password_hash) VALUES ('viewer',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_export)
SELECT tenant_id,account_id,'HQ',name='甲企业' FROM tw.tenant CROSS JOIN tw.account
WHERE name IN ('甲企业','乙企业') AND login='viewer';
INSERT INTO tw.region_grant
SELECT tenant_id,account_id,region_id FROM tw.region CROSS JOIN tw.account
WHERE code='E' AND login='viewer';

INSERT INTO tw.account(login,password_hash) VALUES ('planner',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_configure_rules)
SELECT tenant_id,account_id,'DATA',true FROM tw.tenant CROSS JOIN tw.account
WHERE name='甲企业' AND login='planner';

INSERT INTO tw.account(login,password_hash)
SELECT name,public.crypt(:'test_password',public.gen_salt('bf',10)) FROM unnest(ARRAY['captain','dispatcher']) AS name;
INSERT INTO tw.member(tenant_id,account_id,role,can_assign)
SELECT tenant_id,account_id,CASE WHEN login='captain' THEN 'MANAGER' ELSE 'HQ' END,login='dispatcher'
FROM tw.tenant CROSS JOIN tw.account WHERE name='甲企业' AND login IN ('captain','dispatcher');
INSERT INTO tw.store_grant
SELECT tenant_id,account_id,store_id FROM tw.store JOIN tw.member USING(tenant_id) JOIN tw.account USING(account_id)
WHERE code='A' AND login IN ('captain','dispatcher');

INSERT INTO tw.account(login,password_hash) VALUES ('auditor',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role)
SELECT tenant_id,account_id,'AUDITOR' FROM tw.tenant CROSS JOIN tw.account
WHERE name='甲企业' AND login='auditor';

UPDATE tw.store SET name='=1+2' WHERE code='C';
INSERT INTO tw.account(login,password_hash) VALUES ('exporter',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_export)
SELECT tenant_id,account_id,'MANAGER',true FROM tw.store CROSS JOIN tw.account
WHERE code='C' AND login='exporter';
INSERT INTO tw.store_grant
SELECT tenant_id,account_id,store_id FROM tw.store CROSS JOIN tw.account
WHERE code='C' AND login='exporter';

INSERT INTO tw.account(login,password_hash) VALUES ('operator',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_recompute)
SELECT tenant_id,account_id,'DATA',true FROM tw.store CROSS JOIN tw.account
WHERE code='B' AND login='operator';
INSERT INTO tw.store_grant
SELECT tenant_id,account_id,store_id FROM tw.store CROSS JOIN tw.account
WHERE code='B' AND login='operator';

INSERT INTO tw.account(login,password_hash) VALUES ('uploader',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_import)
SELECT tenant_id,account_id,'DATA',true FROM tw.store CROSS JOIN tw.account
WHERE code='B' AND login='uploader';
INSERT INTO tw.store_grant
SELECT tenant_id,account_id,store_id FROM tw.store CROSS JOIN tw.account
WHERE code='B' AND login='uploader';

INSERT INTO tw.account(login,password_hash) VALUES ('organizer',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role)
SELECT tenant_id,account_id,'ADMIN' FROM tw.tenant CROSS JOIN tw.account
WHERE name IN ('甲企业','乙企业') AND login='organizer';

INSERT INTO tw.account(login,password_hash) VALUES ('publisher',public.crypt(:'test_password',public.gen_salt('bf',10)));
INSERT INTO tw.member(tenant_id,account_id,role,can_publish_targets)
SELECT tenant_id,account_id,'HQ',true FROM tw.tenant CROSS JOIN tw.account
WHERE name='目标企业' AND login='publisher';
INSERT INTO tw.store_grant
SELECT tenant_id,account_id,store_id FROM tw.store JOIN tw.member USING(tenant_id)
JOIN tw.account USING(account_id) WHERE login='publisher';
