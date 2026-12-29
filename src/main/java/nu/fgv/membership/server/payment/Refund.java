/*
 * Copyright 2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nu.fgv.membership.server.payment;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Money of a payment request that was paid back, and the memberships that ended with it.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Entity
@Table(name = "refund")
public class Refund {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long pk;

    @Column(nullable = false, length = 36, unique = true)
    private String id = UUID.randomUUID().toString();

    @Column(name = "request_pk", nullable = false)
    private Long requestPk;

    @Column(name = "refunded_on", nullable = false)
    private LocalDate refundedOn;

    @Column(nullable = false)
    private int amount;

    @Column(nullable = false, length = 500)
    private String note;

    @Column(name = "recorded_by", nullable = false, length = 36)
    private String recordedBy;

    @Column(name = "recorded_at", nullable = false)
    private Instant recordedAt;

    @ElementCollection
    @CollectionTable(name = "refund_membership", joinColumns = @JoinColumn(name = "refund_pk"))
    @Column(name = "membership_id", length = 36)
    private Set<String> endedMembershipIds = new LinkedHashSet<>();

    protected Refund() {
    }

    /**
     * @param endedMembershipIds the memberships that stopped counting with the refund
     */
    public Refund(final Long requestPk, final LocalDate refundedOn, final int amount, final String note, final Set<String> endedMembershipIds,
                  final String recordedBy, final Instant now) {
        this.requestPk = requestPk;
        this.refundedOn = refundedOn;
        this.amount = amount;
        this.note = note;
        this.endedMembershipIds = new LinkedHashSet<>(endedMembershipIds);
        this.recordedBy = recordedBy;
        this.recordedAt = now;
    }

    public String getId() {
        return id;
    }

    public Long getRequestPk() {
        return requestPk;
    }

    public LocalDate getRefundedOn() {
        return refundedOn;
    }

    public int getAmount() {
        return amount;
    }

    public String getNote() {
        return note;
    }

    public String getRecordedBy() {
        return recordedBy;
    }

    public Instant getRecordedAt() {
        return recordedAt;
    }

    public Set<String> getEndedMembershipIds() {
        return Set.copyOf(endedMembershipIds);
    }
}
