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

import org.jspecify.annotations.Nullable;

/**
 * What Medlemskap reads about a spexare when it needs it, never stored here.
 *
 * @param language the language of their account, or null when it is not known: Spexregister does not keep one
 * @author Anders Jacobsson
 * @since 1.0
 */
public record Spexare(String id, String firstName, String lastName, String email, @Nullable String language) {

    public Spexare(final String id, final String firstName, final String lastName, final String email) {
        this(id, firstName, lastName, email, null);
    }

    public String name() {
        return (firstName + " " + lastName).strip();
    }

    /**
     * The same person, whose account says which language they want.
     */
    public Spexare withLanguage(final @Nullable String theirs) {
        return new Spexare(id, firstName, lastName, email, theirs);
    }
}
