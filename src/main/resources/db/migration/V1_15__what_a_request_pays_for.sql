-- What a request pays for is kept with the request: whether each of its memberships is for life. The membership itself is
-- shared by every request for the same holder and year, so it cannot say what one of them bought.
ALTER TABLE payment_request_membership
    ADD COLUMN lifetime BOOLEAN NOT NULL DEFAULT FALSE;

-- Requests made before this are taken to pay for what their membership says now. Two that can both still be paid and share
-- a membership are left as they are, for the treasurer to cancel the wrong one (the README has the query that finds them).
UPDATE payment_request_membership p JOIN membership m ON m.id = p.membership_id
SET p.lifetime = m.lifetime;

CREATE INDEX ix_payment_request_membership_membership ON payment_request_membership (membership_id);
