package nu.fgv.membership.server;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Approving a new account with a spexare and a membership, and the access that comes when the membership counts (spec
 * 5.12).
 */
class ApprovalIntegrationTest extends AbstractPaymentIntegrationTest {

    private static final String NEW_SPEXARE = "0197d6a0-0000-7000-8000-0000000000a1";
    private static final String APPROVE = "mutation($u: ID!, $i: ApproveAccountInput!) { approveAccount(userId: $u, input: $i) { waiting spexareId user { id } } }";

    private String newAccount(final String email, final String firstName) {
        final String id = createUser(email, firstName, List.of());

        joinGroup(email, "pending-approval");
        return id;
    }

    @Test
    void askedToPayTheAccountWaitsAndGetsTheFullAccessWhenThePaymentIsRecorded() {
        final String email = "ny.medlem" + DOMAIN;
        final String id = newAccount(email, "Nils");
        final String fee = createFee("STANDARD", YEAR, 200);

        spexregister("medlemskapSpexareCreate", "{\"medlemskapSpexareCreate\":" + person(NEW_SPEXARE, "Nils", "Test", email) + "}");
        spexregister("medlemskapLinkUser", "{\"medlemskapLinkUser\":{\"id\":\"" + NEW_SPEXARE + "\"}}");
        spexregister("medlemskapSpexareByIds", "{\"medlemskapSpexareByIds\":[" + person(NEW_SPEXARE, "Nils", "Test", email) + "]}");

        graphQl(userToken(ADMIN)).document("{ newAccounts { user { id } waiting } }").execute().errors().verify()
                .path("newAccounts[?(@.user.id == '" + id + "')].waiting").entityList(Boolean.class).containsExactly(false);
        graphQl(userToken(ADMIN)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "NEW", "membership", "REQUEST", "feeLevelId", fee)).execute().errors().verify()
                .path("approveAccount.waiting").entity(Boolean.class).isEqualTo(true)
                .path("approveAccount.spexareId").entity(String.class).isEqualTo(NEW_SPEXARE);

        // Asked to pay with a personal link, since the account cannot log in yet
        assertThat(body(mailWhere(m -> recipients(m).contains(email) && body(m).contains("/pay/")))).contains("200");
        assertThat(inGroup(email, "pending-approval")).isTrue();

        final String request = jdbcClient.sql("SELECT id FROM payment_request WHERE spexare_id = ?").param(NEW_SPEXARE).query(String.class).single();

        record(request, 200);

        assertThat(mailWhere(m -> recipients(m).contains(email) && subject(m).contains("godkänt"))).isNotNull();
        assertThat(inGroup(email, "pending-approval")).isFalse();
        assertThat(roles(email, "fgv-spexregister")).contains("USER");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pending_approval").query(Long.class).single()).isZero();
    }

    @Test
    void withoutAMembershipTheAccountIsExemptAndWaitsForAccessByHand() {
        final String email = "medarbetare" + DOMAIN;
        final String id = newAccount(email, "Mia");

        graphQl(userToken(ADMIN)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "NONE", "membership", "NONE")).execute()
                .errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        graphQl(userToken(ADMIN)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "NONE", "membership", "NONE", "note", "Skriver i Spexipedia")).execute().errors().verify();

        graphQl(userToken(ADMIN)).document("query($u: ID!) { user(id: $u) { exempt exemptNote } }").variable("u", id).execute().errors().verify()
                .path("user.exempt").entity(Boolean.class).isEqualTo(true)
                .path("user.exemptNote").entity(String.class).satisfies(note -> assertThat(note).contains("Spexipedia"));
        assertThat(inGroup(email, "pending-approval")).isTrue();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM membership").query(Long.class).single()).isZero();
    }

    @Test
    void aSupportMemberWithoutASpexareGetsTheSupportAccessAtOnceWhenTheMembershipIsWaived() {
        final String email = "stodjare" + DOMAIN;
        final String id = newAccount(email, "Stina");
        final String support = createFee("SUPPORT", YEAR, 100);

        graphQl(userToken(ADMIN)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "NONE", "membership", "WAIVE", "feeLevelId", support, "note", "Hedersstöd")).execute().errors().verify();

        assertThat(jdbcClient.sql("SELECT account_id FROM membership").query(String.class).single()).isEqualTo(id);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM membership_change").query(Long.class).single()).isZero();
        assertThat(mailWhere(m -> recipients(m).contains(email) && subject(m).contains("godkänt"))).isNotNull();
        assertThat(inGroup(email, "pending-approval")).isFalse();
        assertThat(roles(email, "fgv-spexify")).contains("USER");
        // The support set does not include Spexregister
        assertThat(roles(email, "fgv-spexregister")).isEmpty();
    }

    @Test
    void theKindFollowsTheSpexareSoASpexareCannotBeASupportMember() {
        final String email = "fel.sort" + DOMAIN;
        final String id = newAccount(email, "Fredrik");
        final String support = createFee("SUPPORT", YEAR, 100);

        spexregister("medlemskapLinkUser", "{\"medlemskapLinkUser\":{\"id\":\"" + SPEXARE_ID + "\"}}");

        graphQl(userToken(ADMIN)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "EXISTING", "spexareId", SPEXARE_ID, "membership", "WAIVE", "feeLevelId", support, "note", "x")).execute()
                .errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM pending_approval").query(Long.class).single()).isZero();
        assertThat(inGroup(email, "pending-approval")).isTrue();
    }

    @Test
    void onlyAdministratorsApprove() {
        final String id = newAccount("obehorig" + DOMAIN, "Olle");

        graphQl(userToken(BOARD)).document(APPROVE).variable("u", id)
                .variable("i", Map.of("spexare", "NONE", "membership", "NONE", "note", "x")).execute()
                .errors().satisfy(errors -> assertThat(errors).isNotEmpty());
    }
}
