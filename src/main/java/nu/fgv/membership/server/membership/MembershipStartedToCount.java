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

/**
 * A membership has started to count ({@code PAID} or {@code WAIVED}), whoever holds it. Published inside the writing
 * transaction; listeners that change accounts act once it has committed (spec 5.12, 5.14).
 *
 * @param membershipId the membership's id
 * @author Anders Jacobsson
 * @since 1.0
 */
public record MembershipStartedToCount(String membershipId) {
}
