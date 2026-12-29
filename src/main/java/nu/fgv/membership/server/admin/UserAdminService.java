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

import nu.fgv.membership.server.account.AccountStatusRepository;
import nu.fgv.membership.server.account.DisabledReason;
import nu.fgv.membership.server.access.AccessService;
import nu.fgv.membership.server.admin.AccountUser.UserStatus;
import nu.fgv.membership.server.board.AuditService;
import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.mail.Mailer;
import nu.fgv.membership.server.registration.RegistrationRepository;
import nu.fgv.membership.server.registration.RegistrationService;
import nu.fgv.membership.server.util.graphql.RefusedException;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Listing, finding and editing users for the administrator.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class UserAdminService {

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    private static final Set<String> LANGUAGES = Set.of("sv", "en");
    /** What Keycloak's user profile allows. */
    private static final int MAX_LENGTH = 255;

    private final KeycloakAdmin keycloak;
    private final AccessService access;
    private final RegistrationRepository registrations;
    private final MembershipProperties properties;
    private final AccountStatusRepository statuses;
    private final RegistrationService registration;
    private final AuditService audit;

    public UserAdminService(final KeycloakAdmin keycloak, final AccessService access, final RegistrationRepository registrations,
                            final MembershipProperties properties, final AccountStatusRepository statuses,
                            final RegistrationService registration, final AuditService audit) {
        this.keycloak = keycloak;
        this.access = access;
        this.registrations = registrations;
        this.properties = properties;
        this.statuses = statuses;
        this.registration = registration;
        this.audit = audit;
    }

    /**
     * @param search matched against name and email
     * @param status only users with this status; the filter is applied to the page found, except {@code PENDING}, which lists the group
     */
    public Page list(final @Nullable String search, final @Nullable UserStatus status, final int first, final int max) {
        if (status == UserStatus.PENDING) {
            final List<AccountUser> pending = keycloak.groupMembers(properties.keycloak().pendingGroup(), first, max).stream()
                    .map(user -> summarize(user, UserStatus.PENDING)).toList();

            return new Page(pending, pending.size() < max ? first + pending.size() : first + max + 1);
        }

        final List<KeycloakUser> found = keycloak.findUsers(search == null ? "" : search, first, max);
        final List<AccountUser> users = found.stream().map(user -> summarize(user, statusOf(user)))
                .filter(user -> status == null || user.status() == status).toList();

        return new Page(users, keycloak.countUsers(search == null ? "" : search));
    }

    public AccountUser get(final String id) {
        final KeycloakUser user = keycloak.findUser(id).orElseThrow(() -> new IllegalArgumentException("Unknown user " + id));

        return AccountUser.of(user, statusOf(user),
                registrations.findFirstByKeycloakUserIdOrderByCreatedAtDesc(id).map(r -> r.getMessage()).orElse(null),
                access.accessOf(id));
    }

    /**
     * @return what the user wrote when registering, or null
     */
    public @Nullable String registrationMessage(final String userId) {
        return registrations.findFirstByKeycloakUserIdOrderByCreatedAtDesc(userId).map(r -> r.getMessage()).orElse(null);
    }

    /**
     * Changes a user's name, email address (which is also the username) and language. A new address counts as unverified
     * until its owner follows the link that is sent there, whatever the old one did.
     *
     * @param actor  the administrator, by Keycloak subject
     * @param locale {@code sv} or {@code en}, or null to leave it as it is
     */
    @Transactional
    public void update(final String actor, final String id, final String firstName, final String lastName, final String email, final @Nullable String locale) {
        final KeycloakUser user = keycloak.findUser(id).orElseThrow(() -> new IllegalArgumentException("Unknown user " + id));
        final String newFirstName = required(firstName);
        final String newLastName = required(lastName);
        final String newEmail = required(email).toLowerCase(Locale.ROOT);
        final String language = locale == null ? Mailer.localeOf(user.locale()).getLanguage() : locale;
        final boolean addressChanged = !newEmail.equalsIgnoreCase(user.email());
        final List<String> changed = new ArrayList<>();

        if (!EMAIL.matcher(newEmail).matches()) {
            throw new IllegalArgumentException("A valid email address is needed");
        }
        if (!LANGUAGES.contains(language)) {
            throw new IllegalArgumentException("The language is sv or en");
        }
        if (addressChanged && keycloak.findUserByEmail(newEmail).filter(other -> !other.id().equals(id)).isPresent()) {
            throw new RefusedException("error.user.address-taken");
        }
        if (!newFirstName.equals(user.firstName()) || !newLastName.equals(user.lastName())) {
            changed.add("name");
        }
        if (addressChanged) {
            changed.add("email address");
        }
        if (!language.equals(user.locale())) {
            changed.add("language " + language);
        }
        if (changed.isEmpty()) {
            return;
        }

        final RegistrationService.@Nullable Link link = addressChanged ? registration.newAddressLink(id, user.emailVerified()) : null;

        keycloak.updateUser(id, newFirstName, newLastName, addressChanged ? newEmail : user.email(), language, user.emailVerified() && !addressChanged);
        // What was changed, not from what to what: names and addresses are not stored here (spec 7)
        audit.log(actor, "USER_EDITED", id, String.join(", ", changed));
        if (link != null) {
            registration.sendNewAddressLink(newEmail, language, link);
        }
    }

    private static String required(final @Nullable String value) {
        if (value == null || value.isBlank() || value.strip().length() > MAX_LENGTH) {
            throw new IllegalArgumentException("A first name, a last name and an email address of at most %d characters are needed".formatted(MAX_LENGTH));
        }
        return value.strip();
    }

    public UserStatus statusOf(final KeycloakUser user) {
        if (!user.enabled()) {
            return statuses.findById(user.id()).filter(status -> status.getDisabledReason() == DisabledReason.UNPAID).isPresent()
                    ? UserStatus.UNPAID : UserStatus.DEACTIVATED;
        }
        if (!user.emailVerified()) {
            return UserStatus.UNVERIFIED;
        }
        return keycloak.isMemberOfGroup(user.id(), properties.keycloak().pendingGroup()) ? UserStatus.PENDING : UserStatus.ACTIVE;
    }

    private AccountUser summarize(final KeycloakUser user, final UserStatus status) {
        return AccountUser.of(user, status, null, List.of());
    }

    /**
     * @param items the users found
     * @param total how many users match
     */
    public record Page(List<AccountUser> items, int total) {
    }
}
