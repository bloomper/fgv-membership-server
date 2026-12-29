package nu.fgv.membership.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.graphql.ResponseError;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One request at a time pays for a membership (spec 4.3): what a request buys is its own, and a membership that counts is
 * never touched by another request that is cancelled, reported or undone.
 */
class OverlappingRequestsIntegrationTest extends AbstractPaymentIntegrationTest {

    private static final String OTHER = "0197d6a0-0000-7000-8000-000000000002";
    private static final Pattern LINK = Pattern.compile("/pay/([A-Za-z0-9_-]{40,})");

    @BeforeEach
    void knownMember() {
        spexregisterKnowsTheMember();
    }

    private String status(final String requestId) {
        return jdbcClient.sql("SELECT status FROM payment_request WHERE id = :id").param("id", requestId).query(String.class).single();
    }

    /**
     * Each membership as "year status lifetime".
     */
    private List<String> memberships() {
        return memberships(SPEXARE_ID);
    }

    private List<String> memberships(final String spexareId) {
        return jdbcClient.sql("SELECT membership_year, status, lifetime FROM membership WHERE spexare_id = :s ORDER BY membership_year").param("s", spexareId)
                .query((rs, _) -> rs.getInt(1) + " " + rs.getString(2) + (rs.getBoolean(3) ? " for life" : "")).list();
    }

    private List<String> feed() {
        return jdbcClient.sql("SELECT kind FROM membership_change ORDER BY sequence").query(String.class).list();
    }

    private void report(final String requestId) {
        graphQl(userToken(MEMBER)).document("mutation($id: ID!) { reportPaid(id: $id) { status } }").variable("id", requestId).execute().errors().verify();
    }

    private void cancel(final String requestId) {
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { cancelPaymentRequest(id: $id) { status } }").variable("id", requestId).execute().errors().verify();
    }

    private void waive(final int year, final boolean lifetime) {
        graphQl(userToken(BOARD)).document("mutation($s: ID!, $y: Int!, $l: Boolean!) { grantWaiver(spexareId: $s, year: $y, lifetime: $l, note: \"Heder\") { id } }")
                .variable("s", SPEXARE_ID).variable("y", year).variable("l", lifetime).execute().errors().verify();
    }

    private List<ResponseError> refusedRequest(final String fee, final String language) {
        final List<ResponseError> found = new ArrayList<>();

        graphQl(userToken(MEMBER)).mutate().header("Accept-Language", language).build()
                .document("mutation($fees: [ID!]!) { requestPayment(feeLevelIds: $fees) { id } }").variable("fees", List.of(fee)).execute()
                .errors().satisfy(found::addAll);
        return found;
    }

    /**
     * Two requests that can both be paid and share a membership, as they could be made before this was refused.
     */
    private String secondRequestForTheSame(final String requestId, final String reference) {
        final String id = java.util.UUID.randomUUID().toString();

        jdbcClient.sql("""
                        INSERT INTO payment_request (id, reference, spexare_id, amount, status, created_by, created_at)
                        SELECT :id, :ref, spexare_id, amount, 'OPEN', created_by, created_at FROM payment_request WHERE id = :first""")
                .param("id", id).param("ref", reference).param("first", requestId).update();
        jdbcClient.sql("""
                        INSERT INTO payment_request_membership (request_pk, membership_id, lifetime)
                        SELECT (SELECT pk FROM payment_request WHERE id = :id), prm.membership_id, prm.lifetime
                        FROM payment_request_membership prm JOIN payment_request r ON r.pk = prm.request_pk WHERE r.id = :first""")
                .param("id", id).param("first", requestId).update();
        return id;
    }

    @Test
    void aLifeRequestReplacesTheUnpaidYearlyOneAndBuysALifeMembership() {
        final String yearly = requestPayment(createFee("STANDARD", YEAR, 200));
        final String life = requestPayment(createFee("LIFETIME", YEAR, 2000));

        assertThat(status(yearly)).isEqualTo("CANCELLED");
        assertThat(memberships()).containsExactly(YEAR + " PENDING for life");
        // The replaced request cannot be paid, so 200 kr can never buy a life membership
        graphQl(userToken(TREASURER)).document("mutation($id: ID!, $d: String!) { recordPayment(requestId: $id, paidOn: $d, amount: 200, how: SWISH) { id } }")
                .variable("id", yearly).variable("d", YEAR + "-06-01").execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        record(life, 2000);
        assertThat(memberships()).containsExactly(YEAR + " PAID for life");
    }

