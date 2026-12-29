package nu.fgv.membership.server;

import nu.fgv.membership.server.maintenance.RetentionService;
import org.junit.jupiter.api.Test;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retention (spec 7): payment requests with everything behind them, and access changes, go seven years after the end of
 * the year they belong to, and nothing else does.
 */
class RetentionIntegrationTest extends AbstractIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    /** The last moment of the last year that is old enough on 2034-01-01, and the first moment that is not. */
    private static final Instant LAST_OLD = at("2027-01-01T00:00:00").minusMillis(1);
    private static final Instant FIRST_KEPT = at("2027-01-01T00:00:00");

    private static Instant at(final String local) {
        return java.time.LocalDateTime.parse(local).atZone(ZONE).toInstant();
    }

    private int runAt(final String local) {
        return new RetentionService(jdbcClient, Clock.fixed(at(local), ZONE)).removeOld();
    }

    private long count(final String table) {
        return jdbcClient.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
    }

    private Long pk(final String table, final String id) {
        return jdbcClient.sql("SELECT pk FROM " + table + " WHERE id = :id").param("id", id).query(Long.class).single();
    }

    private void membership(final String id, final int year) {
        jdbcClient.sql("""
                        INSERT INTO membership (id, spexare_id, type, membership_year, status, created_at, updated_at) VALUES (:id, :id, 'FGV', :y, 'PAID', :at, :at)""")
                .param("id", id).param("y", year).param("at", Timestamp.from(LAST_OLD)).update();
    }

    private Long request(final String id, final Instant created, final Instant reported, final int year) {
        membership("m-" + id, year);
        jdbcClient.sql("""
                        INSERT INTO payment_request (id, reference, spexare_id, amount, status, created_by, created_at, reported_at)
                        VALUES (:id, :ref, 'sp', 200, 'MATCHED', 'x', :c, :r)""")
                .param("id", id).param("ref", "FGV" + count("payment_request")).param("c", Timestamp.from(created)).param("r", reported == null ? null : Timestamp.from(reported)).update();
        jdbcClient.sql("INSERT INTO payment_request_membership (request_pk, membership_id) VALUES (:pk, :m)").param("pk", pk("payment_request", id)).param("m", "m-" + id).update();
        return pk("payment_request", id);
    }

    private Long transaction(final String id, final LocalDate booked, final Instant imported, final String status) {
        jdbcClient.sql("""
                        INSERT INTO bank_transaction (id, booked_on, amount_ore, text, fingerprint, status, imported_by, imported_at)
                        VALUES (:id, :b, 20000, 'text', :id, :s, 'x', :i)""")
                .param("id", id).param("b", booked).param("s", status).param("i", Timestamp.from(imported)).update();
        return pk("bank_transaction", id);
    }

    private void payment(final String id, final Long request, final LocalDate paidOn, final Instant recorded, final Long transaction) {
        jdbcClient.sql("""
                        INSERT INTO payment (id, request_pk, paid_on, amount, how, recorded_by, recorded_at, transaction_pk) VALUES (:id, :r, :p, 200, 'SWISH', 'x', :at, :t)""")
                .param("id", id).param("r", request).param("p", paidOn).param("at", Timestamp.from(recorded)).param("t", transaction).update();
    }

    private void refund(final String id, final Long request, final LocalDate on, final Instant recorded) {
        jdbcClient.sql("INSERT INTO refund (id, request_pk, refunded_on, amount, note, recorded_by, recorded_at) VALUES (:id, :r, :on, 200, 'n', 'x', :at)")
                .param("id", id).param("r", request).param("on", on).param("at", Timestamp.from(recorded)).update();
        jdbcClient.sql("INSERT INTO refund_membership (refund_pk, membership_id) VALUES (:pk, 'm')").param("pk", pk("refund", id)).update();
    }

    private void accessChange(final String id, final Instant at) {
        jdbcClient.sql("INSERT INTO access_change (id, user_id, changed_by, action, at) VALUES (:id, 'u', 'x', 'ACCESS', :at)").param("id", id).param("at", Timestamp.from(at)).update();
    }

    private static LocalDate lastDay() {
        return LocalDate.of(2026, 12, 31);
    }

    @Test
    void aRequestGoesWithEverythingBehindItOnTheFirstDayOfTheEighthYearAndTheMembershipStays() {
        final Long request = request("old", LAST_OLD, LAST_OLD, 2026);

        payment("p", request, lastDay(), LAST_OLD, transaction("t", lastDay(), LAST_OLD, "MATCHED"));
        refund("f", request, lastDay(), LAST_OLD);
        jdbcClient.sql("INSERT INTO personal_link (request_pk, token_hash, expires_at, created_at) VALUES (:r, 'h', :at, :at)").param("r", request)
                .param("at", Timestamp.from(LAST_OLD)).update();
        accessChange("a", LAST_OLD);

        assertThat(runAt("2033-12-31T23:59:59")).isZero();
        assertThat(count("payment_request")).isEqualTo(1);

        assertThat(runAt("2034-01-01T00:00:00")).isEqualTo(3);
        for (final String table : List.of("payment_request", "payment_request_membership", "payment", "refund", "refund_membership", "personal_link", "bank_transaction",
                "access_change")) {
            assertThat(count(table)).as(table).isZero();
        }
        assertThat(jdbcClient.sql("SELECT status FROM membership").query(String.class).single()).isEqualTo("PAID");
    }

    @Test
    void whateverHappenedToARequestLaterKeepsAllOfIt() {
        final LocalDate newYearsDay = LocalDate.of(2027, 1, 1);

        request("made-later", FIRST_KEPT, null, 2026);
        request("reported-later", LAST_OLD, FIRST_KEPT, 2026);
        request("for-a-later-year", LAST_OLD, null, 2027);
        payment("p1", request("paid-later", LAST_OLD, null, 2026), newYearsDay, LAST_OLD, null);
        payment("p2", request("recorded-later", LAST_OLD, null, 2026), lastDay(), FIRST_KEPT, null);
        payment("p3", request("imported-later", LAST_OLD, null, 2026), lastDay(), LAST_OLD, transaction("t3", lastDay(), FIRST_KEPT, "MATCHED"));
        refund("f1", request("refunded-later", LAST_OLD, null, 2026), newYearsDay, LAST_OLD);
        refund("f2", request("refund-recorded-later", LAST_OLD, null, 2026), lastDay(), FIRST_KEPT);
        accessChange("a", FIRST_KEPT);

        assertThat(runAt("2034-12-31T23:59:59")).isZero();
        assertThat(count("payment_request")).isEqualTo(8);
        assertThat(count("payment")).isEqualTo(3);
        assertThat(count("refund")).isEqualTo(2);
        assertThat(count("access_change")).isEqualTo(1);
    }

    @Test
    void aTransactionThatPaidForTwoRequestsStaysWhileOneOfThemDoes() {
        final Long shared = transaction("t", lastDay(), LAST_OLD, "MATCHED");

        payment("p1", request("old", LAST_OLD, null, 2026), lastDay(), LAST_OLD, shared);
        payment("p2", request("kept", LAST_OLD, null, 2027), lastDay(), LAST_OLD, shared);

        assertThat(runAt("2034-06-01T12:00:00")).isEqualTo(1);
        assertThat(jdbcClient.sql("SELECT id FROM payment_request").query(String.class).list()).containsExactly("kept");
        assertThat(count("bank_transaction")).isEqualTo(1);
    }

    @Test
    void whatTheSpecDoesNotListIsNotTouched() {
        transaction("unmatched", lastDay(), LAST_OLD, "UNMATCHED");
        transaction("dismissed", lastDay(), LAST_OLD, "DISMISSED");
        membership("alone", 1990);
        jdbcClient.sql("INSERT INTO audit_entry (actor, action, at) VALUES ('x', 'WAIVER', :at)").param("at", Timestamp.from(LAST_OLD)).update();
        jdbcClient.sql("INSERT INTO reminder_email (spexare_id, request_id, kind, sent_at) VALUES ('sp', 'old', 'LINK', :at)").param("at", Timestamp.from(LAST_OLD)).update();

        assertThat(runAt("2050-01-01T00:00:00")).isZero();
        assertThat(count("bank_transaction")).isEqualTo(2);
        assertThat(count("membership")).isEqualTo(1);
        assertThat(count("audit_entry")).isEqualTo(1);
        assertThat(count("reminder_email")).isEqualTo(1);
    }

    @Test
    void theJobIsOnTheMaintenancePageAndRunsOnDemand() {
        request("this-year", Instant.now(), null, java.time.Year.now(ZONE).getValue());

        graphQl(userToken(ADMIN)).document("mutation { runMaintenanceJob(name: \"OLD_RECORDS\") { name lastSucceeded handled schedule } }").execute().errors().verify()
                .path("runMaintenanceJob.lastSucceeded").entity(Boolean.class).isEqualTo(true)
                .path("runMaintenanceJob.handled").entity(Integer.class).isEqualTo(0);
        assertThat(count("payment_request")).isEqualTo(1);
        graphQl(userToken(TREASURER)).document("mutation { runMaintenanceJob(name: \"OLD_RECORDS\") { name } }").execute().errors()
                .satisfy(errors -> assertThat(errors).isNotEmpty());
    }
}
