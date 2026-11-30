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

import nu.fgv.membership.server.access.AccessChange;
import nu.fgv.membership.server.access.AccessChangeRepository;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Exemptions from the rule that accounts follow payment (spec 5.14), audited as access changes (spec 5.12).
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class AccountStatusService {

    static final int NOTE_LENGTH = 500;

    private final AccountStatusRepository statuses;
    private final AccessChangeRepository changes;
    private final Clock clock;

    public AccountStatusService(final AccountStatusRepository statuses, final AccessChangeRepository changes, final Clock clock) {
        this.statuses = statuses;
        this.changes = changes;
        this.clock = clock;
    }

    public Optional<AccountStatus> of(final String accountId) {
        return statuses.findById(accountId);
    }

    /**
     * @param until the last day it is exempt, or null for good
     * @param note  why; required
     */
    @Transactional
    public AccountStatus exempt(final String actor, final String accountId, final @Nullable LocalDate until, final @Nullable String note) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("Say why the account is exempt");
        }

        final String why = note.strip().substring(0, Math.min(NOTE_LENGTH, note.strip().length()));
        final AccountStatus status = statuses.findById(accountId).orElseGet(() -> new AccountStatus(accountId, clock.instant()));

        status.exempt(until, why, clock.instant());
        final String detail = until == null ? why : "until " + until + ": " + why;

        changes.save(new AccessChange(accountId, actor, "EXEMPT", null, null, detail.substring(0, Math.min(NOTE_LENGTH, detail.length()))));
        return statuses.save(status);
    }

    @Transactional
    public Optional<AccountStatus> notExempt(final String actor, final String accountId) {
        return statuses.findById(accountId).map(status -> {
            status.notExempt(clock.instant());
            changes.save(new AccessChange(accountId, actor, "NOT_EXEMPT", null, null, null));
            return status;
        });
    }
}
