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

import nu.fgv.membership.server.access.AccessService;
import nu.fgv.membership.server.account.AccountStatusService;
import nu.fgv.membership.server.board.AuditService;
import nu.fgv.membership.server.board.PersonalLinkService;
import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.external.DefaultAccessService;
import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.membership.Holder;
import nu.fgv.membership.server.membership.Membership;
import nu.fgv.membership.server.membership.MembershipRepository;
import nu.fgv.membership.server.payment.AccessProfile;
import nu.fgv.membership.server.payment.HolderContacts;
import nu.fgv.membership.server.payment.PaymentHow;
import nu.fgv.membership.server.payment.PaymentMails;
import nu.fgv.membership.server.payment.PaymentService;
import nu.fgv.membership.server.payment.PaymentView;
import nu.fgv.membership.server.payment.Spexare;
import nu.fgv.membership.server.payment.SpexregisterClient;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Approving a new account (spec 5.12): the administrator links it to a spexare (existing, new or none) and decides about
 * a membership (none, ask them to pay, or grant it now). The access comes from the membership: when one of the holder's
 * memberships counts, the account gets the default access of its kind.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class ApprovalService {

    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);
    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    private static final int MAX_NEW_ACCOUNTS = 500;

    /**
     * Which spexare the account is linked to.
     */
    public enum SpexareChoice {
        /**
         * One the administrator found in Spexregister
         */
        EXISTING,
        /**
         * Created from the account's name and email address, or found there by that address
         */
        NEW,
        /**
         * Not a spexare: a support member, or someone who needs access but no membership
         */
        NONE
    }

    /**
     * What happens about a membership.
     */
    public enum MembershipChoice {
        /**
         * No membership: the administrator gives access by hand, and the account is exempt from paying (spec 5.14)
         */
        NONE,
        /**
         * A payment request is emailed with a personal link; the access comes when it is paid
         */
        REQUEST,
        /**
         * Granted without a fee, with a note
         */
        WAIVE,
        /**
         * Paid already, e.g. in cash: the payment is recorded as by the treasurer
         */
        PAID
    }

    /**
     * @param spexareId  the spexare, for {@link SpexareChoice#EXISTING}
     * @param feeLevelId the fee that decides the kind, year and amount; not for {@link MembershipChoice#NONE}
     * @param paidOn     for {@link MembershipChoice#PAID}; today when null
     * @param amount     for {@link MembershipChoice#PAID}; the fee's when null
     * @param how        for {@link MembershipChoice#PAID}
     * @param note       why: the waiver's note, the payment's note, or why an account without a membership is exempt
     * @param notifyUser whether the user is emailed when the access comes
     */
    public record Approval(SpexareChoice spexare, @Nullable String spexareId, MembershipChoice membership, @Nullable String feeLevelId,
                           @Nullable LocalDate paidOn, @Nullable Integer amount, @Nullable PaymentHow how, @Nullable String note,
                           boolean notifyUser) {
    }

    /**
     * @param user      the account
     * @param spexareId the spexare it was linked to when it was approved and waits for a payment, or null
     * @param waiting   whether it was approved and waits for a membership to count
     */
    public record NewAccount(KeycloakUser user, @Nullable String spexareId, boolean waiting) {
    }

    private final KeycloakAdmin keycloak;
    private final SpexregisterClient spexregister;
    private final PaymentService payments;
    private final PersonalLinkService links;
    private final PaymentMails mails;
    private final HolderContacts contacts;
    private final DefaultAccessService defaults;
    private final AccessService access;
    private final AccountStatusService statuses;
    private final PendingApprovalRepository pending;
    private final MembershipRepository memberships;
    private final AuditService audit;
    private final MembershipProperties properties;
    private final Clock clock;
    private final String webUrl;

    @SuppressWarnings("java:S107")
    public ApprovalService(final KeycloakAdmin keycloak, final SpexregisterClient spexregister, final PaymentService payments,
                           final PersonalLinkService links, final PaymentMails mails, final HolderContacts contacts,
                           final DefaultAccessService defaults, final AccessService access, final AccountStatusService statuses,
                           final PendingApprovalRepository pending, final MembershipRepository memberships, final AuditService audit,
                           final MembershipProperties properties, final Clock clock, @Value("${membership.web-url}") final String webUrl) {
        this.keycloak = keycloak;
        this.spexregister = spexregister;
        this.payments = payments;
        this.links = links;
        this.mails = mails;
        this.contacts = contacts;
        this.defaults = defaults;
        this.access = access;
        this.statuses = statuses;
        this.pending = pending;
        this.memberships = memberships;
        this.audit = audit;
        this.properties = properties;
        this.clock = clock;
        this.webUrl = webUrl;
    }

    /**
     * Registrants whose email is verified and who wait for approval, oldest first, with whether they were approved
     * already and wait for a payment.
     */
    @Transactional(readOnly = true)
    public List<NewAccount> newAccounts() {
        return keycloak.groupMembers(properties.keycloak().pendingGroup(), 0, MAX_NEW_ACCOUNTS).stream()
                .filter(KeycloakUser::emailVerified)
                .sorted(Comparator.comparing((KeycloakUser user) -> user.createdTimestamp() == null ? 0L : user.createdTimestamp()))
                .map(user -> {
                    final Optional<PendingApproval> waiting = pending.findById(user.id());

                    return new NewAccount(user, waiting.map(PendingApproval::getSpexareId).orElse(null), waiting.isPresent());
                }).toList();
    }

    /**
     * Approves a new account (spec 5.12). The spexare is linked first, whatever the membership choice, so Spexregister
     * knows the user before any access is given.
     *
     * @param actor the administrator, by Keycloak subject
     */
    @Transactional
    public void approve(final String actor, final String userId, final Approval approval) {
        final KeycloakUser user = keycloak.findUser(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user " + userId));

        if (!keycloak.isMemberOfGroup(userId, properties.keycloak().pendingGroup())) {
            throw new IllegalStateException("The account is approved already");
        }
        if (!user.emailVerified()) {
            throw new IllegalStateException("The account has not verified its email address yet");
        }
        if (pending.existsById(userId)) {
            throw new IllegalStateException("The account is approved already and waits for a payment");
        }
        if (approval.membership() != MembershipChoice.NONE && approval.feeLevelId() == null) {
            throw new IllegalArgumentException("Pick the fee");
        }

        final @Nullable String spexareId = linkSpexare(user, approval);
        final Holder holder = spexareId != null ? Holder.spexare(spexareId) : Holder.account(userId);

        if (spexareId != null) {
            payments.moveToSpexare(userId, spexareId);
        }
        switch (approval.membership()) {
            case NONE -> {
                statuses.exempt(actor, userId, null, approval.note() == null || approval.note().isBlank()
                        ? null : "Approved without a membership: " + approval.note().strip());
                audit.log(actor, "ACCOUNT_APPROVED", userId, "no membership" + (spexareId == null ? "" : ", spexare " + spexareId));
                return;
            }
            case REQUEST -> {
                pending.save(new PendingApproval(userId, spexareId, approval.notifyUser(), actor, clock.instant()));
                if (!countsAlready(holder, approval.feeLevelId())) {
                    sendRequest(actor, user, holder, approval.feeLevelId());
                }
            }
            case WAIVE -> {
                pending.save(new PendingApproval(userId, spexareId, approval.notifyUser(), actor, clock.instant()));
                if (!countsAlready(holder, approval.feeLevelId())) {
                    payments.waive(holder, approval.feeLevelId(), approval.note());
                }
            }
            case PAID -> {
                pending.save(new PendingApproval(userId, spexareId, approval.notifyUser(), actor, clock.instant()));
                if (!countsAlready(holder, approval.feeLevelId())) {
                    recordPaid(actor, holder, approval);
                }
            }
        }
        audit.log(actor, "ACCOUNT_APPROVED", userId, approval.membership().name().toLowerCase()
                + (spexareId == null ? "" : ", spexare " + spexareId));
    }

    /**
     * A membership started to count: accounts that wait for their holder get their access. Called once the change has
     * committed; a failure leaves the account waiting, and the daily job tries again ({@link #settleWaiting()}).
     */
    @Transactional
    public void membershipCounted(final String membershipId) {
        memberships.findById(membershipId).filter(Membership::counts).ifPresent(membership -> {
            final Holder holder = Holder.of(membership);
            final List<PendingApproval> waiting = holder.isSpexare() ? pending.findBySpexareId(holder.spexareId())
                    : pending.findById(holder.accountId()).stream().toList();

            waiting.forEach(approval -> settle(approval, membership));
        });
    }

    /**
     * Gives the access to every waiting account whose holder has a membership that counts this year: catches what a
     * failure at the time left behind.
     *
     * @return how many got their access
     */
    @Transactional
    public int settleWaiting() {
        final int year = Year.now(clock.withZone(ZONE)).getValue();
        int settled = 0;

        for (final PendingApproval approval : pending.findAll()) {
            final Optional<Membership> counting = memberships.findByHolder(approval.holder()).stream()
                    .filter(m -> m.counts() && (m.getYear() == year || m.isLifetime() && m.getYear() <= year)).findFirst();

            if (counting.isPresent() && settle(approval, counting.get())) {
                settled++;
            }
        }
        return settled;
    }

    private boolean settle(final PendingApproval approval, final Membership membership) {
        try {
            final Optional<KeycloakUser> user = keycloak.findUser(approval.getAccountId());

            if (user.isEmpty() || !keycloak.isMemberOfGroup(approval.getAccountId(), properties.keycloak().pendingGroup())) {
                // Deleted, or given access by hand meanwhile: nothing left to do
                pending.delete(approval);
                return false;
            }
            defaults.grant(approval.getCreatedBy(), approval.getAccountId(), membership.isSupport() ? AccessProfile.SUPPORT : AccessProfile.MEMBER);
            if (keycloak.isMemberOfGroup(approval.getAccountId(), properties.keycloak().pendingGroup())) {
                log.warn("The default access of {} gives no application; account {} still waits for approval",
                        membership.isSupport() ? "support members" : "members", approval.getAccountId());
                return false;
            }
            if (approval.isNotify()) {
                access.notifyApproved(approval.getAccountId());
            }
            mails.newMemberNotice(user.get().displayName(), membership.isLifetime() ? "livstid från " + membership.getYear() : String.valueOf(membership.getYear()));
            audit.log(approval.getCreatedBy(), "ACCOUNT_ACCESS_GIVEN", approval.getAccountId(), (membership.isSupport() ? "support " : "") + membership.getYear());
            pending.delete(approval);
            return true;
        } catch (final RuntimeException e) {
            log.error("Could not give account {} its access; it keeps waiting", approval.getAccountId(), e);
            return false;
        }
    }

    private @Nullable String linkSpexare(final KeycloakUser user, final Approval approval) {
        final String spexareId = switch (approval.spexare()) {
            case EXISTING -> {
                if (approval.spexareId() == null || approval.spexareId().isBlank()) {
                    throw new IllegalArgumentException("Pick the spexare");
                }
                yield approval.spexareId();
            }
            case NEW -> spexregister.create(user.firstName() == null || user.firstName().isBlank() ? user.displayName() : user.firstName(),
                    user.lastName() == null || user.lastName().isBlank() ? "-" : user.lastName(), user.email()).id();
            case NONE -> null;
        };

        if (spexareId != null) {
            spexregister.link(user.id(), spexareId);
        }
        return spexareId;
    }

    /**
     * @return whether the holder has a membership that counts for the fee's year already (a spexare who paid this year),
     * in which case nothing is asked for and the access comes at once
     */
    private boolean countsAlready(final Holder holder, final String feeLevelId) {
        final int year = payments.yearOfFee(feeLevelId);
        final Optional<Membership> counting = memberships.findByHolder(holder).stream()
                .filter(m -> m.getType().equals(Membership.FGV) && m.counts() && (m.getYear() == year || m.isLifetime() && m.getYear() <= year))
                .findFirst();

        counting.ifPresent(membership -> membershipCounted(membership.getId()));
        return counting.isPresent();
    }

    private void sendRequest(final String actor, final KeycloakUser user, final Holder holder, final String feeLevelId) {
        final PaymentView request = payments.request(holder, actor, List.of(feeLevelId), null, List.of());
        final String token = links.create(payments.entity(request.id()));
        final Optional<Spexare> contact = contacts.of(holder).map(found -> found.withLanguage(user.locale()));

        if (contact.isEmpty() || !mails.paymentLink(contact.get(), request, webUrl + "/pay/" + token)) {
            log.warn("Could not email the payment request {} for a new account", request.reference());
        }
    }

    private void recordPaid(final String actor, final Holder holder, final Approval approval) {
        final PaymentView request = payments.request(holder, actor, List.of(approval.feeLevelId()), null, List.of());

        if (approval.how() == null) {
            throw new IllegalArgumentException("Say how it was paid");
        }
        payments.recordPayment(actor, request.id(), approval.paidOn() == null ? LocalDate.now(clock.withZone(ZONE)) : approval.paidOn(),
                approval.amount() == null ? request.amount() : approval.amount(), approval.how(),
                approval.note() == null || approval.note().isBlank() ? null : approval.note().strip());
    }
}
