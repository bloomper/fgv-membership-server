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
package nu.fgv.membership.server.approval;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import nu.fgv.membership.server.membership.Holder;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A new account approved with <em>ask them to pay</em>: it waits for a membership of its holder (the spexare it was
 * linked to, or else the account itself) to count, and then gets the default access of that membership's kind.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Entity
@Table(name = "pending_approval")
public class PendingApproval {

    @Id
    @Column(name = "account_id", length = 36)
    private String accountId;

    @Column(name = "spexare_id", length = 36)
    private @Nullable String spexareId;

    @Column(nullable = false)
    private boolean notify;

    @Column(name = "created_by", nullable = false, length = 36)
    private String createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PendingApproval() {
    }

    /**
     * @param notify whether the user is emailed when the access comes
     */
    public PendingApproval(final String accountId, final @Nullable String spexareId, final boolean notify, final String createdBy,
                           final Instant now) {
        this.accountId = accountId;
        this.spexareId = spexareId;
        this.notify = notify;
        this.createdBy = createdBy;
        this.createdAt = now;
    }

    /**
     * @return whose memberships the account waits for
     */
    public Holder holder() {
        return spexareId != null ? Holder.spexare(spexareId) : Holder.account(accountId);
    }

    public String getAccountId() {
        return accountId;
    }

    public @Nullable String getSpexareId() {
        return spexareId;
    }

    public boolean isNotify() {
        return notify;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