    @Test
    void aYearlyRequestReplacesTheUnpaidLifeOneAndBuysOneYear() {
        final String life = requestPayment(createFee("LIFETIME", YEAR, 2000));
        final String yearly = requestPayment(createFee("STANDARD", YEAR, 200));

        assertThat(status(life)).isEqualTo("CANCELLED");
        record(yearly, 200);
        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(feed()).containsExactly("UPSERT");
    }

    @Test
    void aFamilyRequestThatIsReplacedLeavesNothingOfTheFamilyBehind() {
        requestPayment(createFee("FAMILY", YEAR, 350));
        record(requestPayment(createFee("STANDARD", YEAR, 200)), 200);

        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM membership WHERE family_id IS NOT NULL").query(Long.class).single()).isZero();
    }

    @Test
    void anotherYearIsNotReplacedAndALifeFeeInTheSameRequestStartsAfterTheYear() {
        final String thisYear = requestPayment(createFee("STANDARD", YEAR, 200));
        final String nextYear = requestPayment(createFee("STANDARD", YEAR + 1, 210));

        assertThat(status(thisYear)).isEqualTo("OPEN");
        assertThat(status(nextYear)).isEqualTo("OPEN");

        final String both = requestPayment(createFee("LIFETIME", YEAR, 2000), createFee("STANDARD", YEAR, 200));

        assertThat(status(thisYear)).isEqualTo("CANCELLED");
        assertThat(status(nextYear)).isEqualTo("CANCELLED");
        record(both, 2200);
        assertThat(memberships()).containsExactly(YEAR + " PAID", YEAR + 1 + " PAID for life");
    }

    @Test
    void aRequestThatIsReportedOrPartlyPaidIsNotReplacedAndTheMemberIsToldWhyInTheirLanguage() {
        final String yearly = requestPayment(createFee("STANDARD", YEAR, 200));
        final String reference = referenceOf(yearly);
        final String life = createFee("LIFETIME", YEAR, 2000);

        report(yearly);
        assertThat(refusedRequest(life, "sv")).singleElement().satisfies(error -> {
            assertThat(error.getMessage()).contains("Det finns redan en betalning").contains(reference);
            assertThat(error.getExtensions()).containsEntry("classification", "BAD_REQUEST");
        });
        assertThat(refusedRequest(life, "en").getFirst().getMessage()).contains("There is already a payment").contains(reference);
        assertThat(status(yearly)).isEqualTo("REPORTED");
        assertThat(memberships()).containsExactly(YEAR + " REPORTED");

        final String next = requestPayment(createFee("STANDARD", YEAR + 1, 210));

        record(next, 100);
        assertThat(refusedRequest(createFee("STANDARD", YEAR + 1, 250), "sv")).hasSize(1);
        assertThat(status(next)).isEqualTo("OPEN");
    }

    @Test
    void cancellingOrReportingAnotherRequestLeavesAPaidMembershipAlone() {
        final String first = requestPayment(createFee("STANDARD", YEAR, 200));
        final String second = secondRequestForTheSame(first, "FGV99AAAA");
        final String third = secondRequestForTheSame(first, "FGV99BBBB");

        record(first, 200);
        report(second);
        assertThat(memberships()).containsExactly(YEAR + " PAID");
        cancel(second);
        cancel(third);

        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(status(second)).isEqualTo("CANCELLED");
        assertThat(feed()).containsExactly("UPSERT");
    }

    @Test
    void cancellingOneOfTwoOpenRequestsLeavesTheMembershipWaitingForTheOther() {
        final String first = requestPayment(createFee("STANDARD", YEAR, 200));
        final String second = secondRequestForTheSame(first, "FGV99AAAA");

        cancel(second);
        assertThat(memberships()).containsExactly(YEAR + " PENDING");
        record(first, 200);
        assertThat(memberships()).containsExactly(YEAR + " PAID");
    }

    @Test
    void undoingOneOfTwoPaymentsForAMembershipKeepsItWhileTheOtherPaysForIt() {
        final String first = requestPayment(createFee("STANDARD", YEAR, 200));
        final String second = secondRequestForTheSame(first, "FGV99AAAA");

        record(first, 200);
        record(second, 200);

        final List<String> payments = jdbcClient.sql("SELECT id FROM payment ORDER BY pk").query(String.class).list();

        undo(payments.getFirst());
        assertThat(memberships()).containsExactly(YEAR + " PAID");
        undo(payments.getLast());
        assertThat(memberships()).containsExactly(YEAR + " PENDING");
        assertThat(feed()).containsExactly("UPSERT", "DELETE");
    }

