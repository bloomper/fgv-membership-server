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

import nu.fgv.membership.server.board.AuditService;
import org.jspecify.annotations.Nullable;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Controller;

import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Refunds, for the treasurer.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Controller
@PreAuthorize("hasRole('fgv-membership_TREASURER')")
public class RefundGraphqlApi {

    private final RefundService refunds;
    private final AuditService audit;
    private final Clock clock;

    public RefundGraphqlApi(final RefundService refunds, final AuditService audit, final Clock clock) {
        this.refunds = refunds;
        this.audit = audit;
        this.clock = clock;
    }

    public record RefundInput(String requestId, String refundedOn, int amount, List<String> membershipIds, String note) {
    }

    @QueryMapping
    public List<RefundService.RefundLine> refunds(@Argument final @Nullable Integer year) {
        return refunds.of(year == null ? Year.now(clock.withZone(ZoneId.of("Europe/Stockholm"))).getValue() : year);
    }

    @MutationMapping
    public RefundService.RefundLine recordRefund(@AuthenticationPrincipal final Jwt caller, @Argument final RefundInput input) {
        final RefundService.RefundLine line = refunds.record(caller.getSubject(), input.requestId(), LocalDate.parse(input.refundedOn()), input.amount(),
                input.membershipIds(), input.note());

        audit.log(caller.getSubject(), "REFUND_RECORDED", line.reference(), "%d kr, %s: %s".formatted(line.amount(), ended(line), line.note()));
        return line;
    }

    @MutationMapping
    public boolean undoRefund(@AuthenticationPrincipal final Jwt caller, @Argument final String id) {
        final RefundService.RefundLine line = refunds.undo(id);

        audit.log(caller.getSubject(), "REFUND_UNDONE", line.reference(), "%d kr, %s".formatted(line.amount(), ended(line)));
        return true;
    }

    private static String ended(final RefundService.RefundLine line) {
        return line.ended().isEmpty() ? "no membership ended" : "ended " + line.ended().stream()
                .map(item -> item.lifetime() ? "life from " + item.year() : String.valueOf(item.year())).distinct().collect(Collectors.joining(", "));
    }
}
