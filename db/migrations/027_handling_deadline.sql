ALTER TABLE tw.handling
    ADD COLUMN deadline timestamptz,
    ADD COLUMN deadline_action text NOT NULL DEFAULT 'KEEP',
    ADD CONSTRAINT handling_deadline_action CHECK (
        deadline_action='KEEP' OR
        (operation='ASSIGN' AND
         ((deadline_action='SET' AND deadline IS NOT NULL) OR
          (deadline_action='CLEAR' AND deadline IS NULL)))
    );
