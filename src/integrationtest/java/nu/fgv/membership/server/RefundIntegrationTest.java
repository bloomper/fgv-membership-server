package nu.fgv.membership.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.test.tester.GraphQlTester;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Refunds (spec 5.4): the treasurer writes down what was paid back, the memberships it ends stop counting and leave the
 * feed, and it is in the change log and the bookkeeping export.
 */
class RefundIntegrationTest extends AbstractPaymentIntegrationTest {

    private static final String OTHER = "0197d6a0-0000-7000-8000-000000000002";

    @BeforeEach
    void knownMember() {
        spexregisterKnowsTheMember();
    }

    private GraphQlTester.Response refund(final String who, final String requestId, final int amount, final List<String> ended, final String note) {
        return graphQl(userToken(who)).document("mutation($input: RefundInput!) { recordRefund(input: $input) { id reference amount ended { year } } }")
                .variable("input", Map.of("requestId", requestId, "refundedOn", YEAR + "-07-01", "amount", amount, "membershipIds", ended, "note", note)).execute();
    }

    private static void refused(final GraphQlTester.Response response, final String why) {
        response.errors().satisfy(errors -> assertThat(errors).singleElement().satisfies(error -> assertThat(error.getMessage()).contains(why)));
    }

    private List<String> memberships() {
        return jdbcClient.sql("SELECT membership_year, status, lifetime FROM membership ORDER BY membership_year, pk")
                .query((rs, _) -> rs.getInt(1) + " " + rs.getString(2) + (rs.getBoolean(3) ? " for life" : "")).list();
    }

    private String membershipOf(final int year) {
        return jdbcClient.sql("SELECT id FROM membership WHERE membership_year = :y ORDER BY pk LIMIT 1").param("y", year).query(String.class).single();
    }

    private List<String> feed() {
        return jdbcClient.sql("SELECT kind FROM membership_change ORDER BY sequence").query(String.class).list();
    }

    private String paidRequest(final int amount, final String... fees) {
        final String request = requestPayment(fees);

        record(request, amount);
        return request;
    }

    @Test
    void refundingEverythingEndsTheMembershipAndLeavesTheFeedAndIsAudited() {
        final String request = paidRequest(200, createFee("STANDARD", YEAR, 200));

        // Nothing picked, but nothing is left of what was paid either
        refund(TREASURER, request, 200, List.of(), "Flyttar utomlands").errors().verify().path("recordRefund.ended[0].year").entity(Integer.class).isEqualTo(YEAR);

        assertThat(memberships()).containsExactly(YEAR + " CANCELLED");
        assertThat(feed()).containsExactly("UPSERT", "DELETE");
        assertThat(jdbcClient.sql("SELECT detail FROM audit_entry WHERE action = 'REFUND_RECORDED'").query(String.class).single())
                .isEqualTo("200 kr, ended " + YEAR + ": Flyttar utomlands");
        graphQl(userToken(TREASURER)).document("{ refunds { reference spexareName refundedOn amount note ended { year lifetime } } paymentsThisYear { requestId refundable memberships { id year } } }")
                .execute().errors().verify()
                .path("refunds[0].spexareName").entity(String.class).isEqualTo("Greta Test")
                .path("refunds[0].refundedOn").entity(String.class).isEqualTo(YEAR + "-07-01")
                .path("refunds[0].ended[0].year").entity(Integer.class).isEqualTo(YEAR)
                .path("paymentsThisYear[0].requestId").entity(String.class).isEqualTo(request)
                .path("paymentsThisYear[0].refundable").entity(Integer.class).isEqualTo(0);
        graphQl(userToken(TREASURER)).document("query($y: Int) { refunds(year: $y) { id } paymentsThisYear(year: $y) { id } }").variable("y", YEAR - 1).execute().errors().verify()
                .path("refunds").entityList(Object.class).hasSize(0).path("paymentsThisYear").entityList(Object.class).hasSize(0);

        // The member can ask to pay again
        record(requestPayment(createFee("STANDARD", YEAR, 200)), 200);
        assertThat(memberships()).containsExactly(YEAR + " PAID");
    }

    @Test
    void onlyTheTreasurerMayRefund() {
        final String request = paidRequest(200, createFee("STANDARD", YEAR, 200));

        for (final String who : List.of(MEMBER, BOARD)) {
            refund(who, request, 200, List.of(), "Nej").errors().satisfy(errors -> assertThat(errors).singleElement()
                    .satisfies(error -> assertThat(error.getExtensions()).containsEntry("classification", "FORBIDDEN")));
            graphQl(userToken(who)).document("{ refunds { id } }").execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
            graphQl(userToken(who)).document("mutation { undoRefund(id: \"x\") }").execute().errors().satisfy(errors -> assertThat(errors).singleElement()
                    .satisfies(error -> assertThat(error.getExtensions()).containsEntry("classification", "FORBIDDEN")));
        }
        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM refund").query(Long.class).single()).isZero();
    }

    @Test
    void whatWasPaidTooMuchCanGoBackWithoutEndingAnything() {
        final String request = paidRequest(300, createFee("STANDARD", YEAR, 200));

        refund(TREASURER, request, 100, List.of(), "Betalade för mycket").errors().verify();

        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(feed()).containsExactly("UPSERT");
        refused(refund(TREASURER, request, 201, List.of(), "För mycket"), "200 kr kvar");
        graphQl(userToken(TREASURER)).document("query($id: ID!) { paymentRequest(id: $id) { paid refunded } }").variable("id", request).execute().errors().verify()
                .path("paymentRequest.paid").entity(Integer.class).isEqualTo(300).path("paymentRequest.refunded").entity(Integer.class).isEqualTo(100);
    }