    private void undo(final String paymentId) {
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }").variable("id", paymentId).execute().errors().verify();
    }

    @Test
    void aFreeMembershipGrantedMeanwhileIsKeptAndWhatWasPaidForLifeStartsAfterIt() {
        final String life = requestPayment(createFee("LIFETIME", YEAR, 2000));

        waive(YEAR, false);
        report(life);
        assertThat(memberships()).containsExactly(YEAR + " WAIVED");
        record(life, 2000);

        assertThat(memberships()).containsExactly(YEAR + " WAIVED", YEAR + 1 + " PAID for life");
        graphQl(userToken(MEMBER)).document("query($id: ID!) { paymentRequest(id: $id) { memberships { year lifetime status } } }").variable("id", life)
                .execute().errors().verify()
                .path("paymentRequest.memberships[*].year").entityList(Integer.class).containsExactly(YEAR + 1)
                .path("paymentRequest.memberships[*].lifetime").entityList(Boolean.class).containsExactly(true)
                .path("paymentRequest.memberships[*].status").entityList(String.class).containsExactly("PAID");

        undo(jdbcClient.sql("SELECT id FROM payment").query(String.class).single());
        assertThat(memberships()).containsExactly(YEAR + " WAIVED", YEAR + 1 + " REPORTED for life");
    }

    @Test
    void aYearlyRequestStaysYearlyWhenALifeMembershipIsGrantedMeanwhile() {
        final String yearly = requestPayment(createFee("STANDARD", YEAR, 200));

        waive(YEAR, true);
        cancel(yearly);

        assertThat(memberships()).containsExactly(YEAR + " WAIVED for life");
        assertThat(feed()).containsExactly("UPSERT");
    }

    @Test
    void somebodyOnARevivalsRequestCannotAskThemselvesUntilItIsCancelled() {
        final String fee = createFee("STANDARD", YEAR, 200);
        final String revival = graphQl(serviceToken("fgv-revival-service")).document("""
                        mutation($ids: [ID!]!, $fee: ID!) { createRevivalPaymentRequest(payerLabel: "Nyuppsättning", spexareIds: $ids, feeLevelId: $fee) { requestId } }""")
                .variable("ids", List.of(SPEXARE_ID, OTHER)).variable("fee", fee).execute().errors().verify()
                .path("createRevivalPaymentRequest.requestId").entity(String.class).get();

        assertThat(refusedRequest(fee, "sv").getFirst().getMessage()).contains("någon annans betalning");
        assertThat(refusedRequest(createFee("LIFETIME", YEAR, 2000), "sv")).hasSize(1);
        assertThat(status(revival)).isEqualTo("OPEN");

        cancel(revival);
        record(requestPayment(fee), 200);
        assertThat(memberships()).containsExactly(YEAR + " PAID");
        assertThat(memberships(OTHER)).containsExactly(YEAR + " CANCELLED");
    }

    @Test
    void aFamilyMemberWithTheirOwnRequestIsNotAddedToTheFamilys() {
        final String standard = createFee("STANDARD", YEAR, 200);

        graphQl(userToken(TREASURER)).document("mutation($ids: [ID!]!, $s: ID!) { sendPaymentLink(spexareId: $s, feeLevelIds: $ids) }")
                .variable("ids", List.of(standard)).variable("s", SPEXARE_ID).execute().errors().verify();
        jdbcClient.sql("UPDATE membership SET spexare_id = :o").param("o", OTHER).update();
        jdbcClient.sql("UPDATE payment_request SET spexare_id = :o").param("o", OTHER).update();

        final String family = requestPayment(createFee("FAMILY", YEAR, 350));

        graphQl(userToken(BOARD)).document("mutation($r: ID!, $s: [ID!]!) { addFamilyMembers(requestId: $r, spexareIds: $s) { id } }")
                .variable("r", family).variable("s", List.of(OTHER)).execute().errors()
                .satisfy(errors -> assertThat(errors).singleElement().satisfies(error -> assertThat(error.getMessage()).contains("någon annans betalning")));
        assertThat(memberships(OTHER)).containsExactly(YEAR + " PENDING");
    }

    @Test
    void familyMembersAddedWhenThePayerWasGrantedAFreeMembershipStillWaitForThePayment() {
        final String family = requestPayment(createFee("FAMILY", YEAR, 350));

        waive(YEAR, false);
        graphQl(userToken(BOARD)).document("mutation($r: ID!, $s: [ID!]!) { addFamilyMembers(requestId: $r, spexareIds: $s) { id } }")
                .variable("r", family).variable("s", List.of(OTHER)).execute().errors().verify();

        assertThat(memberships(OTHER)).containsExactly(YEAR + " PENDING");
    }

    @Test
    void aLinkTheBoardSentSaysItIsCancelledOnceTheMemberHasAskedThemselves() {
        final String fee = createFee("STANDARD", YEAR, 200);

        graphQl(userToken(BOARD)).document("mutation($s: ID!, $f: [ID!]!) { sendPaymentLink(spexareId: $s, feeLevelIds: $f) }")
                .variable("s", SPEXARE_ID).variable("f", List.of(fee)).execute().errors().verify();

        final Matcher link = LINK.matcher(body(mailTo(MEMBER)));

        assertThat(link.find()).isTrue();

        final String own = requestPayment(fee);

        http().get().uri("/api/personal/" + link.group(1)).exchange().expectStatus().isOk().expectBody().jsonPath("$.status").isEqualTo("CANCELLED");
        // Reporting through the old link changes nothing
        http().post().uri("/api/personal/" + link.group(1) + "/report").header("Content-Type", "application/json").bodyValue("{}").exchange().expectStatus().isOk();
        assertThat(status(own)).isEqualTo("OPEN");
        assertThat(memberships()).containsExactly(YEAR + " PENDING");
    }

    @Test
    void aTransactionWithTheReferenceOfAReplacedRequestIsLeftForTheTreasurer() {
        final String yearly = requestPayment(createFee("STANDARD", YEAR, 200));
        final String reference = referenceOf(yearly);
        final String life = requestPayment(createFee("LIFETIME", YEAR, 2000));
        final String format = graphQl(userToken(ADMIN)).document("mutation($input: BankFormatInput!) { bankFormatSave(input: $input) { id } }")
                .variable("input", Map.of("name", "Testbanken", "dateColumn", 1, "amountColumn", 2, "textColumn", 3))
                .execute().errors().verify().path("bankFormatSave.id").entity(String.class).get();

        graphQl(userToken(TREASURER)).document("mutation($f: ID!, $c: String!) { importStatement(formatId: $f, fileName: \"a.csv\", content: $c) { added matched } }")
                .variable("f", format).variable("c", "Datum;Belopp;Text\n" + YEAR + "-06-02;200,00;" + reference + "\n" + YEAR + "-06-03;2000,00;" + referenceOf(life) + "\n")
                .execute().errors().verify()
                .path("importStatement.added").entity(Integer.class).isEqualTo(2)
                .path("importStatement.matched").entity(Integer.class).isEqualTo(1);
        assertThat(memberships()).containsExactly(YEAR + " PAID for life");
    }

    @Test
    void requestsMadeAtTheSameTimeLeaveOnlyOneThatCanBePaid() throws Exception {
        final String yearly = createFee("STANDARD", YEAR, 200);
        final String life = createFee("LIFETIME", YEAR, 2000);

        userToken(MEMBER);
        for (int round = 0; round < 5; round++) {
            final List<Callable<Object>> clicks = new ArrayList<>();

            for (int i = 0; i < 6; i++) {
                final String fee = i % 2 == 0 ? yearly : life;

                clicks.add(() -> graphQl(userToken(MEMBER)).document("mutation($fees: [ID!]!) { requestPayment(feeLevelIds: $fees) { id } }")
                        .variable("fees", List.of(fee)).execute().errors().satisfy(errors -> assertThat(errors)
                                .allSatisfy(error -> assertThat(error.getExtensions()).containsEntry("classification", "CONFLICT"))));
            }
            try (ExecutorService pool = Executors.newFixedThreadPool(clicks.size())) {
                for (final Future<Object> click : pool.invokeAll(clicks)) {
                    click.get();
                }
            }

            final var open = jdbcClient.sql("""
                            SELECT r.amount, m.lifetime, prm.lifetime FROM payment_request r JOIN payment_request_membership prm ON prm.request_pk = r.pk
                            JOIN membership m ON m.id = prm.membership_id WHERE r.status = 'OPEN'""")
                    .query((rs, _) -> rs.getInt(1) + " " + rs.getBoolean(2) + " " + rs.getBoolean(3)).list();

            assertThat(open).hasSize(1).first().isIn("200 false false", "2000 true true");
        }
    }
}
