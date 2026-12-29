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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MembershipServiceTest {

    private static final String SPEXARE = "0197d6a0-0000-7000-8000-000000000001";

    private final MembershipRepository memberships = mock(MembershipRepository.class);
    private final MembershipChangeRepository changes = mock(MembershipChangeRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-26T10:00:00Z"), ZoneOffset.UTC);

    private MembershipService service;

    @BeforeEach
    void setUp() {
        service = new MembershipService(memberships, changes, events, clock);
        when(memberships.findBySpexareIdAndTypeAndYear(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(Optional.empty());
    }

    @Test
    void aPaidMembershipGoesToTheFeed() {
        service.record(SPEXARE, "FGV", 2026, false, MembershipStatus.PAID, MembershipHow.SWISH, null);

        final ArgumentCaptor<MembershipChange> change = ArgumentCaptor.forClass(MembershipChange.class);

        verify(changes).save(change.capture());
        assertThat(change.getValue().getKind()).isEqualTo(ChangeKind.UPSERT);
        assertThat(change.getValue().getYear()).isEqualTo(2026);
        verify(events).publishEvent(any(MembershipsChanged.class));
    }

    @Test
    void anAccountsMembershipIsNeverInTheFeed() {
        when(memberships.findByAccountIdAndTypeAndYear(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(Optional.empty());

        final Membership membership = service.record(Holder.account("user-1"), "FGV", 2026, false, MembershipStatus.PAID, MembershipHow.SWISH, null);

        assertThat(membership.getSpexareId()).isNull();
        assertThat(membership.getAccountId()).isEqualTo("user-1");
        verify(changes, never()).save(any());
        verify(events, never()).publishEvent(any(MembershipsChanged.class));
        // It counts, so an account waiting for it can get its access (spec 5.12)
        verify(events).publishEvent(new MembershipStartedToCount(membership.getId()));
    }

    @Test
    void linkingAnAccountMovesWhatItHoldsToTheSpexareAndPutsWhatCountsInTheFeed() {
        final Membership paid = new Membership(Holder.account("user-1"), "FGV", 2026, clock.instant());
        final Membership pending = new Membership(Holder.account("user-1"), "FGV", 2027, clock.instant());
        final Membership clash = new Membership(Holder.account("user-1"), "FGV", 2025, clock.instant());

        paid.update(false, MembershipStatus.PAID, MembershipHow.SWISH, null, clock.instant());
        pending.update(false, MembershipStatus.PENDING, null, null, clock.instant());
        when(memberships.findByAccountId("user-1")).thenReturn(java.util.List.of(paid, pending, clash));
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2025)).thenReturn(Optional.of(new Membership(SPEXARE, "FGV", 2025, clock.instant())));

        assertThat(service.moveToSpexare("user-1", SPEXARE)).isEqualTo(2);

        assertThat(paid.getSpexareId()).isEqualTo(SPEXARE);
        assertThat(paid.getAccountId()).isNull();
        assertThat(pending.getSpexareId()).isEqualTo(SPEXARE);
        // The spexare has 2025 already: nothing is merged by guessing
        assertThat(clash.getAccountId()).isEqualTo("user-1");

        final ArgumentCaptor<MembershipChange> change = ArgumentCaptor.forClass(MembershipChange.class);

        verify(changes).save(change.capture());
        assertThat(change.getValue().getKind()).isEqualTo(ChangeKind.UPSERT);
        assertThat(change.getValue().getYear()).isEqualTo(2026);
    }

    @Test
    void aMembershipThatDoesNotCountYetIsNotInTheFeed() {
        service.record(SPEXARE, "FGV", 2026, false, MembershipStatus.REPORTED, null, null);

        verify(changes, never()).save(any());
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void refundingAPaidMembershipRemovesItFromTheFeed() {
        final Membership paid = new Membership(SPEXARE, "FGV", 2026, clock.instant());

        paid.update(false, MembershipStatus.PAID, MembershipHow.SWISH, null, clock.instant());
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2026)).thenReturn(Optional.of(paid));

        service.record(SPEXARE, "FGV", 2026, false, MembershipStatus.CANCELLED, MembershipHow.SWISH, "refunded");

        final ArgumentCaptor<MembershipChange> change = ArgumentCaptor.forClass(MembershipChange.class);

        verify(changes).save(change.capture());
        assertThat(change.getValue().getKind()).isEqualTo(ChangeKind.DELETE);
    }

    @Test
    void savingTheSameThingAgainChangesNothing() {
        final Membership paid = new Membership(SPEXARE, "FGV", 2026, clock.instant());

        paid.update(false, MembershipStatus.PAID, MembershipHow.SWISH, null, clock.instant());
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2026)).thenReturn(Optional.of(paid));

        service.record(SPEXARE, "FGV", 2026, false, MembershipStatus.PAID, MembershipHow.BANK_TRANSFER, "note");

        verify(changes, never()).save(any());
    }

    @Test
    void makingAMembershipLifelongIsAChange() {
        final Membership paid = new Membership(SPEXARE, "FGV", 2019, clock.instant());

        paid.update(false, MembershipStatus.PAID, MembershipHow.MIGRATED, null, clock.instant());
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2019)).thenReturn(Optional.of(paid));

        service.record(SPEXARE, "FGV", 2019, true, MembershipStatus.PAID, MembershipHow.MIGRATED, null);

        final ArgumentCaptor<MembershipChange> change = ArgumentCaptor.forClass(MembershipChange.class);

        verify(changes).save(change.capture());
        assertThat(change.getValue().isLifetime()).isTrue();
    }

    @Test
    void aMembershipThatIsAskedForAnewIsNoLongerAFamilysOrASupportMembership() {
        final Membership earlier = new Membership(SPEXARE, "FGV", 2026, clock.instant());

        earlier.update(false, MembershipStatus.CANCELLED, null, null, clock.instant());
        earlier.setFamilyId("family-1");
        earlier.setSupport(true);
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2026)).thenReturn(Optional.of(earlier));

        service.record(SPEXARE, "FGV", 2026, false, MembershipStatus.PENDING, null, null);

        assertThat(earlier.getFamilyId()).isNull();
        assertThat(earlier.isSupport()).isFalse();
    }

    @Test
    void payingSaysWhetherItIsForLifeAndKeepsTheFamily() {
        final Membership pending = new Membership(SPEXARE, "FGV", 2026, clock.instant());

        pending.update(true, MembershipStatus.PENDING, null, null, clock.instant());
        pending.setFamilyId("family-1");
        when(memberships.findLockedById(pending.getId())).thenReturn(Optional.of(pending));
        when(memberships.findBySpexareIdAndTypeAndYear(SPEXARE, "FGV", 2026)).thenReturn(Optional.of(pending));

        service.paid(pending.getId(), false, MembershipHow.SWISH, null);

        assertThat(pending.getStatus()).isEqualTo(MembershipStatus.PAID);
        assertThat(pending.isLifetime()).isFalse();
        assertThat(pending.getFamilyId()).isEqualTo("family-1");
    }
}
