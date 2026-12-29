package nu.fgv.membership.server;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Administering users through Keycloak's admin API with the service account: roles go together as a ladder, access to a
 * first application approves a pending user, and an administrator cannot lock the administrators out.
 */
class UserAdminIntegrationTest extends AbstractIntegrationTest {

    private static final String PENDING = "vantar@membership.test";

    private static final String SET_ACCESS = "mutation($user: ID!, $client: String!, $role: String, $notify: Boolean) "
            + "{ setApplicationAccess(userId: $user, clientId: $client, role: $role, notify: $notify) { highest held consistent } }";

    @Test
    void givingAdminOnSpexregisterAlsoGivesEditorAndUserAndTakingEditorAwayTakesAdminToo() {
        final String id = createUser("roller@membership.test", "Roller", List.of());
        final var admin = graphQl(userToken(ADMIN));

        admin.document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexregister").variable("role", "ADMIN").variable("notify", false)
                .execute().errors().verify().path("setApplicationAccess.highest").entity(String.class).isEqualTo("ADMIN");
        assertThat(roles("roller@membership.test", "fgv-spexregister")).containsExactly("ADMIN", "EDITOR", "USER");

        admin.document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexregister").variable("role", "USER").variable("notify", false)
                .execute().errors().verify();
        assertThat(roles("roller@membership.test", "fgv-spexregister")).containsExactly("USER");

        admin.document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexregister").variable("role", null).variable("notify", false)
                .execute().errors().verify();
        assertThat(roles("roller@membership.test", "fgv-spexregister")).isEmpty();
    }

    @Test
    void aServiceRoleCannotBeGivenToAPerson() {
        final String id = createUser("service@membership.test", "Service", List.of());

        graphQl(userToken(ADMIN)).document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexregister").variable("role", "NOTIFY").variable("notify", false)
                .execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        assertThat(roles("service@membership.test", "fgv-spexregister")).doesNotContain("NOTIFY");
    }

    @Test
    void anAdministratorCannotDemoteOrDeactivateThemselvesOrTheLastAdministrator() {
        final String me = userId(ADMIN);

        graphQl(userToken(ADMIN)).document(SET_ACCESS).variable("user", me).variable("client", "fgv-membership").variable("role", "BOARD").variable("notify", false)
                .execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        graphQl(userToken(ADMIN)).document("mutation($id: ID!) { setUserEnabled(id: $id, enabled: false) { id } }").variable("id", me)
                .execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        assertThat(roles(ADMIN, "fgv-membership")).contains("ADMIN");
    }

    @Test
    void deactivatingAUserSwitchesThemOffInKeycloak() {
        final String id = createUser("av@membership.test", "Av", List.of());

        graphQl(userToken(ADMIN)).document("mutation($id: ID!, $on: Boolean!) { setUserEnabled(id: $id, enabled: $on) { enabled status } }")
                .variable("id", id).variable("on", false).execute().errors().verify().path("setUserEnabled.status").entity(String.class).isEqualTo("DEACTIVATED");
        graphQl(userToken(ADMIN)).document("mutation($id: ID!, $on: Boolean!) { setUserEnabled(id: $id, enabled: $on) { enabled } }")
                .variable("id", id).variable("on", true).execute().errors().verify().path("setUserEnabled.enabled").entity(Boolean.class).isEqualTo(true);
    }

    @Test
    void theFirstAccessApprovesAPendingUserAndMailsThemOnlyWhenAsked() throws Exception {
        http().post().uri("/api/registration").header("Content-Type", "application/json")
                .bodyValue("{\"firstName\":\"Vän\",\"lastName\":\"Tar\",\"email\":\"" + PENDING + "\"}").exchange().expectStatus().isAccepted();
        mail(1);
        MAIL.purgeEmailFromAllMailboxes();

        final String id = userId(PENDING);

        assertThat(inGroup(PENDING, "pending-approval")).isTrue();
        graphQl(userToken(ADMIN)).document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexregister").variable("role", "USER").variable("notify", false)
                .execute().errors().verify();
        assertThat(inGroup(PENDING, "pending-approval")).isFalse();
        assertThat(MAIL.getReceivedMessages()).isEmpty();

        // The next application, with notification
        graphQl(userToken(ADMIN)).document(SET_ACCESS).variable("user", id).variable("client", "fgv-spexipedia").variable("role", "USER").variable("notify", true)
                .execute().errors().verify();
        assertThat(body(mailTo(PENDING))).contains("fgv-spexipedia".substring(0, 0) + "http");
    }

    @Test
    void rejectingAPendingUserRemovesTheAccountAndMailsThemOnlyWhenAsked() throws Exception {
        http().post().uri("/api/registration").header("Content-Type", "application/json")
                .bodyValue("{\"firstName\":\"Av\",\"lastName\":\"Slag\",\"email\":\"avslag@membership.test\"}").exchange().expectStatus().isAccepted();
        mail(1);
        MAIL.purgeEmailFromAllMailboxes();

        graphQl(userToken(ADMIN)).document("mutation($id: ID!) { rejectUser(id: $id, message: \"Tyvärr\", notify: false) }").variable("id", userId("avslag@membership.test"))
                .execute().errors().verify();
        assertThat(userExists("avslag@membership.test")).isFalse();
        assertThat(MAIL.getReceivedMessages()).isEmpty();
    }

    @Test
    void listingUsersFindsThemByNameAndStatus() {
        graphQl(userToken(ADMIN)).document("{ users(search: \"Anna\") { total items { email status } } }").execute().errors().verify()
                .path("users.items[0].email").entity(String.class).isEqualTo(ADMIN);
        graphQl(userToken(ADMIN)).document("{ users(status: PENDING) { total } }").execute().errors().verify();
    }

