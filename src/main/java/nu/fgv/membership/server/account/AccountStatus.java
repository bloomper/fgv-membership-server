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
package nu.fgv.membership.server.account;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.LocalDate;

/**
 * What Medlemskap knows about an account beyond Keycloak (spec 5.14): whether it was disabled for not paying, and
 * whether it is exempt from that. An account without a row is neither.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Entity
@Table(name = "account_status")
public class AccountStatus {

    @Id
    @Column(name = "account_id", length = 36)
    private String accountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "disabled_reason", length = 10)
    private @Nullable DisabledReason disabledReason;

    @Column(name = "disabled_at")
    private @Nullable Instant disabledAt;

    @Column(nullable = false)
    private boolean exempt;

    @Column(name = "exempt_until")
    private @Nullable LocalDate exemptUntil;

    @Column(name = "exempt_note", length = 500)
    private @Nullable String exemptNote;

    @Column(name = "warned_year")
    private @Nullable Integer warnedYear;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected AccountStatus() {
    }

    public AccountStatus(final String accountId, final Instant now) {
        this.accountId = accountId;
        this.updatedAt = now;
    }

    /**
     * @return whether the account is exempt on the day: for good, or until a day that has not passed
     */
    public boolean isExemptOn(final LocalDate day) {
        return exempt && (exemptUntil == null || !day.isAfter(exemptUntil));
    }

    /**
     * @param until the last day, or null for good
     */
    public void exempt(final @Nullable LocalDate until, final @Nullable String note, final Instant now) {
        this.exempt = true;
        this.exemptUntil = until;
        this.exemptNote = note;
        this.updatedAt = now;
    }

    public void notExempt(final Instant now) {
        this.exempt = false;
        this.exemptUntil = null;
        this.exemptNote = null;
        this.updatedAt = now;
    }

    public void disabled(final DisabledReason reason, final Instant now) {
        this.disabledReason = reason;
        this.disabledAt = now;
        this.updatedAt = now;
    }

    /**
     * The warning before the payment deadline was sent for the year.
     */
    public void warned(final int year, final Instant now) {
        this.warnedYear = year;
        this.updatedAt = now;
    }

    public boolean wasWarned(final int year) {
        return warnedYear != null && warnedYear == year;
    }

    public void enabled(final Instant now) {
        this.disabledReason = null;
        this.disabledAt = null;
        this.updatedAt = now;
    }

    public String getAccountId() {
        return accountId;
    }

    public @Nullable DisabledReason getDisabledReason() {
        return disabledReason;
    }

    public @Nullable Instant getDisabledAt() {
        return disabledAt;
    }

    public boolean isExempt() {
        return exempt;
    }

    public @Nullable LocalDate getExemptUntil() {
        return exemptUntil;
    }

    public @Nullable String getExemptNote() {
        return exemptNote;
    }
}
