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

import nu.fgv.membership.server.access.AccessService;
import nu.fgv.membership.server.approval.ApprovalService;
import nu.fgv.membership.server.board.PersonalLinkService;
import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.external.AppSetting;
import nu.fgv.membership.server.external.AppSettingRepository;
import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.membership.Holder;
import nu.fgv.membership.server.payment.FeeKind;
import nu.fgv.membership.server.payment.FeeLevel;
import nu.fgv.membership.server.payment.FeeService;
import nu.fgv.membership.server.payment.HolderContacts;
import nu.fgv.membership.server.payment.PaymentMails;
import nu.fgv.membership.server.payment.PaymentRequest;
import nu.fgv.membership.server.payment.PaymentRequestRepository;
import nu.fgv.membership.server.payment.PaymentService;
import nu.fgv.membership.server.payment.PaymentSettings;
import nu.fgv.membership.server.payment.PaymentView;
import nu.fgv.membership.server.payment.Spexare;
import nu.fgv.membership.server.payment.SpexregisterClient;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Accounts that follow payment (spec 5.14): from the payment deadline, an account whose holder has no membership that
 * counts for the year is disabled, keeping its roles, and paying enables it again. Before the deadline the account is
 * warned once. New accounts waiting for approval, exempt accounts and the last administrator are left alone, and nothing
 * is disabled in the year the rule is first run.
 *
 * <p>Each account is handled in a transaction of its own, and one that fails is logged and left for the next run. Keycloak
 * and the mail server are not part of a transaction: were the whole run one, a failure halfway would roll back the
 * statuses of accounts that Keycloak had disabled already, and paying would never enable them again.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class AccountRuleService {

    static final String FIRST_YEAR = "accounts.first-year";
    static final String SYSTEM = "system";

    private static final Logger log = LoggerFactory.getLogger(AccountRuleService.class);
    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    private static final int PAGE = 500;
    private static final String SERVICE_ACCOUNT = "service-account-";

    /**
     * @param user   the account
     * @param holder whose membership is missing: the spexare the account is linked to, or the account
     */
    public record Unpaid(KeycloakUser user, Holder holder) {
    }

    private final KeycloakAdmin keycloak;
    private final SpexregisterClient spexregister;
    private final AccountStatusRepository statuses;
    private final AccessService access;
    private final ApprovalService approvals;
    private final PaymentService payments;
    private final PaymentRequestRepository requests;
    private final FeeService fees;
    private final PersonalLinkService links;
    private final PaymentMails mails;
    private final HolderContacts contacts;
    private final PaymentSettings settings;
    private final AppSettingRepository appSettings;
    private final MembershipProperties properties;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final String webUrl;
    private final TransactionTemplate transactions;

    @SuppressWarnings("java:S107")
    public AccountRuleService(final KeycloakAdmin keycloak, final SpexregisterClient spexregister, final AccountStatusRepository statuses,
                              final AccessService access, final ApprovalService approvals, final PaymentService payments,
                              final PaymentRequestRepository requests, final FeeService fees, final PersonalLinkService links,
                              final PaymentMails mails, final HolderContacts contacts, final PaymentSettings settings,
                              final AppSettingRepository appSettings, final MembershipProperties properties, final JdbcClient jdbc,
                              final Clock clock, @Value("${membership.web-url}") final String webUrl,
                              final PlatformTransactionManager transactionManager) {
        this.keycloak = keycloak;
        this.spexregister = spexregister;
        this.statuses = statuses;
        this.access = access;
        this.approvals = approvals;
        this.payments = payments;
        this.requests = requests;
        this.fees = fees;
        this.links = links;
        this.mails = mails;
        this.contacts = contacts;
        this.settings = settings;
        this.appSettings = appSettings;
        this.properties = properties;
        this.jdbc = jdbc;
        this.clock = clock;
        this.webUrl = webUrl;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    /**
     * The daily run: waiting approvals and paid accounts first, then the warnings before the deadline and the disabling
     * from it.
     *
     * @return how many accounts it changed or emailed
     */
    public int run() {
        final LocalDate today = LocalDate.now(clock.withZone(ZONE));
        final int year = today.getYear();
        final int firstYear = firstYear(year);
        final LocalDate deadline = settings.paymentDeadline().atYear(year);
        final LocalDate warnFrom = deadline.minusDays(settings.warningDays());
        int handled = approvals.settleWaiting() + enablePaid();

        if (year < firstYear || today.isBefore(warnFrom)) {
            return handled;
        }
        for (final Unpaid unpaid : unpaid(today)) {
            try {
                if (today.isBefore(deadline) ? warn(unpaid, year, deadline) : disableAndTell(unpaid, year)) {
                    handled++;
                }
            } catch (final RuntimeException e) {
                log.error("Could not apply the payment rule to account {}; the next run tries again", unpaid.user().id(), e);
            }
        }
        return handled;
    }

    /**
     * Warns the account once a year before the deadline; the warning is remembered with the request it names.
     */
    private boolean warn(final Unpaid unpaid, final int year, final LocalDate deadline) {
        return Boolean.TRUE.equals(transactions.execute(_ -> {
            final AccountStatus status = statusOf(unpaid.user().id());

            if (status.wasWarned(year) || !notify(unpaid, year, (request, link, contact) ->
                    mails.unpaidWarning(contact, request, link, deadline.toString(), year))) {
                return false;
            }
            status.warned(year, clock.instant());
            statuses.save(status);
            return true;
        }));
    }

    /**
     * Disables the account and records why in one transaction, and only then tells the holder: a failure to tell them
     * leaves the account disabled and its status saying so, which paying undoes.
     */
    private boolean disableAndTell(final Unpaid unpaid, final int year) {
        if (!Boolean.TRUE.equals(transactions.execute(_ -> disable(unpaid, statusOf(unpaid.user().id()))))) {
            return false;
        }
        transactions.executeWithoutResult(_ -> notify(unpaid, year, (request, link, contact) -> mails.unpaidDisabled(contact, request, link, year)));
        return true;
    }

    private AccountStatus statusOf(final String accountId) {
        return statuses.findById(accountId).orElseGet(() -> new AccountStatus(accountId, clock.instant()));
    }

    /**
     * Enables every account disabled for not paying whose holder now has a membership that counts for the year, or that
     * is exempt; called when a membership starts to count, and by the daily run.
     *
     * @return how many were enabled
     */
    public int enablePaid() {
        final List<AccountStatus> disabled = statuses.findByDisabledReason(DisabledReason.UNPAID);

        if (disabled.isEmpty()) {
            return 0;
        }

        final LocalDate today = LocalDate.now(clock.withZone(ZONE));
        final Map<String, String> linked = spexregister.linksOf(disabled.stream().map(AccountStatus::getAccountId).toList());
        final Set<Holder> paid = holdersThatCount(today.getYear());
        int enabled = 0;

        for (final AccountStatus status : disabled) {
            final Holder holder = holderOf(status.getAccountId(), linked);

            if (!paid.contains(holder) && !status.isExemptOn(today)) {
                continue;
            }
            try {
                transactions.executeWithoutResult(_ -> {
                    access.setEnabled(SYSTEM, status.getAccountId(), true);
                    status.enabled(clock.instant());
                    statuses.save(status);
                });
                enabled++;
            } catch (final RuntimeException e) {
                log.error("Could not enable account {} again after it was paid for", status.getAccountId(), e);
            }
        }
        return enabled;
    }

    /**
     * An administrator activated an account disabled for not paying: it is exempt until the end of the year, so that the
     * daily run does not disable it again.
     */
    @Transactional
    public void activatedByHand(final String actor, final String accountId) {
        statuses.findById(accountId).filter(status -> status.getDisabledReason() == DisabledReason.UNPAID).ifPresent(status -> {
            final LocalDate today = LocalDate.now(clock.withZone(ZONE));

            status.enabled(clock.instant());
            status.exempt(LocalDate.of(today.getYear(), 12, 31), "Activated by hand by " + actor, clock.instant());
        });
    }

    /**
     * @return whether the account is disabled because it was not paid for
     */
    public boolean isDisabledForNotPaying(final String accountId) {
        return statuses.findById(accountId).map(status -> status.getDisabledReason() == DisabledReason.UNPAID).orElse(false);
    }

    /**
     * Every enabled, approved account whose holder has no membership that counts for the year and that is not exempt:
     * who the rule would disable, for administrators to see before the deadline.
     */
    @Transactional(readOnly = true)
    public List<Unpaid> unpaid(final LocalDate today) {
        final List<KeycloakUser> accounts = new ArrayList<>();
        final Set<String> waiting = new HashSet<>();
        final String pendingGroup = properties.keycloak().pendingGroup();

        for (int first = 0; ; first += PAGE) {
            final List<KeycloakUser> page = keycloak.groupMembers(pendingGroup, first, PAGE);

            page.forEach(user -> waiting.add(user.id()));
            if (page.size() < PAGE) {
                break;
            }
        }
        for (int first = 0; ; first += PAGE) {
            final List<KeycloakUser> page = keycloak.findUsers("", first, PAGE);

            page.stream().filter(KeycloakUser::enabled).filter(user -> !waiting.contains(user.id()))
                    .filter(user -> user.username() == null || !user.username().startsWith(SERVICE_ACCOUNT))
                    .forEach(accounts::add);
            if (page.size() < PAGE) {
                break;
            }
        }
        if (accounts.isEmpty()) {
            return List.of();
        }

        final Map<String, String> linked = spexregister.linksOf(accounts.stream().map(KeycloakUser::id).toList());
        final Set<Holder> paid = holdersThatCount(today.getYear());

        return accounts.stream()
                .map(user -> new Unpaid(user, holderOf(user.id(), linked)))
                .filter(unpaid -> !paid.contains(unpaid.holder()))
                .filter(unpaid -> statuses.findById(unpaid.user().id()).map(status -> !status.isExemptOn(today)).orElse(true))
                .sorted(Comparator.comparing(unpaid -> unpaid.user().displayName()))
                .toList();
    }

    private boolean disable(final Unpaid unpaid, final AccountStatus status) {
        try {
            access.setEnabled(SYSTEM, unpaid.user().id(), false);
        } catch (final IllegalStateException e) {
            // The last administrator of Medlemskap is never disabled
            log.warn("Account {} is not paid for but is not disabled: {}", unpaid.user().id(), e.getMessage());
            return false;
        }
        status.disabled(DisabledReason.UNPAID, clock.instant());
        statuses.save(status);
        return true;
    }

    @FunctionalInterface
    private interface Notice {
        boolean send(PaymentView request, String link, Spexare contact);
    }

    /**
     * Emails the holder a request for the year with a personal link: one that can still be paid, or a new one for the
     * year's fee (the highest standard fee for a spexare, the highest support fee for an account).
     *
     * @return whether it was sent
     */
    private boolean notify(final Unpaid unpaid, final int year, final Notice notice) {
        try {
            if (payments.isOnAnothersRequest(unpaid.holder(), year)) {
                log.info("Account {} is not asked to pay for {}: somebody else's request pays for it", unpaid.user().id(), year);
                return false;
            }

            final Optional<PaymentRequest> request = openRequest(unpaid.holder(), year).or(() -> newRequest(unpaid.holder(), year));

            if (request.isEmpty()) {
                log.warn("There is no fee for {} to ask account {} to pay", year, unpaid.user().id());
                return false;
            }

            final Optional<Spexare> contact = contacts.of(unpaid.holder()).filter(c -> c.email() != null && !c.email().isBlank())
                    .or(() -> Optional.of(new Spexare(unpaid.user().id(), "", "", unpaid.user().email())))
                    .map(c -> c.withLanguage(unpaid.user().locale()));

            return notice.send(payments.get(SYSTEM, request.get().getId(), true), webUrl + "/pay/" + links.create(request.get()), contact.get());
        } catch (final RuntimeException e) {
            log.error("Could not email account {} about paying for {}", unpaid.user().id(), year, e);
            return false;
        }
    }

    private Optional<PaymentRequest> openRequest(final Holder holder, final int year) {
        final List<PaymentRequest> held = holder.isSpexare() ? requests.findBySpexareIdOrderByCreatedAtDesc(holder.spexareId())
                : requests.findByAccountIdOrderByCreatedAtDesc(holder.accountId());

        return held.stream().filter(PaymentRequest::isPayable).filter(request -> payments.yearsOf(request).contains(year)).findFirst();
    }

    private Optional<PaymentRequest> newRequest(final Holder holder, final int year) {
        final FeeKind kind = holder.isSpexare() ? FeeKind.STANDARD : FeeKind.SUPPORT;

        return fees.available(year).stream().filter(level -> level.getKind() == kind && level.getYear() != null && level.getYear() == year)
                .max(Comparator.comparingInt(FeeLevel::getAmount))
                .map(level -> payments.entity(payments.request(holder, SYSTEM, List.of(level.getId()), null, List.of()).id()));
    }

    private static Holder holderOf(final String accountId, final Map<String, String> linked) {
        final @Nullable String spexareId = linked.get(accountId);

        return spexareId != null ? Holder.spexare(spexareId) : Holder.account(accountId);
    }

    private Set<Holder> holdersThatCount(final int year) {
        return new HashSet<>(jdbc.sql("""
                        SELECT spexare_id, account_id FROM membership
                        WHERE type = 'FGV' AND status IN ('PAID', 'WAIVED') AND (membership_year = :year OR (lifetime AND membership_year <= :year))""")
                .param("year", year).query((rs, i) -> new Holder(rs.getString("spexare_id"), rs.getString("account_id"))).list());
    }

    /**
     * Nothing is disabled in the year the rule is first run: the first year it applies is written down then.
     */
    private int firstYear(final int year) {
        return appSettings.findById(FIRST_YEAR).map(setting -> Integer.parseInt(setting.getValue())).orElseGet(() -> {
            appSettings.save(new AppSetting(FIRST_YEAR, String.valueOf(year + 1)));
            return year + 1;
        });
    }
}
