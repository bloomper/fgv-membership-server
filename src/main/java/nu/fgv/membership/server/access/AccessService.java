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

package nu.fgv.membership.server.access;

import nu.fgv.membership.server.config.MembershipProperties;
import nu.fgv.membership.server.keycloak.KeycloakAdmin;
import nu.fgv.membership.server.keycloak.KeycloakUser;
import nu.fgv.membership.server.mail.AccessMails;
import nu.fgv.membership.server.util.security.MembershipRole;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Gives and takes away access to FGV's applications. Keycloak holds the roles; this decides which roles go together,
 * moves a user out of the pending group when they are given their first access, and sends the emails that Keycloak's
 * listener used to send.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class AccessService {

    private static final Logger log = LoggerFactory.getLogger(AccessService.class);

    private final KeycloakAdmin keycloak;
    private final ApplicationCatalog catalog;
    private final AccessChangeRepository changes;
    private final AccessMails mails;
    private final MembershipProperties properties;

    public AccessService(final KeycloakAdmin keycloak, final ApplicationCatalog catalog, final AccessChangeRepository changes,
                         final AccessMails mails, final MembershipProperties properties) {
        this.keycloak = keycloak;
        this.catalog = catalog;
        this.changes = changes;
        this.mails = mails;
        this.properties = properties;
    }

    public List<ApplicationAccess> accessOf(final String userId) {
        return catalog.all().stream().map(entry -> {
            final List<String> held = keycloak.clientRoles(userId, entry.client());
            final List<String> onLadder = entry.ladder().roles().stream().filter(held::contains).toList();
            final String highest = entry.ladder().highest(held).orElse(null);

            return new ApplicationAccess(entry.client().clientId(), entry.client().displayName(), entry.client().baseUrl(),
                    entry.ladder().roles(), onLadder, highest, highest != null, entry.ladder().isConsistent(held),
                    entry.application().defaultAccess());
        }).toList();
    }

    /**
     * Sets the highest role a user holds on an application, giving the roles below it and taking away the ones above;
     * {@code null} takes away all access to the application.
     *
     * @param actor  the administrator, by Keycloak subject
     * @param notify whether to email the user about this update; chosen by the administrator for each update. A user
     *               who is given their first access is moved out of the pending group either way.
     */
    public ApplicationAccess setAccess(final String actor, final String userId, final String clientId, final @Nullable String role,
                                       final boolean notify) {
        final ApplicationCatalog.Entry entry = catalog.find(clientId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown application " + clientId));
        final KeycloakUser user = keycloak.findUser(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user " + userId));

        if (role != null && !entry.ladder().contains(role)) {
            throw new IllegalArgumentException(role + " is not a role of " + clientId);
        }
        guardAdministrators(actor, user, entry, role);

        final boolean wasApproved = isApproved(user);
        final Set<String> applicationsBefore = new LinkedHashSet<>(applicationsOf(userId));
        final List<String> held = keycloak.clientRoles(userId, entry.client());
        final RoleLadder.Change change = entry.ladder().change(held, role);

        if (!change.isEmpty()) {
            keycloak.addClientRoles(userId, entry.client(), change.add());
            keycloak.removeClientRoles(userId, entry.client(), change.remove());
            changes.save(new AccessChange(userId, actor, "ACCESS", clientId, String.join(",", held),
                    String.join(",", entry.ladder().roles().stream().filter(r -> role != null && entry.ladder().grantedBy(role).contains(r)).toList())));
        }

        if (role != null && !applicationsBefore.contains(clientId)) {
            afterGrant(user, wasApproved, entry, notify);
        }
        return accessOf(userId).stream().filter(a -> a.clientId().equals(clientId)).findFirst().orElseThrow();
    }

    public KeycloakUser setEnabled(final String actor, final String userId, final boolean enabled) {
        final KeycloakUser user = keycloak.findUser(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user " + userId));

        if (!enabled && actor.equals(userId)) {
            throw new IllegalStateException("You cannot deactivate yourself");
        }
        if (!enabled && isLastAdministrator(user)) {
            throw new IllegalStateException("The last administrator cannot be deactivated");
        }
        keycloak.setEnabled(userId, enabled);
        if (!enabled) {
            try {
                keycloak.logout(userId);
            } catch (final RuntimeException e) {
                // Disabled already: Keycloak refuses the next refresh, so the sessions end within minutes anyway
                log.warn("User {} was disabled but their sessions could not be ended", userId, e);
            }
        }
        changes.save(new AccessChange(userId, actor, enabled ? "ACTIVATE" : "DEACTIVATE", null, null, null));
        return keycloak.findUser(userId).orElse(user);
    }

    /**
     * Removes a pending user's account. With {@code notify} the user is told by email, with the optional message.
     */
    public void reject(final String actor, final String userId, final @Nullable String message, final boolean notify) {
        final KeycloakUser user = keycloak.findUser(userId).orElseThrow(() -> new IllegalArgumentException("Unknown user " + userId));

        if (isApproved(user)) {
            throw new IllegalStateException("Only users who wait for approval can be rejected");
        }
        keycloak.deleteUser(userId);
        changes.save(new AccessChange(userId, actor, "REJECT", null, null, null));
        if (notify) {
            mails.rejected(user, message);
        }
    }

    /**
     * @return whether the user holds any role beyond the realm's default role, which is what Keycloak's
     * {@code fgv-approval} checks at login. Pending users are in the group.
     */
    public boolean isApproved(final KeycloakUser user) {
        return !keycloak.isMemberOfGroup(user.id(), properties.keycloak().pendingGroup());
    }

    /**
     * Emails the user the approval message naming the applications they can now use, after their access was given with
     * no email per application (the default access of a membership, spec 5.12).
     */
    public void notifyApproved(final String userId) {
        keycloak.findUser(userId).ifPresent(user -> mails.approved(user, applicationsWithAccess(userId)));
    }

    private void afterGrant(final KeycloakUser user, final boolean wasApproved, final ApplicationCatalog.Entry entry, final boolean notify) {
        if (!wasApproved) {
            keycloak.leaveGroup(user.id(), properties.keycloak().pendingGroup());
            if (notify) {
                mails.approved(user, applicationsWithAccess(user.id()));
            }
        } else if (notify) {
            mails.firstAccess(user, entry.client());
        }
    }

    private List<String> applicationsOf(final String userId) {
        return accessOf(userId).stream().filter(ApplicationAccess::enabled).map(ApplicationAccess::clientId).toList();
    }

    private List<ApplicationAccess> applicationsWithAccess(final String userId) {
        final List<ApplicationAccess> result = new ArrayList<>();

        accessOf(userId).forEach(access -> {
            if (access.enabled() || access.defaultAccess()) {
                result.add(access);
            }
        });
        return result;
    }

    private void guardAdministrators(final String actor, final KeycloakUser user, final ApplicationCatalog.Entry entry, final String role) {
        if (!entry.client().clientId().equals(MembershipRole.CLIENT_ID)) {
            return;
        }

        final boolean losesAdmin = !MembershipRole.ADMIN.name().equals(role)
                && keycloak.clientRoles(user.id(), entry.client()).contains(MembershipRole.ADMIN.name());

        if (losesAdmin && actor.equals(user.id())) {
            throw new IllegalStateException("You cannot demote yourself");
        }
        if (losesAdmin && isLastAdministrator(user)) {
            throw new IllegalStateException("The last administrator cannot be demoted");
        }
    }

    private boolean isLastAdministrator(final KeycloakUser user) {
        final Optional<ApplicationCatalog.Entry> membership = catalog.find(MembershipRole.CLIENT_ID);

        if (membership.isEmpty() || !keycloak.clientRoles(user.id(), membership.get().client()).contains(MembershipRole.ADMIN.name())) {
            return false;
        }
        return keycloak.usersWithClientRole(membership.get().client(), MembershipRole.ADMIN.name()).stream()
                .filter(KeycloakUser::enabled).allMatch(admin -> admin.id().equals(user.id()));
    }
}