    @Test
    void oneOfTwoYearsCanBeRefunded() {
        final String request = paidRequest(410, createFee("STANDARD", YEAR, 200), createFee("STANDARD", YEAR + 1, 210));

        refund(TREASURER, request, 210, List.of(membershipOf(YEAR + 1)), "Slutar").errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " PAID", YEAR + 1 + " CANCELLED");
    }

    @Test
    void aFamilysMembershipEndsForEveryoneInIt() {
        final String request = paidRequest(350, createFee("FAMILY", YEAR, 350));

        graphQl(userToken(BOARD)).document("mutation($r: ID!, $s: [ID!]!) { addFamilyMembers(requestId: $r, spexareIds: $s) { id } }")
                .variable("r", request).variable("s", List.of(OTHER)).execute().errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " PAID", YEAR + " PAID");

        refund(TREASURER, request, 300, List.of(membershipOf(YEAR)), "En del behålls").errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " CANCELLED", YEAR + " CANCELLED");
    }

    @Test
    void aMembershipThatWasGrantedAfterwardsIsNotEnded() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        graphQl(userToken(BOARD)).document("mutation($s: ID!, $y: Int!) { grantWaiver(spexareId: $s, year: $y, lifetime: false, note: \"Heder\") { id } }")
                .variable("s", SPEXARE_ID).variable("y", YEAR).execute().errors().verify();
        record(request, 200);
        refund(TREASURER, request, 200, List.of(membershipOf(YEAR)), "Behövde inte betala").errors().verify();

        assertThat(memberships()).containsExactly(YEAR + " WAIVED");
        assertThat(feed()).containsExactly("UPSERT");
    }

    @Test
    void aRequestThatStillWaitsForMoneyIsCancelledBeforeWhatWasPaidGoesBack() {
        final String request = paidRequest(50, createFee("STANDARD", YEAR, 200));

        refused(refund(TREASURER, request, 50, List.of(), "Ångrade sig"), "Avbryt den innan");
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { cancelPaymentRequest(id: $id) { id } }").variable("id", request).execute().errors().verify();
        refund(TREASURER, request, 50, List.of(), "Ångrade sig").errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " CANCELLED");
    }

    @Test
    void aRefundNeedsAnAmountAReasonAndMembershipsOfTheRequest() {
        final String request = paidRequest(200, createFee("STANDARD", YEAR, 200));

        refused(refund(TREASURER, request, 0, List.of(), "x"), "more than nothing");
        refused(refund(TREASURER, request, 100, List.of(), " "), "note");
        refused(refund(TREASURER, request, 100, List.of("someone-elses"), "x"), "does not pay for");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM refund").query(Long.class).single()).isZero();
    }

    @Test
    void aRefundWrittenDownByMistakeCanBeUndoneAndThePaymentOnlyAfterIt() {
        final String request = paidRequest(2000, createFee("LIFETIME", YEAR, 2000));
        final String payment = jdbcClient.sql("SELECT id FROM payment").query(String.class).single();
        final String refund = refund(TREASURER, request, 2000, List.of(), "Fel person").errors().verify().path("recordRefund.id").entity(String.class).get();

        refused(graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }").variable("id", payment).execute(), "Ångra återbetalningen först");
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoRefund(id: $id) }").variable("id", refund).execute().errors().verify();

        assertThat(memberships()).containsExactly(YEAR + " PAID for life");
        assertThat(jdbcClient.sql("SELECT how FROM membership").query(String.class).single()).isEqualTo("SWISH");
        assertThat(feed()).containsExactly("UPSERT", "DELETE", "UPSERT");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM audit_entry WHERE action = 'REFUND_UNDONE'").query(Long.class).single()).isEqualTo(1);
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }").variable("id", payment).execute().errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " PENDING for life");
    }

    @Test
    void aRefundIsNotUndoneOnceTheMembershipHasBeenPaidForAnewAndEachPaymentIsItsOwn() {
        final String fee = createFee("STANDARD", YEAR, 200);
        final String first = paidRequest(200, fee);
        final String refund = refund(TREASURER, first, 200, List.of(), "Fel").errors().verify().path("recordRefund.id").entity(String.class).get();
        final String second = requestPayment(fee);

        refused(graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoRefund(id: $id) }").variable("id", refund).execute(), "kan inte ångras");
        record(second, 200);
        refused(graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoRefund(id: $id) }").variable("id", refund).execute(), "kan inte ångras");

        // The first request was refunded, so it does not keep the membership alive when the second payment is undone
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }")
                .variable("id", jdbcClient.sql("SELECT id FROM payment ORDER BY pk DESC LIMIT 1").query(String.class).single()).execute().errors().verify();
        assertThat(memberships()).containsExactly(YEAR + " PENDING");
    }

    @Test
    void theBookkeepingExportHasTheRefundAsANegativeAmount() throws IOException {
        final String request = paidRequest(200, createFee("STANDARD", YEAR, 200));

        refund(TREASURER, request, 150, List.of(membershipOf(YEAR)), "Delvis tillbaka").errors().verify();

        final byte[] file = http().get().uri("/api/exports/payments.xlsx?year=" + YEAR).header("Authorization", userToken(TREASURER)).exchange().expectStatus().isOk()
                .expectBody(byte[].class).returnResult().getResponseBody();
        final StringBuilder text = new StringBuilder();

        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(file))) {
            for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                text.append(new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(text).contains("Återbetalning", "Delvis tillbaka", "-150", YEAR + "-07-01", "Greta Test");
    }
}
