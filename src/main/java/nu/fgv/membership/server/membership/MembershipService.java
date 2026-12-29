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

package nu.fgv.membership.server.membership;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

/**
 * The one place memberships are written. Whenever what counts changes, a line is added to the feed.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class MembershipService {

    private final MembershipRepository memberships;
    private final MembershipChangeRepository changes;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    public MembershipService(final MembershipRepository memberships, final MembershipChangeRepository changes,
                             final ApplicationEventPublisher events, final Clock clock) {
        this.memberships = memberships;
        this.changes = changes;
        this.events = events;
        this.clock = clock;
    }

    /**
     * Creates the membership of a spexare for a year, or updates it when there is one.
     */
    @Transactional
    public Membership record(final String spexareId, final String type, final int year, final boolean lifetime,
                             final MembershipStatus status, final MembershipHow how, final String note) {
        return record(Holder.spexare(spexareId), type, year, lifetime, status, how, note);
    }

    /**
     * Creates the membership of a holder for a year, or updates it when there is one. It is then an ordinary membership,
     * whatever it was before: the caller says when it is a family's or a support membership. Only a spexare's memberships
     * are in the feed: Spexregister never hears of an account's (spec 9).
     */
    @Transactional
    public Membership record(final Holder holder, final String type, final int year, final boolean lifetime,
                             final MembershipStatus status, final MembershipHow how, final String note) {
        final Membership membership = write(holder, type, year, lifetime, status, how, note);

        membership.setFamilyId(null);
        membership.setSupport(false);
        return membership;
    }

    private Membership write(final Holder holder, final String type, final int year, final boolean lifetime,
                             final MembershipStatus status, final MembershipHow how, final String note) {
        final Instant now = clock.instant();
        final Optional<Membership> existing = holder.isSpexare()
                ? memberships.findBySpexareIdAndTypeAndYear(holder.spexareId(), type, year)
                : memberships.findByAccountIdAndTypeAndYear(holder.accountId(), type, year);
        final boolean counted = existing.map(Membership::counts).orElse(false);
        final boolean wasLifetime = existing.map(Membership::isLifetime).orElse(false);
        final Membership membership = existing.orElseGet(() -> new Membership(holder, type, year, now));

        membership.update(lifetime, status, how, note, now);
        memberships.save(membership);
        if (membership.counts() && (!counted || wasLifetime != lifetime)) {
            feed(membership, ChangeKind.UPSERT, now);
        } else if (counted && !membership.counts()) {
            feed(membership, ChangeKind.DELETE, now);
        }
        if (membership.counts() && !counted) {
            events.publishEvent(new MembershipStartedToCount(membership.getId()));
        }
        return membership;
    }

    /**
     * Moves a membership to another status, e.g. when its payment is reported or matched.
     */
    @Transactional
    public Membership setStatus(final String id, final MembershipStatus status, final MembershipHow how, final String note) {
        final Membership membership = locked(id);

        return write(Holder.of(membership), membership.getType(), membership.getYear(), membership.isLifetime(), status, how, note);
    }

    /**
     * The membership is paid.
     *
     * @param lifetime whether what was paid for is a life membership, from its year
     */
    @Transactional
    public Membership paid(final String id, final boolean lifetime, final MembershipHow how, final String note) {
        final Membership membership = locked(id);

        return write(Holder.of(membership), membership.getType(), membership.getYear(), lifetime, MembershipStatus.PAID, how, note);
    }

    private Membership locked(final String id) {
        return memberships.findLockedById(id).orElseThrow(() -> new IllegalArgumentException("Unknown membership " + id));
    }

    /**
     * Removes a membership altogether; a mistake, not a refund (that is {@code CANCELLED}).
     */
    @Transactional
    public void delete(final String id) {
        final Membership membership = memberships.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Unknown membership " + id));

        if (membership.counts()) {
            feed(membership, ChangeKind.DELETE, clock.instant());
        }
        memberships.delete(membership);
    }

    /**
     * An account is linked to a spexare: what the account held moves to the spexare and, where it counts, enters the feed
     * (spec 4.2). A membership the spexare already has for the same type and year stays with the account, so that nothing
     * is merged by guessing; the board sees both.
     *
     * @return how many moved
     */
    @Transactional
    public int moveToSpexare(final String accountId, final String spexareId) {
        final Instant now = clock.instant();
        int moved = 0;

        for (final Membership membership : memberships.findByAccountId(accountId)) {
            if (memberships.findBySpexareIdAndTypeAndYear(spexareId, membership.getType(), membership.getYear()).isPresent()) {
                continue;
            }
            membership.moveToSpexare(spexareId, now);
            memberships.save(membership);
            if (membership.counts()) {
                feed(membership, ChangeKind.UPSERT, now);
            }
            moved++;
        }
        return moved;
    }

    private void feed(final Membership membership, final ChangeKind kind, final Instant now) {
        if (membership.getSpexareId() == null) {
            return;
        }
        changes.save(new MembershipChange(membership, kind, now));
        events.publishEvent(new MembershipsChanged());
    }

    /**
     * Spexregister tells that a spexare was deleted. The memberships are bookkeeping records and stay.
     */
    @Transactional
    public int spexareDeleted(final String spexareId) {
        final var found = memberships.findBySpexareId(spexareId);

        found.forEach(membership -> membership.markSpexareDeleted(clock.instant()));
        return found.size();
    }
}
