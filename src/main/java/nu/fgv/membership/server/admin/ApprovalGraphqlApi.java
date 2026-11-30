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
package nu.fgv.membership.server.admin;

import nu.fgv.membership.server.account.AccountRuleService;
import nu.fgv.membership.server.account.AccountStatus;
import nu.fgv.membership.server.account.AccountStatusService;
import nu.fgv.membership.server.admin.AccountUser.UserStatus;
import nu.fgv.membership.server.approval.ApprovalService;
import nu.fgv.membership.server.payment.PaymentHow;
import org.jspecify.annotations.Nullable;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.graphql.data.method.annotation.SchemaMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Controller;

import java.time.LocalDate;
import java.util.List;

/**
 * Approving new accounts and exempting accounts from paying (spec 5.12, 5.14), for {@code ADMIN} only.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Controller
@PreAuthorize("hasRole('fgv-membership_ADMIN')")
public class ApprovalGraphqlApi {

    private final ApprovalService approvals;
    private final AccountStatusService statuses;
    private final UserAdminService users;
    private final AccountRuleService accounts;

    public ApprovalGraphqlApi(final ApprovalService approvals, final AccountStatusService statuses, final UserAdminService users,
                              final AccountRuleService accounts) {
        this.approvals = approvals;
        this.statuses = statuses;
        this.users = users;
        this.accounts = accounts;
    }

    public record NewAccountView(AccountUser user, boolean waiting, @Nullable String spexareId) {
    }

    public record ApproveAccountInput(ApprovalService.SpexareChoice spexare, @Nullable String spexareId, ApprovalService.MembershipChoice membership,
                                      @Nullable String feeLevelId, @Nullable String paidOn, @Nullable Integer amount, @Nullable PaymentHow how,
                                      @Nullable String note, @Nullable Boolean notifyUser) {
    }

    @QueryMapping
    public List<NewAccountView> newAccounts() {
        return approvals.newAccounts().stream().map(this::view).toList();
    }

    @MutationMapping
    public NewAccountView approveAccount(@AuthenticationPrincipal final Jwt actor, @Argument final String userId, @Argument final ApproveAccountInput input) {
        approvals.approve(actor.getSubject(), userId, new ApprovalService.Approval(input.spexare(), input.spexareId(), input.membership(),
                input.feeLevelId(), input.paidOn() == null || input.paidOn().isBlank() ? null : LocalDate.parse(input.paidOn()), input.amount(),
                input.how(), input.note(), input.notifyUser() == null || input.notifyUser()));
        return approvals.newAccounts().stream().filter(account -> account.user().id().equals(userId)).findFirst().map(this::view)
                .orElseGet(() -> new NewAccountView(users.get(userId), false, null));
    }

    public record UnpaidAccountView(AccountUser user, @Nullable String spexareId) {
    }

    /**
     * Who the rule would disable today: approved, enabled, not exempt, and without a membership that counts this year.
     */
    @QueryMapping
    public List<UnpaidAccountView> unpaidAccounts() {
        return accounts.unpaid(LocalDate.now(java.time.ZoneId.of("Europe/Stockholm"))).stream()
                .map(unpaid -> new UnpaidAccountView(AccountUser.of(unpaid.user(), UserStatus.ACTIVE, null, List.of()), unpaid.holder().spexareId()))
                .toList();
    }

    @MutationMapping
    public AccountUser setAccountExempt(@AuthenticationPrincipal final Jwt actor, @Argument final String userId, @Argument final @Nullable String until,
                                        @Argument final String note) {
        statuses.exempt(actor.getSubject(), userId, until == null || until.isBlank() ? null : LocalDate.parse(until), note);
        return users.get(userId);
    }

    @MutationMapping
    public AccountUser removeAccountExempt(@AuthenticationPrincipal final Jwt actor, @Argument final String userId) {
        statuses.notExempt(actor.getSubject(), userId);
        return users.get(userId);
    }

    @SchemaMapping(typeName = "AccountUser")
    public boolean exempt(final AccountUser user) {
        return statuses.of(user.id()).map(AccountStatus::isExempt).orElse(false);
    }

    @SchemaMapping(typeName = "AccountUser")
    public @Nullable String exemptUntil(final AccountUser user) {
        return statuses.of(user.id()).filter(AccountStatus::isExempt).map(AccountStatus::getExemptUntil).map(LocalDate::toString).orElse(null);
    }

    @SchemaMapping(typeName = "AccountUser")
    public @Nullable String exemptNote(final AccountUser user) {
        return statuses.of(user.id()).filter(AccountStatus::isExempt).map(AccountStatus::getExemptNote).orElse(null);
    }

    private NewAccountView view(final ApprovalService.NewAccount account) {
        return new NewAccountView(AccountUser.of(account.user(), UserStatus.PENDING, users.registrationMessage(account.user().id()), List.of()),
                account.waiting(), account.spexareId());
    }
}
