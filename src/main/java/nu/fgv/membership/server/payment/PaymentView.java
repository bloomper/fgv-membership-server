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

import java.time.Instant;
import java.util.List;

/**
 * A payment request as the pages show it.
 *
 * @param spexareName who it is for; only filled in for the treasurer's lists
 * @param refunded    what has been paid back of {@code paid}
 * @param swishLink   opens Swish with everything filled in, on a phone
 * @author Anders Jacobsson
 * @since 1.0
 */
public record PaymentView(String id, String reference, int amount, PaymentStatus status, Instant createdAt,
                          Instant reportedAt,
                          String paidBy, String spexareId, String spexareName, List<Item> memberships, Payee payee,
                          String swishLink, int paid, String familyNote, boolean family, boolean familyIncomplete,
                          String externalSource,
                          String externalReference, int refunded) {

    public record Item(String id, int year, boolean lifetime, String status, String spexareId, boolean family) {
    }

    public record Payee(String swishNumber, String bankgiro, String bankAccount, String name) {
    }
}
