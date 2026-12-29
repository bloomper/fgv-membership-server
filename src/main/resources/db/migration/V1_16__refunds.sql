-- Money that was paid back, by hand: this only remembers it (product spec 5.4). A refund belongs to a request that was paid
-- and says which of its memberships ended with it; none when only what was paid too much went back.
CREATE TABLE refund
(
    pk          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    id          CHAR(36)     NOT NULL,
    request_pk  BIGINT       NOT NULL,
    refunded_on DATE         NOT NULL,
    amount      INT          NOT NULL,
    note        VARCHAR(500) NOT NULL,
    recorded_by VARCHAR(36)  NOT NULL,
    recorded_at DATETIME(6)  NOT NULL,
    CONSTRAINT uq_refund_id UNIQUE (id),
    CONSTRAINT fk_refund_request FOREIGN KEY (request_pk) REFERENCES payment_request (pk)
);

CREATE INDEX ix_refund_recorded ON refund (recorded_at);

CREATE TABLE refund_membership
(
    refund_pk     BIGINT   NOT NULL,
    membership_id CHAR(36) NOT NULL,
    PRIMARY KEY (refund_pk, membership_id),
    CONSTRAINT fk_refund_membership_refund FOREIGN KEY (refund_pk) REFERENCES refund (pk)
);
