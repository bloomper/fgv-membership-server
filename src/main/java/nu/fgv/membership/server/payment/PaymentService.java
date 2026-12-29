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

import nu.fgv.membership.server.membership.Holder;
import nu.fgv.membership.server.membership.Membership;
import nu.fgv.membership.server.membership.MembershipHow;
import nu.fgv.membership.server.membership.MembershipRepository;
import nu.fgv.membership.server.membership.MembershipService;
import nu.fgv.membership.server.membership.MembershipStatus;
import nu.fgv.membership.server.util.graphql.RefusedException;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Paying for memberships: a request with a reference is made, the payer says they paid, and the treasurer records the
 * payment, which makes the memberships count. Nothing is ever told by Swish, so recording is a person's decision.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class PaymentService {

    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    private static final int MAX_REFERENCE_TRIES = 20;
    /** What {@code payment_request.paid_by} holds. */
    static final int MAX_PAID_BY = 200;

    private final PaymentRequestRepository requests;
    private final PaymentRepository payments;
    private final RefundRepository refunds;
    private final FeeLevelRepository fees;
    private final MembershipService memberships;
    private final MembershipRepository membershipRepository;
    private final SpexregisterClient spexregister;
    private final PaymentMails mails;
    private final PaymentSettings properties;
    private final HolderContacts contacts;
    private final Clock clock;

    @SuppressWarnings("java:S107")
    public PaymentService(final PaymentRequestRepository requests, final PaymentRepository payments, final RefundRepository refunds, final FeeLevelRepository fees,
                          final MembershipService memberships, final MembershipRepository membershipRepository,
                          final SpexregisterClient spexregister, final PaymentMails mails, final PaymentSettings properties,
                          final HolderContacts contacts, final Clock clock) {
        this.requests = requests;
        this.payments = payments;
        this.refunds = refunds;
        this.fees = fees;
        this.memberships = memberships;
        this.membershipRepository = membershipRepository;
        this.spexregister = spexregister;
        this.mails = mails;
        this.properties = properties;
        this.contacts = contacts;
        this.clock = clock;
    }

    /**
     * The spexare the user is linked to in Spexregister.
     *
     * @throws NoSpexareException when there is none; the user then applies for membership (spec 5.6)
     */
    public Spexare spexareOf(final String userId) {
        return spexregister.forUser(userId).orElseThrow(NoSpexareException::new);
    }

    /**
     * Who the user's memberships are held by: their spexare when the account is linked to one, otherwise the account
     * itself, which may hold support memberships (spec 4.2).
     */
    public Holder holderOf(final String userId) {
        return spexregister.forUser(userId).map(spexare -> Holder.spexare(spexare.id())).orElseGet(() -> Holder.account(userId));
    }

    public static class NoSpexareException extends RuntimeException {
        public NoSpexareException() {
            super("Your account is not linked to a spexare");
        }
    }

    /**
     * Asks to pay the fee levels, each for a year or for life. The memberships are created as {@code PENDING}.
     */
    @Transactional
    public PaymentView request(final String userId, final List<String> feeLevelIds) {
        return request(holderOf(userId), userId, feeLevelIds, null, List.of());
    }

    static final int MAX_FAMILY = 10;

    /**
     * @param spexareId whose memberships these are
     * @param createdBy who asks: the user, or later the board
     */
    @Transactional
    public PaymentView request(final String spexareId, final String createdBy, final List<String> feeLevelIds) {
        return request(spexareId, createdBy, feeLevelIds, null, List.of());
    }

    /**
     * Asks to pay fee levels, each for a year or for life. With a family fee one request pays for the whole family: the payer
     * is a member and so is everyone in {@code familyMemberIds}, who share a family id. The payer may say who the others
     * are in {@code familyNote} (free text, since names stay in Spexregister) for the board to attach them, which can also
     * be done later with {@link #addFamilyMembers}.
     *
     * @param familyNote      who the payer says the family members are; only kept for a family fee
     * @param familyMemberIds the other family members, by spexare, when they are known
     */
    @Transactional
    public PaymentView request(final String spexareId, final String createdBy, final List<String> feeLevelIds, final String familyNote,
                               final List<String> familyMemberIds) {
        return request(Holder.spexare(spexareId), createdBy, feeLevelIds, familyNote, familyMemberIds);
    }

    /**
     * As {@link #request(String, String, List, String, List)}, for any holder. The kind follows the holder (spec 4.2): a
     * spexare pays standard, family or life fees, an account only support fees.
     *
     * <p>One request at a time pays for a membership (spec 4.3): the holder's own earlier request for one of the years is
     * replaced when nothing has happened to it, and refused a second one when it is reported or partly paid, or when the
     * year is on somebody else's request.
     */
    @Transactional
    public PaymentView request(final Holder holder, final String createdBy, final List<String> feeLevelIds, final String familyNote,
                               final List<String> familyMemberIds) {
        if (feeLevelIds == null || feeLevelIds.isEmpty()) {
            throw new IllegalArgumentException("Pick at least one fee");
        }

        final String spexareId = holder.spexareId();
        final int thisYear = Year.now(clock.withZone(ZONE)).getValue();
        final Set<String> membershipIds = new LinkedHashSet<>();
        final Set<Integer> years = new LinkedHashSet<>();
        final List<String> others = familyMemberIds == null ? List.of() : familyMemberIds.stream().filter(id -> !id.equals(spexareId)).distinct().toList();
        final String familyId = UUID.randomUUID().toString();
        int total = 0;
        String lifetimeId = null;
        boolean family = false;

        lock(java.util.stream.Stream.concat(java.util.stream.Stream.of(holder), others.stream().map(Holder::spexare)).toList());

        // A life fee last: it starts after the years that are paid for in the same request
        final List<FeeLevel> levels = new LinkedHashSet<>(feeLevelIds).stream()
                .map(id -> fees.findById(id).orElseThrow(() -> new IllegalArgumentException("Unknown fee " + id)))
                .sorted(java.util.Comparator.comparing(FeeLevel::isLifetime)).toList();

        for (final FeeLevel level : levels) {
            if (level.isRetired()) {
                throw new IllegalArgumentException("That fee is no longer offered");
            }

            final int year = level.isLifetime() ? lifetimeStart(holder, level.getType(), thisYear, years) : level.getYear();

            if (level.isLifetime() ? lifetimeId != null : !years.add(year)) {
                throw new IllegalArgumentException("Pick one fee for each year");
            }
            refuseKindForHolder(holder, level);
            refuseIfMember(holder, level, year);
            if (level.isFamily()) {
                family = true;
                if (others.size() + 1 > MAX_FAMILY) {
                    throw new IllegalArgumentException("A family can have at most %d members".formatted(MAX_FAMILY));
                }
                others.forEach(other -> refuseIfMember(Holder.spexare(other), level, year));
                others.forEach(other -> makeWay(Holder.spexare(other), level.getType(), year, holder));
            }
            makeWay(holder, level.getType(), year, holder);

            final Membership payer = memberships.record(holder, level.getType(), year, level.isLifetime(), MembershipStatus.PENDING, null, null);

            membershipIds.add(payer.getId());
            payer.setSupport(level.isSupport());
            if (level.isLifetime()) {
                lifetimeId = payer.getId();
            }
            if (level.isFamily()) {
                payer.setFamilyId(familyId);
                for (final String other : others) {
                    final Membership member = memberships.record(Holder.spexare(other), level.getType(), year, false, MembershipStatus.PENDING, null, null);

                    member.setFamilyId(familyId);
                    membershipIds.add(member.getId());
                }
            }
            total += level.getAmount();
        }

        final PaymentRequest request = new PaymentRequest(newReference(thisYear), holder, total, createdBy, membershipIds, clock.instant());

        if (lifetimeId != null) {
            request.addLifetime(lifetimeId);
        }
        if (family) {
            request.family(familyId, familyNote == null || familyNote.isBlank() ? null : familyNote.strip().substring(0, Math.min(500, familyNote.strip().length())));
        }
        return view(requests.save(request), null);
    }

    /**
     * Locks what the holders hold, always in the same order, before anything about them is read.
     */
    private void lock(final List<Holder> holders) {
        holders.stream().distinct().sorted(java.util.Comparator.comparing(Holder::id)).forEach(membershipRepository::findLockedByHolder);
    }

    /**
     * Makes way for a new request for somebody's membership of a year. The payer's own earlier request is dropped when
     * nothing has happened to it. One that is reported or partly paid stays, since its money may be on its way, and so
     * does somebody else's (a family's or a revival's): the new request is then refused.
     */
    private void makeWay(final Holder whose, final String type, final int year, final Holder payer) {
        final List<String> ids = membershipRepository.findByHolder(whose).stream()
                .filter(existing -> existing.getType().equals(type) && existing.getYear() == year)
                .flatMap(existing -> requests.findPayableIdsOn(existing.getId()).stream()).toList();

        for (final String id : ids) {
            final PaymentRequest earlier = findForUpdate(id);

            if (!earlier.isPayable()) {
                continue;
            }
            if (!payer.equals(earlier.getHolder())) {
                throw new RefusedException("error.request.other", earlier.getReference());
            }
            if (earlier.getStatus() == PaymentStatus.REPORTED || paidSoFar(earlier) > 0) {
                throw new RefusedException("error.request.under-way", earlier.getReference());
            }
            drop(earlier);
        }
    }

    /**
     * Whether somebody else has been asked to pay for the holder's membership of a year: a family's payer or a revival. The
     * holder cannot be asked too until that request is paid or cancelled.
     */
    @Transactional(readOnly = true)
    public boolean isOnAnothersRequest(final Holder holder, final int year) {
        return membershipRepository.findByHolder(holder).stream().filter(existing -> existing.getYear() == year)
                .flatMap(existing -> requests.findPayableIdsOn(existing.getId()).stream())
                .anyMatch(id -> !holder.equals(find(id).getHolder()));
    }

    /**
     * @return the year a fee is for: its own, or this year for a life fee, which starts the year it is paid
     */
    public int yearOfFee(final String feeLevelId) {
        final FeeLevel level = fees.findById(feeLevelId).orElseThrow(() -> new IllegalArgumentException("Unknown fee " + feeLevelId));

        return level.isLifetime() ? Year.now(clock.withZone(ZONE)).getValue() : level.getYear();
    }

    /**
     * A membership granted without a fee, for a holder, of the kind, year and period of a fee level: used when a new
     * account is approved (spec 5.12).
     */
    @Transactional
    public Membership waive(final Holder holder, final String feeLevelId, final String note) {
        if (note == null || note.isBlank()) {
            throw new IllegalArgumentException("A waiver needs a note saying why");
        }

        final FeeLevel level = fees.findById(feeLevelId).orElseThrow(() -> new IllegalArgumentException("Unknown fee " + feeLevelId));
        final int year = level.isLifetime() ? lifetimeStart(holder, level.getType(), Year.now(clock.withZone(ZONE)).getValue(), Set.of()) : level.getYear();

        refuseKindForHolder(holder, level);
        if (level.isFamily()) {
            throw new IllegalArgumentException("A family membership is paid for; it cannot be waived here");
        }
        refuseIfMember(holder, level, year);

        final Membership membership = memberships.record(holder, level.getType(), year, level.isLifetime(), MembershipStatus.WAIVED,
                MembershipHow.WAIVED, note.strip());

        membership.setSupport(level.isSupport());
        return membership;
    }

    /**
     * @throws IllegalArgumentException when the fee is not for this kind of holder: a spexare pays standard, family or
     *                                  life fees, an account only support fees (spec 4.2)
     */
    public static void refuseKindForHolder(final Holder holder, final FeeLevel level) {
        if (holder.isSpexare() && level.isSupport()) {
            throw new IllegalArgumentException("A spexare pays a standard, family or life fee; support memberships are for those who are not spexare");
        }
        if (!holder.isSpexare() && !level.isSupport()) {
            throw new IllegalArgumentException("An account that is not linked to a spexare can only pay a support fee");
        }
    }

    /**
     * A life membership starts in the first year from this one that the holder's yearly memberships of its type do not
     * cover already: someone who has paid for this year gets it from next year (spec 4.1).
     *
     * @param paidFor the years that are paid for in the same request
     */
    private int lifetimeStart(final Holder holder, final String type, final int thisYear, final Set<Integer> paidFor) {
        final Set<Integer> covered = membershipRepository.findByHolder(holder).stream()
                .filter(existing -> existing.getType().equals(type) && existing.counts() && !existing.isLifetime())
                .map(Membership::getYear)
                .collect(java.util.stream.Collectors.toSet());
        int year = thisYear;

        while (covered.contains(year) || paidFor.contains(year)) {
            year++;
        }
        return year;
    }

    private void refuseIfMember(final Holder holder, final FeeLevel level, final int year) {
        if (membershipRepository.findByHolder(holder).stream().anyMatch(existing -> existing.getType().equals(level.getType())
                && existing.counts() && (existing.isLifetime() && existing.getYear() <= year || existing.getYear() == year))) {
            throw new IllegalArgumentException("Already a member for " + year);
        }
    }

    /**
     * Attaches family members to a family request, by the board: they get the membership too, in the state the request is
     * in (so paid when the request is paid). Those who already are members that year, or are on another request that can
     * still be paid, are refused.
     */
    @Transactional
    public PaymentView addFamilyMembers(final String requestId, final List<String> spexareIds) {
        final PaymentRequest request = findForUpdate(requestId);

        if (request.getFamilyId() == null) {
            throw new IllegalStateException("That is not a family request");
        }
        if (request.getStatus() == PaymentStatus.CANCELLED) {
            throw new IllegalStateException("The request is cancelled");
        }

        lock(spexareIds.stream().map(Holder::spexare).toList());

        final List<Membership> payers = request.getMembershipIds().stream().map(id -> membershipRepository.findById(id).orElse(null))
                .filter(java.util.Objects::nonNull).filter(m -> m.getSpexareId().equals(request.getSpexareId())).toList();
        final List<String> wanted = spexareIds.stream().filter(id -> !id.equals(request.getSpexareId())).distinct().toList();
        final long people = request.getMembershipIds().stream().map(id -> membershipRepository.findById(id).orElse(null)).filter(java.util.Objects::nonNull)
                .map(Membership::getSpexareId).distinct().count();

        if (people + wanted.stream().filter(id -> request.getMembershipIds().stream().map(m -> membershipRepository.findById(m).orElse(null))
                .filter(java.util.Objects::nonNull).noneMatch(m -> m.getSpexareId().equals(id))).count() > MAX_FAMILY) {
            throw new IllegalArgumentException("A family can have at most %d members".formatted(MAX_FAMILY));
        }
        for (final Membership payer : payers) {
            for (final String id : wanted) {
                if (request.getMembershipIds().stream().map(m -> membershipRepository.findById(m).orElse(null)).filter(java.util.Objects::nonNull)
                        .anyMatch(m -> m.getSpexareId().equals(id) && m.getYear() == payer.getYear())) {
                    continue;
                }
                if (membershipRepository.findBySpexareId(id).stream().anyMatch(existing -> existing.getType().equals(payer.getType()) && existing.counts()
                        && (existing.isLifetime() && existing.getYear() <= payer.getYear() || existing.getYear() == payer.getYear()))) {
                    throw new IllegalArgumentException("Already a member for " + payer.getYear());
                }

                makeWay(Holder.spexare(id), payer.getType(), payer.getYear(), request.getHolder());

                // The request's state, not the payer's: a payer who was granted a free membership meanwhile does not give it away
                final boolean paid = payer.getStatus() == MembershipStatus.PAID;
                final Membership member = memberships.record(Holder.spexare(id), payer.getType(), payer.getYear(), false, familyStatus(request, payer),
                        paid ? payer.getHow() : null, paid ? payer.getNote() : null);

                member.setFamilyId(request.getFamilyId());
                request.addMembership(member.getId());
            }
        }
        return view(request, null);
    }

    private static MembershipStatus familyStatus(final PaymentRequest request, final Membership payer) {
        return switch (request.getStatus()) {
            case OPEN -> MembershipStatus.PENDING;
            case REPORTED -> MembershipStatus.REPORTED;
            case MATCHED -> payer.getStatus() == MembershipStatus.CANCELLED ? MembershipStatus.CANCELLED : MembershipStatus.PAID;
            case CANCELLED -> MembershipStatus.CANCELLED;
        };
    }

    /**
     * A payment made elsewhere (an external application): the memberships count at once, and what was asked and paid is kept
     * as a matched request, so that it is bookkeeping like any other.
     *
     * @param actor the system that told us, by Keycloak subject
     * @return the request, or empty when the spexare is already a member that year and nothing was recorded
     */
    @Transactional
    public java.util.Optional<PaymentView> recordExternal(final String actor, final String spexareId, final int year, final boolean lifetime,
                                                          final int amount, final LocalDate paidOn, final String note) {
        return recordExternal(actor, spexareId, year, lifetime, false, amount, paidOn, note);
    }

    /**
     * @param support a support membership (stödmedlemskap)
     */
    @Transactional
    public java.util.Optional<PaymentView> recordExternal(final String actor, final String spexareId, final int year, final boolean lifetime,
                                                          final boolean support, final int amount, final LocalDate paidOn, final String note) {
        return recordExternal(actor, null, null, spexareId, year, lifetime, support, amount, paidOn, note);
    }

    /**
     * @param source    the application that told us, by its client
     * @param reference that application's own id for the payment, or null
     */
    @Transactional
    public java.util.Optional<PaymentView> recordExternal(final String actor, final String source, final String reference, final String spexareId,
                                                          final int year, final boolean lifetime, final boolean support, final int amount,
                                                          final LocalDate paidOn, final String note) {
        return recordExternal(actor, source, reference, Holder.spexare(spexareId), year, lifetime, support, amount, paidOn, note);
    }

    /**
     * As above, for any holder: a support membership paid elsewhere is held by the account (spec 5.13).
     */
    @Transactional
    public java.util.Optional<PaymentView> recordExternal(final String actor, final String source, final String reference, final Holder holder,
                                                          final int year, final boolean lifetime, final boolean support, final int amount,
                                                          final LocalDate paidOn, final String note) {
        final java.util.Optional<Spexare> contact = contacts.of(holder);
        final String payer = contact.map(Spexare::name).orElse(holder.id());

        lock(List.of(holder));
        if (membershipRepository.findByHolder(holder).stream().anyMatch(existing -> existing.getType().equals(properties.membershipType())
                && existing.counts() && (existing.isLifetime() && existing.getYear() <= year || existing.getYear() == year))) {
            mails.adminNotice(PaymentMails.Event.ALREADY_MEMBER, payer, amount, note, String.valueOf(year), note);
            return java.util.Optional.empty();
        }

        final Membership membership = memberships.record(holder, properties.membershipType(), year, lifetime, MembershipStatus.PAID,
                MembershipHow.ONLINE, note);

        membership.setSupport(support);

        final PaymentRequest request = new PaymentRequest(newReference(year), holder, amount, actor, Set.of(membership.getId()), clock.instant());

        if (lifetime) {
            request.addLifetime(membership.getId());
        }
        request.matched();
        request.external(source, reference);
        requests.save(request);
        payments.save(new Payment(request.getPk(), paidOn, amount, PaymentHow.ONLINE, actor, note, clock.instant()));

        final PaymentView view = view(request, null);

        contact.ifPresent(spexare -> mails.receipt(spexare, view));
        mails.adminNotice(PaymentMails.Event.ONLINE, payer, amount, view.reference(), years(view), note);
        return java.util.Optional.of(view);
    }

    /**
     * The account is linked to a spexare: its memberships and requests are the spexare's from now on (spec 4.2).
     *
     * @return how many memberships moved
     */
    @Transactional
    public int moveToSpexare(final String accountId, final String spexareId) {
        final int moved = memberships.moveToSpexare(accountId, spexareId);

        requests.findByAccountIdOrderByCreatedAtDesc(accountId).forEach(request -> request.moveToSpexare(spexareId));
        return moved;
    }

    /**
     * The payer says they paid, perhaps someone else on their behalf.
     */
    @Transactional
    public PaymentView report(final String userId, final String requestId, final String paidBy) {
        final PaymentRequest request = findForUpdate(requestId);

        if (!ownedBy(request, userId)) {
            throw new AccessDeniedException("Not your payment request");
        }
        if (!request.isPayable()) {
            throw new IllegalStateException("The request is " + request.getStatus());
        }
        return reported(request, paidBy);
    }

    /**
     * The treasurer records that money arrived for a request. When what has been paid covers the request, the memberships
     * become {@code PAID} and the payer gets a receipt; less leaves it open with the difference shown. More than asked is
     * kept as a gift: the payment is the amount that came.
     */
    @Transactional
    public PaymentView recordPayment(final String actor, final String requestId, final LocalDate paidOn, final int amount,
                                     final PaymentHow how, final String note) {
        return recordPayment(actor, requestId, paidOn, amount, how, note, null);
    }

    /**
     * @param transactionPk the bank transaction the money came in, if it did
     */
    @Transactional
    public PaymentView recordPayment(final String actor, final String requestId, final LocalDate paidOn, final int amount,
                                     final PaymentHow how, final String note, final Long transactionPk) {
        final PaymentRequest request = findForUpdate(requestId);

        if (!request.isPayable()) {
            throw new IllegalStateException("The request is " + request.getStatus());
        }
        if (amount <= 0) {
            throw new IllegalArgumentException("The amount must be more than nothing");
        }
        payments.save(new Payment(request.getPk(), paidOn, amount, how, actor, note, clock.instant()).fromTransaction(transactionPk));

        final boolean covered = paidSoFar(request) >= request.getAmount();

        if (covered) {
            request.matched();
            request.getMembershipIds().forEach(id -> pay(request, id, request.isForRevival() ? MembershipHow.REVIVAL : membershipHow(how), note));
        }

        final PaymentView view = view(request, null);

        if (covered && request.getHolder() != null) {
            contacts.of(request.getHolder()).ifPresent(spexare -> mails.receipt(spexare, view));
        }
        return view;
    }

    /**
     * Gives what the request bought. A membership that counts already, since it was granted or paid for otherwise after the
     * request was made, is left as it is; a life membership bought by someone who has such a yearly one starts after it.
     */
    private void pay(final PaymentRequest request, final String membershipId, final MembershipHow how, final @Nullable String note) {
        final Membership membership = lockedMembership(membershipId);
        final boolean forLife = request.isForLife(membershipId);

        if (!membership.counts()) {
            memberships.paid(membershipId, forLife, how, note);
        } else if (forLife && !membership.isLifetime()) {
            final Holder holder = Holder.of(membership);
            final int start = lifetimeStart(holder, membership.getType(), membership.getYear(), Set.of());

            if (membershipRepository.findByHolder(holder).stream().noneMatch(existing -> existing.counts() && existing.isLifetime()
                    && existing.getType().equals(membership.getType()) && existing.getYear() <= start)) {
                request.moveLifetime(membershipId, memberships.record(holder, membership.getType(), start, true, MembershipStatus.PAID, how, note).getId());
            }
        }
    }

    private Membership lockedMembership(final String id) {
        return membershipRepository.findLockedById(id).orElseThrow(() -> new IllegalArgumentException("Unknown membership " + id));
    }

    /**
     * A bank transaction that turns out to be a payment already recorded by hand is linked to it, not paid twice.
     */
    @Transactional
    public PaymentView linkTransaction(final String requestId, final Long transactionPk) {
        final PaymentRequest request = findForUpdate(requestId);
        final Payment payment = payments.findByRequestPk(request.getPk()).stream().filter(p -> p.getTransactionPk() == null).findFirst()
                .orElseThrow(() -> new IllegalStateException("There is no payment without a transaction on " + request.getReference()));

        payment.linkTransaction(transactionPk);
        return view(request, null);
    }

    /**
     * Takes a recorded payment back, until the end of the year it was recorded. The request is open or reported again and
     * its memberships do not count, unless they were granted or are paid for by another request too. A payment that was
     * refunded stays: the refund has to be undone first. The bank transaction it came from is the caller's to release
     * ({@code BankService}), which has locked it.
     *
     * @param transactionPk the transaction the caller locked, or null when the payment has none
     */
    @Transactional
    public PaymentView undoPayment(final String paymentId, final @Nullable Long transactionPk) {
        // Locked first: what is read about it after that is as another change left it
        final PaymentRequest request = requests.findLockedByPaymentId(paymentId).orElseThrow(() -> new IllegalArgumentException("Unknown payment " + paymentId));
        final Payment payment = payments.findById(paymentId).orElseThrow(() -> new IllegalArgumentException("Unknown payment " + paymentId));

        if (payment.getRecordedAt().atZone(ZONE).getYear() != clock.instant().atZone(ZONE).getYear()) {
            throw new IllegalStateException("A payment can only be undone in the year it was recorded");
        }
        if (!Objects.equals(payment.getTransactionPk(), transactionPk)) {
            throw new ConcurrencyFailureException("The payment was linked to a bank transaction meanwhile");
        }
        if (!refunds.findByRequestPk(request.getPk()).isEmpty()) {
            throw new RefusedException("error.payment.refunded", request.getReference());
        }

        final boolean wasCovered = request.getStatus() == PaymentStatus.MATCHED;

        payments.delete(payment);
        if (wasCovered && paidSoFar(request) < request.getAmount()) {
            request.reopen();
            request.getMembershipIds().stream()
                    .filter(id -> lockedMembership(id).getStatus() == MembershipStatus.PAID && !requests.isPaidByAnother(id, request.getPk()))
                    .forEach(id -> memberships.setStatus(id, request.getStatus() == PaymentStatus.REPORTED
                            ? MembershipStatus.REPORTED : MembershipStatus.PENDING, null, null));
        }
        return view(request, null);
    }

    /**
     * @return the bank transaction a payment came from or was linked to, if any
     */
    @Transactional(readOnly = true)
    public java.util.Optional<Long> transactionOf(final String paymentId) {
        return payments.findTransactionPkById(paymentId);
    }

    /**
     * @return whether any payment came from the bank transaction or is linked to it
     */
    @Transactional(readOnly = true)
    public boolean isPaying(final Long transactionPk) {
        return payments.existsByTransactionPk(transactionPk);
    }

    /**
     * @param reference   the request's reference
     * @param spexareName who it was for
     * @param transaction whether it came from an imported bank transaction
     * @param requestId   the request it paid for
     * @param refundable  what can still be paid back of everything paid for the request
     * @param memberships what the request pays for
     */
    public record PaymentLine(String id, String reference, String spexareName, java.time.LocalDate paidOn, int amount,
                              PaymentHow how,
                              String note, boolean transaction, String externalReference, String requestId, int refundable,
                              List<PaymentView.Item> memberships) {
    }

    /**
     * The payments recorded in a year, newest first. This year's can still be undone.
     *
     * @param inYear the year, or null for this one
     */
    @Transactional(readOnly = true)
    public List<PaymentLine> recordedPayments(final @Nullable Integer inYear) {
        final int year = inYear == null ? Year.now(clock.withZone(ZONE)).getValue() : inYear;
        final List<Payment> found = payments.findByRecordedAtGreaterThanEqualAndRecordedAtLessThanOrderByRecordedAtDesc(startOf(year), startOf(year + 1));
        final Map<Long, PaymentRequest> byPk = new java.util.HashMap<>();

        found.forEach(payment -> byPk.computeIfAbsent(payment.getRequestPk(), pk -> requests.findById(pk).orElse(null)));

        final Map<Holder, Spexare> people = contacts.of(byPk.values().stream().filter(java.util.Objects::nonNull)
                .map(PaymentRequest::getHolder).filter(java.util.Objects::nonNull).distinct().toList());

        return found.stream().filter(payment -> byPk.get(payment.getRequestPk()) != null).map(payment -> {
            final PaymentRequest request = byPk.get(payment.getRequestPk());

            return new PaymentLine(payment.getId(), request.getReference(), request.isForRevival() ? request.getPayerLabel()
                    : people.containsKey(request.getHolder()) ? people.get(request.getHolder()).name() : null, payment.getPaidOn(), payment.getAmount(), payment.getHow(),
                    payment.getNote(), payment.getTransactionPk() != null,
                    request.getExternalReference() == null ? null : request.getExternalSource() + " " + request.getExternalReference(),
                    request.getId(), request.isPayable() ? 0 : paidSoFar(request) - refunded(request), items(request));
        }).toList();
    }

    /**
     * @return when a year starts, in Swedish time
     */
    static Instant startOf(final int year) {
        return Year.of(year).atDay(1).atStartOfDay(ZONE).toInstant();
    }

    /**
     * The payer says they paid, found by the request instead of by their account (a personal link).
     */
    @Transactional
    public PaymentView reportBy(final String requestId, final String paidBy) {
        final PaymentRequest request = findForUpdate(requestId);

        if (request.getHolder() == null) {
            throw new IllegalStateException("A revival's request is paid by the revival, not reported");
        }
        if (!request.isPayable()) {
            throw new IllegalStateException("The request is " + request.getStatus());
        }
        return reported(request, paidBy);
    }

    /**
     * Marks the request as reported. The treasurers are told the first time only: saying it again (a second click, or
     * the personal link opened twice) changes who paid but sends no new email. A membership that counts already is left
     * as it is.
     */
    private PaymentView reported(final PaymentRequest request, final @Nullable String paidBy) {
        final boolean first = request.getStatus() != PaymentStatus.REPORTED;

        request.report(paidByOf(paidBy), clock.instant());
        request.getMembershipIds().stream().filter(id -> !lockedMembership(id).counts())
                .forEach(id -> memberships.setStatus(id, MembershipStatus.REPORTED, null, null));

        final PaymentView view = view(request, null);

        if (first) {
            mails.adminNotice(PaymentMails.Event.REPORTED, nameOf(request), view.amount(), view.reference(), years(view),
                    request.getPaidBy() == null ? null : "Betalat av " + request.getPaidBy());
        }
        return view;
    }

    /**
     * Who paid, as the payer wrote it: blank is nobody, and the text is cut to what the column holds.
     */
    static @Nullable String paidByOf(final @Nullable String paidBy) {
        if (paidBy == null || paidBy.isBlank()) {
            return null;
        }

        final String stripped = paidBy.strip();

        return stripped.length() <= MAX_PAID_BY ? stripped : stripped.substring(0, MAX_PAID_BY).strip();
    }

    /**
     * @return the years the request's memberships are for
     */
    public List<Integer> yearsOf(final PaymentRequest request) {
        return view(request, null).memberships().stream().map(PaymentView.Item::year).toList();
    }

    /**
     * @return the first year of the life membership the request pays for, if it pays for one
     */
    public java.util.Optional<Integer> lifetimeFromOf(final PaymentRequest request) {
        return view(request, null).memberships().stream().filter(PaymentView.Item::lifetime).map(PaymentView.Item::year).findFirst();
    }

    /**
     * @return the people a request's memberships are for, by name
     */
    @Transactional(readOnly = true)
    public List<Spexare> peopleOf(final PaymentView request) {
        return spexregister.byIds(request.memberships().stream().map(PaymentView.Item::spexareId).filter(java.util.Objects::nonNull).distinct().toList());
    }

    /**
     * @return what a request still lacks, in whole kronor
     */
    public int remaining(final PaymentRequest request) {
        return Math.max(0, request.getAmount() - paidSoFar(request));
    }

    private int paidSoFar(final PaymentRequest request) {
        return payments.findByRequestPk(request.getPk()).stream().mapToInt(Payment::getAmount).sum();
    }

    private int refunded(final PaymentRequest request) {
        return refunds.findByRequestPk(request.getPk()).stream().mapToInt(Refund::getAmount).sum();
    }

    /**
     * The request is dropped; its memberships are cancelled unless they count or are on another request that can still be
     * paid.
     */
    @Transactional
    public PaymentView cancel(final String requestId) {
        final PaymentRequest request = findForUpdate(requestId);

        if (!request.isPayable()) {
            throw new IllegalStateException("The request is " + request.getStatus());
        }
        drop(request);
        return view(request, null);
    }

    private void drop(final PaymentRequest request) {
        request.cancel();
        request.getMembershipIds().stream().filter(id -> !lockedMembership(id).counts() && !requests.isOnOpenRequest(id))
                .forEach(id -> memberships.setStatus(id, MembershipStatus.CANCELLED, null, "Request cancelled"));
    }

    /**
     * @return whether paying the request would still give something: not once everything on it was granted or paid for
     * otherwise
     */
    private boolean isStillNeeded(final PaymentRequest request) {
        return request.getMembershipIds().stream().anyMatch(id -> membershipRepository.findById(id)
                .map(membership -> !membership.counts() || request.isForLife(id) && !membership.isLifetime()).orElse(false));
    }

    /**
     * Reminds the payers of requests that nothing has happened to: sent once, when the request is older than the
     * reminder time and neither reported nor matched. A request whose memberships count already is not reminded.
     *
     * @return how many were reminded
     */
    @Transactional
    public int remind() {
        final var due = requests.findByStatusAndReminderSentAtIsNullAndCreatedAtBefore(PaymentStatus.OPEN,
                clock.instant().minus(properties.reminderAfter())).stream().filter(request -> request.getHolder() != null && isStillNeeded(request)).toList();

        if (due.isEmpty()) {
            return 0;
        }

        final Map<Holder, Spexare> people = contacts.of(due.stream().map(PaymentRequest::getHolder).distinct().toList());

        due.forEach(request -> {
            request.reminded(clock.instant());
            if (people.containsKey(request.getHolder())) {
                mails.reminder(people.get(request.getHolder()), view(request, null));
            }
        });
        return due.size();
    }

    @Transactional(readOnly = true)
    public List<PaymentView> requestsOf(final String userId) {
        final Holder holder = holderOf(userId);

        return (holder.isSpexare() ? requests.findBySpexareIdOrderByCreatedAtDesc(holder.spexareId())
                : requests.findByAccountIdOrderByCreatedAtDesc(holder.accountId())).stream().map(request -> view(request, null)).toList();
    }

    /**
     * @return every payment request of a spexare, newest first, for the board's page about a member
     */
    @Transactional(readOnly = true)
    public List<PaymentView> requestsOfSpexare(final String spexareId) {
        return requests.findBySpexareIdOrderByCreatedAtDesc(spexareId).stream().map(request -> view(request, null)).toList();
    }

    /**
     * @return the request, for code that needs its key
     */
    @Transactional(readOnly = true)
    public PaymentRequest entity(final String requestId) {
        return find(requestId);
    }

    /**
     * @param userId the caller's account; the request must be theirs unless they are the treasurer
     */
    @Transactional(readOnly = true)
    public PaymentView get(final String userId, final String requestId, final boolean treasurer) {
        final PaymentRequest request = find(requestId);

        if (!treasurer && !ownedBy(request, userId)) {
            throw new AccessDeniedException("Not your payment request");
        }
        return view(request, treasurer && request.getHolder() != null ? contacts.of(request.getHolder()).orElse(null) : null);
    }

    /**
     * The requests that wait for the treasurer: not yet paid, oldest first, with who they are for.
     */
    @Transactional(readOnly = true)
    public List<PaymentView> waiting() {
        final var open = requests.findByStatusInOrderByCreatedAtAsc(List.of(PaymentStatus.OPEN, PaymentStatus.REPORTED));
        final Map<Holder, Spexare> people = contacts.of(open.stream().map(PaymentRequest::getHolder).filter(java.util.Objects::nonNull).distinct().toList());

        return open.stream().map(request -> view(request, request.getHolder() == null ? null : people.get(request.getHolder()))).toList();
    }

    private static String years(final PaymentView view) {
        return view.memberships().stream().map(item -> item.lifetime() ? "livstid från " + item.year() : String.valueOf(item.year()))
                .collect(Collectors.joining(", "));
    }

    private boolean ownedBy(final PaymentRequest request, final String userId) {
        return request.getHolder() != null && request.getHolder().equals(holderOf(userId));
    }

    private String nameOf(final PaymentRequest request) {
        return contacts.of(request.getHolder()).map(Spexare::name).orElse(request.getHolder().id());
    }

    /**
     * @param request          the one request that pays for them all
     * @param included         how many memberships it covers
     * @param alreadyMembers   the spexare who were members for the year already and are left out
     * @param alreadyRequested the spexare who are on another request that can still be paid, and are left out
     * @param existing         whether the application had asked with this key before, so that this is that request again
     */
    public record RevivalRequest(PaymentView request, int included, List<String> alreadyMembers,
                                 List<String> alreadyRequested, boolean existing) {
    }

    /**
     * A revival pays the year's fee for its participants (spec 5.7): one request for the lot, which the treasurer matches
     * as usual, and the memberships become {@code PAID} with the revival as the payer. Participants who are members
     * for the year already, or are on another request that can still be paid, are left out and reported.
     *
     * <p>Asking again with the same {@code key} gives the request that was made, not another: a sync that is resumed does
     * not ask for the same money twice. A request that was cancelled is not given again.
     *
     * @param source     the application that asks, by its client
     * @param key        the application's own key for the request (e.g. the revival and the year), or null for none
     * @param payerLabel who pays, e.g. the revival's name and year
     */
    @Transactional
    public RevivalRequest requestForRevival(final String actor, final String source, final String key, final String payerLabel,
                                            final List<String> spexareIds, final String feeLevelId) {
        if (payerLabel == null || payerLabel.isBlank()) {
            throw new IllegalArgumentException("Say who pays");
        }
        if (key != null && !key.isBlank()) {
            final var earlier = requests.findFirstByExternalSourceAndExternalReferenceOrderByCreatedAtDesc(source, key.strip());

            if (earlier.isPresent() && earlier.get().getStatus() != PaymentStatus.CANCELLED) {
                return new RevivalRequest(view(earlier.get(), null), earlier.get().getMembershipIds().size(), List.of(), List.of(), true);
            }
        }

        final FeeLevel level = fees.findById(feeLevelId).orElseThrow(() -> new IllegalArgumentException("Unknown fee"));

        if (level.getKind() != FeeKind.STANDARD || level.getYear() == null || level.isRetired()) {
            throw new IllegalArgumentException("Pick a standard yearly fee");
        }

        final int year = level.getYear();
        final Set<String> membershipIds = new LinkedHashSet<>();
        final List<String> already = new java.util.ArrayList<>();
        final List<String> requested = new java.util.ArrayList<>();

        lock(spexareIds.stream().map(Holder::spexare).toList());
        for (final String spexareId : new LinkedHashSet<>(spexareIds)) {
            final List<Membership> held = membershipRepository.findBySpexareId(spexareId);

            if (held.stream().anyMatch(existing -> existing.getType().equals(level.getType())
                    && existing.counts() && (existing.isLifetime() && existing.getYear() <= year || existing.getYear() == year))) {
                already.add(spexareId);
            } else if (held.stream().anyMatch(existing -> existing.getType().equals(level.getType()) && existing.getYear() == year
                    && requests.isOnOpenRequest(existing.getId()))) {
                requested.add(spexareId);
            } else {
                membershipIds.add(memberships.record(Holder.spexare(spexareId), level.getType(), year, false, MembershipStatus.PENDING, null, null).getId());
            }
        }
        if (membershipIds.isEmpty()) {
            throw new IllegalArgumentException("Everyone is a member for " + year + " already, or is on a request that is waiting to be paid");
        }

        final PaymentRequest request = PaymentRequest.forRevival(newReference(Year.now(clock.withZone(ZONE)).getValue()), payerLabel.strip(),
                level.getAmount() * membershipIds.size(), actor, membershipIds, clock.instant());

        request.external(source, key == null || key.isBlank() ? null : key.strip());
        return new RevivalRequest(view(requests.save(request), null), membershipIds.size(), already, requested, false);
    }

    /**
     * What became of a request that an application made: whether it has been paid. Only the application that made it may ask.
     */
    @Transactional(readOnly = true)
    public RevivalRequest revivalRequest(final String source, final String requestId) {
        final PaymentRequest request = find(requestId);

        if (!source.equals(request.getExternalSource())) {
            throw new AccessDeniedException("Not your payment request");
        }
        return new RevivalRequest(view(request, null), request.getMembershipIds().size(), List.of(), List.of(), true);
    }

    private PaymentRequest find(final String id) {
        return requests.findById(id).orElseThrow(() -> new IllegalArgumentException("Unknown payment request " + id));
    }

    /**
     * The request, locked for the rest of the transaction, for the methods that change it.
     */
    private PaymentRequest findForUpdate(final String id) {
        return requests.findLockedById(id).orElseThrow(() -> new IllegalArgumentException("Unknown payment request " + id));
    }

    private String newReference(final int year) {
        for (int i = 0; i < MAX_REFERENCE_TRIES; i++) {
            final String reference = PaymentReference.generate(Year.of(year));

            if (!requests.existsByReference(reference)) {
                return reference;
            }
        }
        throw new IllegalStateException("Could not make a free reference");
    }

    static MembershipHow membershipHow(final PaymentHow how) {
        return switch (how) {
            case SWISH -> MembershipHow.SWISH;
            case BANK_TRANSFER -> MembershipHow.BANK_TRANSFER;
            case CASH -> MembershipHow.CASH;
            case ONLINE -> MembershipHow.ONLINE;
        };
    }

    /**
     * Where members pay: what every payment page and email shows.
     */
    public PaymentView.Payee payee() {
        return new PaymentView.Payee(properties.swishNumber(), properties.bankgiro(), properties.bankAccount(), properties.payeeName());
    }

    /**
     * @return what a request pays for, by year
     */
    List<PaymentView.Item> items(final PaymentRequest request) {
        return request.getMembershipIds().stream()
                .map(id -> membershipRepository.findById(id).orElse(null)).filter(java.util.Objects::nonNull)
                .sorted(java.util.Comparator.comparingInt(Membership::getYear))
                .map(m -> new PaymentView.Item(m.getId(), m.getYear(), request.isForLife(m.getId()), m.getStatus().name(), m.getSpexareId(), m.getFamilyId() != null)).toList();
    }

    private PaymentView view(final PaymentRequest request, final Spexare spexare) {
        final List<PaymentView.Item> items = items(request);

        return new PaymentView(request.getId(), request.getReference(), request.getAmount(), request.getStatus(), request.getCreatedAt(),
                request.getReportedAt(), request.getPaidBy(), request.getSpexareId(),
                spexare != null ? spexare.name() : request.getPayerLabel(), items,
                payee(), null, paidSoFar(request),
                request.getFamilyNote(), request.getFamilyId() != null,
                request.getFamilyId() != null && items.stream().map(PaymentView.Item::spexareId).distinct().count() < 2,
                request.getExternalSource(), request.getExternalReference(), refunded(request));
    }
}
