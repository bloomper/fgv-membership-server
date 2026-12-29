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

import nu.fgv.membership.server.membership.Membership;
import nu.fgv.membership.server.membership.MembershipHow;
import nu.fgv.membership.server.membership.MembershipRepository;
import nu.fgv.membership.server.membership.MembershipService;
import nu.fgv.membership.server.membership.MembershipStatus;
import nu.fgv.membership.server.util.graphql.RefusedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Money that the treasurer has paid back (spec 5.4). It is only written down: no money is moved here. A refund is of what
 * was paid for one request. The memberships it ends stop counting, which Spexregister is told through the feed like any
 * other change.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class RefundService {

    static final int MAX_NOTE = 500;
    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");

    private final RefundRepository refunds;
    private final PaymentRequestRepository requests;
    private final PaymentRepository payments;
    private final MembershipService memberships;
    private final MembershipRepository membershipRepository;
    private final PaymentService paymentService;
    private final HolderContacts contacts;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public RefundService(final RefundRepository refunds, final PaymentRequestRepository requests, final PaymentRepository payments,
                         final MembershipService memberships, final MembershipRepository membershipRepository, final PaymentService paymentService,
                         final HolderContacts contacts, final Clock clock) {
        this.refunds = refunds;
        this.requests = requests;
        this.payments = payments;
        this.memberships = memberships;
        this.membershipRepository = membershipRepository;
        this.paymentService = paymentService;
        this.contacts = contacts;
        this.clock = clock;
    }

    /**
     * What a refund did, for the list and the audit log.
     *
     * @param spexareName who had paid
     * @param ended       the memberships that ended with it
     */
    public record RefundLine(String id, String reference, String spexareName, LocalDate refundedOn, int amount, String note,
                             List<PaymentView.Item> ended) {
    }

    /**
     * Writes down that money was paid back. At most what was paid and not refunded already can be; when nothing is left of
     * it, every membership the request paid for ends, whichever were picked. A family's membership ends for everyone in it.
     * A membership that was granted, or that another request pays for too, does not end.
     *
     * @param membershipIds which of the request's memberships end; none when only what was paid too much goes back
     * @param note          why; required
     */
    @Transactional
    public RefundLine record(final String actor, final String requestId, final LocalDate refundedOn, final int amount,
                             final List<String> membershipIds, final String note) {
        final PaymentRequest request = requests.findLockedById(requestId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown payment request " + requestId));

        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("A refund needs a note saying why");
        }
        if (note.strip().length() > MAX_NOTE) {
            throw new IllegalArgumentException("The note can be at most %d characters".formatted(MAX_NOTE));
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("The amount must be more than nothing");
        }
        if (!request.getMembershipIds().containsAll(membershipIds)) {
            throw new IllegalArgumentException("The request does not pay for that membership");
        }
        if (request.isPayable()) {
            throw new RefusedException("error.refund.open", request.getReference());
        }

        final int left = payments.findByRequestPk(request.getPk()).stream().mapToInt(Payment::getAmount).sum()
                - refunds.findByRequestPk(request.getPk()).stream().mapToInt(Refund::getAmount).sum();

        if (amount > left) {
            throw new RefusedException("error.refund.too-much", request.getReference(), left);
        }

        final Set<String> ended = new LinkedHashSet<>();

        for (final Membership membership : amount == left ? all(request) : withFamily(request, membershipIds)) {
            final Membership locked = membershipRepository.findLockedById(membership.getId()).orElseThrow();

            if (locked.getStatus() == MembershipStatus.PAID && !requests.isPaidByAnother(locked.getId(), request.getPk())) {
                memberships.setStatus(locked.getId(), MembershipStatus.CANCELLED, null, note.strip());
                ended.add(locked.getId());
            }
        }
        return line(refunds.save(new Refund(request.getPk(), refundedOn, amount, note.strip(), ended, actor, clock.instant())), request, null);
    }

    private List<Membership> all(final PaymentRequest request) {
        return request.getMembershipIds().stream().map(id -> membershipRepository.findById(id).orElse(null)).filter(Objects::nonNull).toList();
    }

    /**
     * The memberships picked and, for a family's, everyone else's for the same year.
     */
    private List<Membership> withFamily(final PaymentRequest request, final List<String> picked) {
        final List<Membership> all = all(request);

        return all.stream().filter(membership -> picked.contains(membership.getId()) || membership.getFamilyId() != null && all.stream().anyMatch(other ->
                picked.contains(other.getId()) && membership.getFamilyId().equals(other.getFamilyId()) && membership.getYear() == other.getYear())).toList();
    }

    /**
     * Takes back a refund that was written down by mistake, until the end of the year it was recorded. The memberships it
     * ended count again; it is refused when one of them has been paid for, granted or asked for anew.
     */
    @Transactional
    public RefundLine undo(final String refundId) {
        final Refund found = refunds.findById(refundId).orElseThrow(() -> new IllegalArgumentException("Unknown refund " + refundId));

        if (found.getRecordedAt().atZone(ZONE).getYear() != Year.now(clock.withZone(ZONE)).getValue()) {
            throw new IllegalStateException("A refund can only be undone in the year it was recorded");
        }

        final PaymentRequest request = requests.findLockedByPk(found.getRequestPk()).orElseThrow();
        final RefundLine line = line(found, request, null);
        final MembershipHow how = request.isForRevival() ? MembershipHow.REVIVAL : payments.findByRequestPk(request.getPk()).stream()
                .reduce((_, last) -> last).map(payment -> PaymentService.membershipHow(payment.getHow())).orElse(null);

        for (final String id : found.getEndedMembershipIds()) {
            final Membership membership = membershipRepository.findLockedById(id).orElseThrow();

            if (membership.getStatus() != MembershipStatus.CANCELLED) {
                throw new RefusedException("error.refund.replaced", request.getReference());
            }
            memberships.paid(id, request.isForLife(id), how, null);
        }
        refunds.delete(found);
        return line;
    }

    /**
     * @return the refunds recorded in a year, newest first
     */
    @Transactional(readOnly = true)
    public List<RefundLine> of(final int year) {
        final List<Refund> found = refunds.findByRecordedAtGreaterThanEqualAndRecordedAtLessThanOrderByRecordedAtDesc(
                PaymentService.startOf(year), PaymentService.startOf(year + 1));
        final Map<Long, PaymentRequest> byPk = new HashMap<>();

        found.forEach(refund -> byPk.computeIfAbsent(refund.getRequestPk(), pk -> requests.findById(pk).orElseThrow()));

        final var people = contacts.of(byPk.values().stream().map(PaymentRequest::getHolder).filter(Objects::nonNull).distinct().toList());

        return found.stream().map(refund -> {
            final PaymentRequest request = byPk.get(refund.getRequestPk());

            return line(refund, request, request.getHolder() == null ? null : people.get(request.getHolder()));
        }).toList();
    }

    private RefundLine line(final Refund refund, final PaymentRequest request, final Spexare payer) {
        final List<PaymentView.Item> ended = paymentService.items(request).stream()
                .filter(item -> refund.getEndedMembershipIds().contains(item.id())).sorted(Comparator.comparingInt(PaymentView.Item::year)).toList();

        return new RefundLine(refund.getId(), request.getReference(), payer != null ? payer.name() : request.getPayerLabel(), refund.getRefundedOn(),
                refund.getAmount(), refund.getNote(), ended);
    }
}
