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

import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.membership.Holder;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Names and email addresses of holders, read when needed and never stored (spec 7): a spexare's from Spexregister, an
 * account's from Keycloak. Both come back as a {@link Spexare}, the contact the mails and lists take; for an account its
 * id is the account's.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class HolderContacts {

    private final SpexregisterClient spexregister;
    private final KeycloakAdmin keycloak;

    public HolderContacts(final SpexregisterClient spexregister, final KeycloakAdmin keycloak) {
        this.spexregister = spexregister;
        this.keycloak = keycloak;
    }

    /**
     * @return the holder's contact, or empty when it cannot be found
     */
    public Optional<Spexare> of(final Holder holder) {
        return Optional.ofNullable(of(List.of(holder)).get(holder));
    }

    /**
     * @return the contacts that were found, by holder; spexare are read from Spexregister in one call
     */
    public Map<Holder, Spexare> of(final Collection<Holder> holders) {
        final Map<Holder, Spexare> found = new HashMap<>();
        final List<String> spexareIds = holders.stream().filter(Objects::nonNull).filter(Holder::isSpexare).map(Holder::spexareId)
                .distinct().toList();

        if (!spexareIds.isEmpty()) {
            spexregister.byIds(spexareIds).forEach(spexare -> found.put(Holder.spexare(spexare.id()), spexare));
        }
        holders.stream().filter(Objects::nonNull).filter(holder -> !holder.isSpexare()).distinct()
                .forEach(holder -> keycloak.findUser(holder.accountId()).map(HolderContacts::contact)
                        .ifPresent(contact -> found.put(holder, contact)));
        return found;
    }

    private static Spexare contact(final KeycloakUser user) {
        return new Spexare(user.id(), user.firstName() == null ? "" : user.firstName(), user.lastName() == null ? "" : user.lastName(),
                user.email(), user.locale());
    }
}
