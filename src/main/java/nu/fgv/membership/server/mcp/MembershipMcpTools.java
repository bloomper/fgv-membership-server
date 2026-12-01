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
package nu.fgv.membership.server.mcp;

import nu.fgv.membership.server.application.Application;
import nu.fgv.membership.server.application.ApplicationService;
import nu.fgv.membership.server.board.MemberService;
import nu.fgv.membership.server.membership.Holder;
import nu.fgv.membership.server.membership.Membership;
import nu.fgv.membership.server.membership.MembershipRepository;
import nu.fgv.membership.server.payment.FeeKind;
import nu.fgv.membership.server.payment.FeeLevel;
import nu.fgv.membership.server.payment.FeeService;
import nu.fgv.membership.server.payment.PaymentService;
import nu.fgv.membership.server.payment.PaymentStatus;
import nu.fgv.membership.server.payment.PaymentView;
import nu.fgv.membership.server.util.security.MembershipRole;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * Medlemskap over MCP, read-only. Members read their own membership, payment requests, the fees and their application;
 * the board reads numbers only. No tool names another member, shows their contact details or payments, changes
 * anything or sends email.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class MembershipMcpTools {

    private final PaymentService payments;
    private final FeeService fees;
    private final MembershipRepository memberships;
    private final ApplicationService applications;
    private final MemberService members;
    private final McpToolSupport support;

    public MembershipMcpTools(final PaymentService payments, final FeeService fees, final MembershipRepository memberships,
                              final ApplicationService applications, final MemberService members, final McpToolSupport support) {
        this.payments = payments;
        this.fees = fees;
        this.memberships = memberships;
        this.applications = applications;
        this.members = members;
        this.support = support;
    }

    /**
     * @param linked       false when the account has no spexare; it may still hold support memberships
     * @param memberships  newest year first
     * @param requests     newest first
     */
    public record MyMembership(boolean linked, List<MembershipLine> memberships, List<Request> requests) {
    }

    public record MembershipLine(int year, boolean lifetime, String type, String status) {
    }

    /**
     * A payment request of the caller's, with what is needed to pay it.
     *
     * @param reference the message to give with the payment
     * @param amount    in Swedish kronor
     * @param paid      kronor recorded as paid so far
     * @param years     the years it pays for
     * @param swishLink opens Swish with the payment filled in, when FGV has a Swish number
     */
    public record Request(String reference, int amount, int paid, PaymentStatus status, String createdAt, @Nullable String reportedAt,
                          List<Integer> years, boolean lifetime, @Nullable String swishLink) {
    }

    /**
     * @param amount in Swedish kronor
     * @param year   null for a fee that is not tied to one year
     */
    public record Fee(String nameSv, String nameEn, int amount, @Nullable Integer year, boolean lifetime, FeeKind kind) {
    }

    public record MyApplication(Application.Status status, String text, String createdAt, @Nullable String decisionMessage) {
    }

    /**
     * @param count  applications waiting for the board's answer
     * @param oldest when the oldest of them came in, if any
     */
    public record WaitingApplications(int count, @Nullable String oldest) {
    }

    @McpTool(name = "get_my_membership",
            description = "Get the signed-in user's own memberships, newest year first, and their payment requests: reference, amount in kronor, status (OPEN; REPORTED when they said they paid; MATCHED when the payment arrived; CANCELLED), the years paid for and a Swish link. Pay an OPEN request with its reference as the message; get_payee says where.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public MyMembership getMyMembership() {
        return support.call(MembershipRole.USER, userId -> {
            final Holder holder = payments.holderOf(userId);
            final List<MembershipLine> lines = memberships.findByHolder(holder).stream()
                    .sorted(Comparator.comparingInt(Membership::getYear).reversed())
                    .map(m -> new MembershipLine(m.getYear(), m.isLifetime(), m.getType(), m.getStatus().name()))
                    .toList();
            final List<Request> requests = payments.requestsOf(userId).stream()
                    .sorted(Comparator.comparing(PaymentView::createdAt).reversed())
                    .map(MembershipMcpTools::request)
                    .toList();

            return new MyMembership(holder.isSpexare(), lines, requests);
        });
    }

    @McpTool(name = "get_payee",
            description = "Get where members pay FGV: the Swish number, the bankgiro and the bank account, each null when not used, and the payee's name.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public PaymentView.Payee getPayee() {
        return support.call(MembershipRole.USER, userId -> payments.payee());
    }

    @McpTool(name = "list_fee_levels",
            description = "List the fees a member can pick, highest first, in kronor: for a year, for life, family and support fees.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public McpToolSupport.ListResult<Fee> listFeeLevels(
            @McpToolParam(required = false, description = "Only the fees for this year (and for life), e.g. 2027; every year's when left out") final @Nullable Integer year) {
        return support.call(MembershipRole.USER, userId -> new McpToolSupport.ListResult<>(fees.available(year).stream()
                .map(MembershipMcpTools::fee)
                .toList()));
    }

    @McpTool(name = "get_my_application",
            description = "Get the signed-in user's latest application for membership, if any: its status (PENDING, ACCEPTED or REJECTED), what they wrote and the board's message. Null when they have never applied.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public @Nullable MyApplication getMyApplication() {
        return support.call(MembershipRole.USER, userId -> applications.mine(userId)
                .map(item -> new MyApplication(item.status(), item.text(), item.createdAt(), item.decisionMessage()))
                .orElse(null));
    }

    @McpTool(name = "get_member_trend",
            description = "Board: how many members FGV has had each year, how many of them for life, and how many joined (were not members the year before). Numbers only.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public McpToolSupport.ListResult<MemberService.Count> getMemberTrend() {
        return support.call(MembershipRole.BOARD, userId -> new McpToolSupport.ListResult<>(members.trend()));
    }

    @McpTool(name = "count_waiting_applications",
            description = "Board: how many applications for membership wait for an answer, and when the oldest came in. Answer them in the web.",
            annotations = @McpAnnotations(readOnlyHint = true, destructiveHint = false, openWorldHint = false))
    public WaitingApplications countWaitingApplications() {
        return support.call(MembershipRole.BOARD, userId -> {
            final List<ApplicationService.Item> waiting = applications.pending();

            return new WaitingApplications(waiting.size(), waiting.stream()
                    .map(ApplicationService.Item::createdAt)
                    .filter(Objects::nonNull)
                    .min(Comparator.naturalOrder())
                    .orElse(null));
        });
    }

    private static Request request(final PaymentView view) {
        return new Request(view.reference(), view.amount(), view.paid(), view.status(), view.createdAt().toString(),
                view.reportedAt() == null ? null : view.reportedAt().toString(),
                view.memberships().stream().map(PaymentView.Item::year).distinct().sorted().toList(),
                view.memberships().stream().anyMatch(PaymentView.Item::lifetime),
                view.swishLink());
    }

    private static Fee fee(final FeeLevel level) {
        return new Fee(level.getNameSv(), level.getNameEn(), level.getAmount(), level.getYear(), level.isLifetime(), level.getKind());
    }
}
