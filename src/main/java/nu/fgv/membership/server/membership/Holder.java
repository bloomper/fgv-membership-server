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

import org.jspecify.annotations.Nullable;

/**
 * Who holds a membership (spec 4.1): a spexare in Spexregister, or, for someone who is not a spexare, their account in
 * Keycloak. Exactly one of the two is set.
 *
 * @param spexareId Spexregister's id of the spexare
 * @param accountId the Keycloak user id
 * @author Anders Jacobsson
 * @since 1.0
 */
public record Holder(@Nullable String spexareId, @Nullable String accountId) {

    public Holder {
        if ((spexareId == null) == (accountId == null)) {
            throw new IllegalArgumentException("A holder is a spexare or an account");
        }
    }

    public static Holder spexare(final String spexareId) {
        return new Holder(spexareId, null);
    }

    public static Holder account(final String accountId) {
        return new Holder(null, accountId);
    }

    /**
     * @return the holder of a membership
     */
    public static Holder of(final Membership membership) {
        return new Holder(membership.getSpexareId(), membership.getAccountId());
    }

    public boolean isSpexare() {
        return spexareId != null;
    }

    /**
     * @return the id, whichever kind it is
     */
    public String id() {
        return spexareId != null ? spexareId : accountId;
    }
}
