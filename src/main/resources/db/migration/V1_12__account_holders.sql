-- A membership is held by a spexare or by an account (a Keycloak user id), never both (spec 4.1). Someone who is not a
-- spexare has support memberships held by their account, and is never put into Spexregister for it. Payment requests
-- follow their memberships; a revival's request has neither.
ALTER TABLE membership
    MODIFY spexare_id CHAR(36) NULL,
    ADD COLUMN account_id CHAR(36) NULL,
    ADD CONSTRAINT uq_membership_account_type_year UNIQUE (account_id, type, membership_year),
    ADD CONSTRAINT ck_membership_holder CHECK ((spexare_id IS NULL) <> (account_id IS NULL));

ALTER TABLE payment_request
    ADD COLUMN account_id CHAR(36) NULL,
    ADD CONSTRAINT ck_payment_request_holder CHECK (spexare_id IS NULL OR account_id IS NULL);

CREATE INDEX ix_payment_request_account ON payment_request (account_id, created_at);
