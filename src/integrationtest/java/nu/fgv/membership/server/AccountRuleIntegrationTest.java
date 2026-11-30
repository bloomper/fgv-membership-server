package nu.fgv.membership.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.MonthDay;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Accounts that follow payment (spec 5.14). The clock is real, so the tests move the payment deadline instead, and every
 * other account in the shared realm is made exempt so that only the test's own account is touched.
 */
class AccountRuleIntegrationTest extends AbstractPaymentIntegrationTest {

    private static final String RUN = "mutation { runMaintenanceJob(name: \"ACCOUNTS_FOLLOW_PAYMENT\") { lastResult lastSucceeded } }";

    private final LocalDate today = LocalDate.now(ZoneId.of("Europe/Stockholm"));

    @AfterEach
    void switchEveryoneOnAgain() {
        enableEveryone();
    }

    private String unpaidAccount(final String email) {
        final String id = createUser(email, "Obetald", List.of());

        allUserIds().stream().filter(other -> !other.equals(id)).forEach(other -> jdbcClient.sql(
                        "INSERT INTO account_status (account_id, exempt, exempt_note, updated_at) VALUES (?, TRUE, 'test', NOW(6))")
                .param(other).update());
        // Nobody is linked to a spexare, so each account is its own holder and is asked for a support fee
        spexregister("medlemskapUserLinks", "{\"medlemskapUserLinks\":[]}");
        createFee("SUPPORT", YEAR, 100);
        return id;
    }

    private void ruleApplies(final LocalDate deadline) {
        jdbcClient.sql("INSERT INTO app_setting (name, value) VALUES ('accounts.first-year', ?)").param(String.valueOf(YEAR)).update();
        jdbcClient.sql("INSERT INTO app_setting (name, value) VALUES ('accounts.payment-deadline', ?)").param(MonthDay.from(deadline).toString()).update();
    }

    private void run() {
        graphQl(userToken(ADMIN)).document(RUN).execute().errors().verify().path("runMaintenanceJob.lastSucceeded").entity(Boolean.class).isEqualTo(true);
    }

    @Test
    void fromTheDeadlineAnUnpaidAccountIsDisabledAndPayingEnablesItAgainWithItsRoles() {
        final String email = "obetald" + DOMAIN;
        final String id = unpaidAccount(email);

        ruleApplies(today);
        run();

        assertThat(enabled(email)).isFalse();
        assertThat(mailWhere(m -> recipients(m).contains(email) && body(m).contains("/pay/"))).isNotNull();
        graphQl(userToken(ADMIN)).document("query($u: ID!) { user(id: $u) { status } }").variable("u", id).execute().errors().verify()
                .path("user.status").entity(String.class).isEqualTo("UNPAID");

        final String request = jdbcClient.sql("SELECT id FROM payment_request WHERE account_id = ?").param(id).query(String.class).single();

        record(request, 100);

        assertThat(enabled(email)).isTrue();
        assertThat(jdbcClient.sql("SELECT disabled_reason FROM account_status WHERE account_id = ?").param(id).query(String.class).optional()).isEmpty();
    }

    @Test
    void beforeTheDeadlineTheAccountIsWarnedOnceAndStaysOpen() {
        final LocalDate deadline = today.plusDays(3);

        Assumptions.assumeTrue(deadline.getYear() == today.getYear(), "the deadline must be in this year");

        final String email = "varnad" + DOMAIN;
        final String id = unpaidAccount(email);

        ruleApplies(deadline);
        run();
        run();

        assertThat(enabled(email)).isTrue();
        assertThat(mailWhere(m -> recipients(m).contains(email) && subject(m).contains(String.valueOf(YEAR)))).isNotNull();
        assertThat(jdbcClient.sql("SELECT warned_year FROM account_status WHERE account_id = ?").param(id).query(Integer.class).single()).isEqualTo(YEAR);
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM payment_request WHERE account_id = ?").param(id).query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void nothingIsDisabledInTheYearTheRuleIsFirstRun() {
        final String email = "forsta.aret" + DOMAIN;

        unpaidAccount(email);
        jdbcClient.sql("INSERT INTO app_setting (name, value) VALUES ('accounts.payment-deadline', ?)").param(MonthDay.from(today).toString()).update();
        run();

        assertThat(enabled(email)).isTrue();
        assertThat(jdbcClient.sql("SELECT value FROM app_setting WHERE name = 'accounts.first-year'").query(String.class).single())
                .isEqualTo(String.valueOf(YEAR + 1));
    }

    @Test
    void anAccountActivatedByHandIsExemptForTheRestOfTheYear() {
        final String email = "handpalagd" + DOMAIN;
        final String id = unpaidAccount(email);

        ruleApplies(today);
        run();
        assertThat(enabled(email)).isFalse();

        graphQl(userToken(ADMIN)).document("mutation($u: ID!) { setUserEnabled(id: $u, enabled: true) { status exempt exemptUntil } }").variable("u", id)
                .execute().errors().verify()
                .path("setUserEnabled.status").entity(String.class).isEqualTo("ACTIVE")
                .path("setUserEnabled.exempt").entity(Boolean.class).isEqualTo(true)
                .path("setUserEnabled.exemptUntil").entity(String.class).isEqualTo(YEAR + "-12-31");
        run();

        assertThat(enabled(email)).isTrue();
    }

    @Test
    void theAdministratorSeesWhoTheRuleWouldDisable() {
        final String id = unpaidAccount("forhandsvisad" + DOMAIN);

        graphQl(userToken(ADMIN)).document("{ unpaidAccounts { user { id } spexareId } }").execute().errors().verify()
                .path("unpaidAccounts[*].user.id").entityList(String.class).containsExactly(id);
    }
}
