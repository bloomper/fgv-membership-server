-- A link that confirms an existing account's new address, after an administrator changed it (product spec 5.12). It only
-- confirms the address: the account keeps its password, and is never removed because the link was not followed.
ALTER TABLE registration
    ADD COLUMN new_address BOOLEAN NOT NULL DEFAULT FALSE;
