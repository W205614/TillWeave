ALTER TABLE tw.member ADD COLUMN can_export boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT export_role CHECK (NOT can_export OR role IN ('HQ','REGION','MANAGER','ANALYST'));
GRANT UPDATE (can_export) ON tw.member TO tw_api;
