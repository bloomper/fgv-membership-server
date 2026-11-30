-- A new account approved with "ask them to pay" waits here until a membership of its holder (the spexare it was linked
-- to, or the account itself) counts; then it gets the default access of the membership's kind (spec 5.12).
CREATE TABLE pending_approval
(
    account_id CHAR(36)    NOT NULL PRIMARY KEY,
    spexare_id CHAR(36)    NULL,
    notify     BOOLEAN     NOT NULL DEFAULT TRUE,
    created_by VARCHAR(36) NOT NULL,
    created_at DATETIME(6) NOT NULL
);

CREATE INDEX ix_pending_approval_spexare ON pending_approval (spexare_id);

-- Accounts that follow payment (spec 5.14): why an account was disabled, and whether it is exempt from the rule
CREATE TABLE account_status
(
    account_id      CHAR(36)     NOT NULL PRIMARY KEY,
    disabled_reason VARCHAR(10)  NULL,
    disabled_at     DATETIME(6)  NULL,
    exempt          BOOLEAN      NOT NULL DEFAULT FALSE,
    exempt_until    DATE         NULL,
    exempt_note     VARCHAR(500) NULL,
    warned_year     INT          NULL,
    updated_at      DATETIME(6)  NOT NULL
);