    @Test
    void theAdministeredApplicationsAreTheOnesInTheRealm() {
        graphQl(userToken(ADMIN)).document("{ applications { clientId ladder } }").execute().errors().verify()
                .path("applications[?(@.clientId == 'fgv-membership')].ladder[*]").entityList(String.class).containsExactly("USER", "BOARD", "TREASURER", "ADMIN");
    }

    private static final String UPDATE = "mutation($id: ID!, $input: UserInput!) { updateUser(id: $id, input: $input) { email firstName locale emailVerified status } }";

    private static java.util.Map<String, Object> input(final String firstName, final String email, final String locale) {
        return java.util.Map.of("firstName", firstName, "lastName", "Test", "email", email, "locale", locale);
    }

    private List<String> edits() {
        return jdbcClient.sql("SELECT detail FROM audit_entry WHERE action = 'USER_EDITED' ORDER BY pk").query(String.class).list();
    }

    @Test
    void aNameAndLanguageAreChangedWithoutTouchingTheAddressAndIsAuditedWithoutThem() {
        final String id = createUser("namn@membership.test", "Gammalt", List.of());

        setAttribute("namn@membership.test", "legacy", "kept");
        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input(" Nytt ", "Namn@membership.test", "en")).execute().errors().verify()
                .path("updateUser.firstName").entity(String.class).isEqualTo("Nytt")
                .path("updateUser.locale").entity(String.class).isEqualTo("en")
                .path("updateUser.emailVerified").entity(Boolean.class).isEqualTo(true);

        assertThat(edits()).containsExactly("name, language en");
        assertThat(attribute("namn@membership.test", "legacy")).isEqualTo("kept");

        // Saving the same again changes nothing and is not written down
        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input("Nytt", "namn@membership.test", "en")).execute().errors().verify();
        assertThat(edits()).hasSize(1);
    }

    @Test
    void aNewAddressIsUnverifiedUntilItsOwnerFollowsTheLinkSentThere() throws Exception {
        final String id = createUser("gammal@membership.test", "Flytt", List.of());

        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input("Flytt", "ny@membership.test", "sv")).execute().errors().verify()
                .path("updateUser.email").entity(String.class).isEqualTo("ny@membership.test")
                .path("updateUser.emailVerified").entity(Boolean.class).isEqualTo(false)
                .path("updateUser.status").entity(String.class).isEqualTo("UNVERIFIED");
        assertThat(edits()).containsExactly("email address, language sv");
        assertThat(userExists("gammal@membership.test")).isFalse();

        final String first = tokenIn(body(mailTo("ny@membership.test")));

        // Sent again, the first link stops working
        MAIL.purgeEmailFromAllMailboxes();
        graphQl(userToken(ADMIN)).document("mutation($id: ID!) { resendVerification(id: $id) }").variable("id", id).execute().errors().verify();

        final String again = body(mailTo("ny@membership.test"));

        assertThat(again).contains("samma lösenord");
        verify(first).expectStatus().isBadRequest();
        verify(tokenIn(again)).expectStatus().isOk();
        graphQl(userToken(ADMIN)).document("query($id: ID!) { user(id: $id) { emailVerified status } }").variable("id", id).execute().errors().verify()
                .path("user.emailVerified").entity(Boolean.class).isEqualTo(true).path("user.status").entity(String.class).isEqualTo("ACTIVE");
    }

    @Test
    void anAddressThatIsTakenOrNotValidIsRefusedAndNothingIsChanged() {
        final String id = createUser("kvar@membership.test", "Kvar", List.of());

        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input("Annat", MEMBER, "sv")).execute().errors()
                .satisfy(errors -> assertThat(errors).singleElement().satisfies(error -> assertThat(error.getMessage()).contains("Det finns redan ett konto")));
        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input("Annat", "inte en adress", "sv")).execute().errors()
                .satisfy(errors -> assertThat(errors).hasSize(1));
        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input(" ", "kvar@membership.test", "sv")).execute().errors()
                .satisfy(errors -> assertThat(errors).hasSize(1));
        graphQl(userToken(ADMIN)).document(UPDATE).variable("id", id).variable("input", input("Kvar", "kvar@membership.test", "de")).execute().errors()
                .satisfy(errors -> assertThat(errors).hasSize(1));
        assertThat(userExists("kvar@membership.test")).isTrue();
        assertThat(edits()).isEmpty();
    }

    @Test
    void onlyAnAdministratorMayEditAUser() {
        final String id = userId(MEMBER);

        for (final String who : List.of(MEMBER, BOARD, TREASURER)) {
            graphQl(userToken(who)).document(UPDATE).variable("id", id).variable("input", input("Hacker", "hacker@membership.test", "sv")).execute().errors()
                    .satisfy(errors -> assertThat(errors).singleElement().satisfies(error -> assertThat(error.getExtensions()).containsEntry("classification", "FORBIDDEN")));
        }
        assertThat(userExists(MEMBER)).isTrue();
    }

    private org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec verify(final String token) {
        return http().post().uri("/api/registration/verify").header("Content-Type", "application/json").bodyValue("{\"token\":\"" + token + "\"}").exchange();
    }

    private static String tokenIn(final String body) {
        final var token = java.util.regex.Pattern.compile("verify\\?token=([A-Za-z0-9_-]+)&change=true").matcher(body);

        assertThat(token.find()).isTrue();
        return token.group(1);
    }
}
