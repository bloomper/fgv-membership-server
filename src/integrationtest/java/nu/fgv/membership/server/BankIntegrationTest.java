package nu.fgv.membership.server;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Importing a bank statement: a transaction with a valid reference that covers the request is matched at once, the rest
 * is suggested or matched by hand, and importing the same file again adds nothing.
 */
class BankIntegrationTest extends AbstractPaymentIntegrationTest {

    private String format;

    @BeforeEach
    void bankFormat() {
        spexregisterKnowsTheMember();
        format = graphQl(userToken(ADMIN)).document("mutation($input: BankFormatInput!) { bankFormatSave(input: $input) { id } }")
                .variable("input", Map.of("name", "Testbanken " + System.nanoTime(), "charset", "UTF-8", "delimiter", ";", "headerLines", 1, "dateColumn", 1,
                        "amountColumn", 2, "textColumn", 3, "payerColumn", 4, "dateFormat", "yyyy-MM-dd", "decimalComma", true))
                .execute().errors().verify().path("bankFormatSave.id").entity(String.class).get();
    }

    private String upload(final String content) {
        return graphQl(userToken(TREASURER)).document("""
                        mutation($f: ID!, $content: String!) { importStatement(formatId: $f, fileName: "nov.csv", content: $content) { read added duplicates outgoing matched errors } }""")
                .variable("f", format).variable("content", content).execute().errors().verify().path("importStatement").entity(Map.class).get().toString();
    }

    @Test
    void aTransactionWithTheReferenceIsMatchedAtOnceAndANewUploadAddsNothing() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));
        final String file = "Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;Swish " + referenceOf(request) + ";GRETA TEST\n" + YEAR + "-06-03;-50,00;Avgift;\n";

        assertThat(upload(file)).contains("added=1").contains("matched=1").contains("outgoing=1");
        assertThat(jdbcClient.sql("SELECT status FROM membership").query(String.class).single()).isEqualTo("PAID");
        assertThat(jdbcClient.sql("SELECT how FROM payment").query(String.class).single()).isEqualTo("SWISH");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM payment WHERE transaction_pk IS NOT NULL").query(Long.class).single()).isEqualTo(1);

        assertThat(upload(file)).contains("added=0").contains("duplicates=1").contains("matched=0");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM payment").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aTransactionWithoutAReferenceIsSuggestedByNameAndAmountAndMatchedByHand() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        assertThat(upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;Medlemsavgift;GRETA TEST\n")).contains("added=1").contains("matched=0");

        final String transaction = graphQl(userToken(TREASURER)).document("{ unmatchedTransactions { id amount payer } }").execute().errors().verify()
                .path("unmatchedTransactions[0].id").entity(String.class).get();

        graphQl(userToken(TREASURER)).document("query($id: ID!) { transactionSuggestions(id: $id) { requestId why spexareName } }").variable("id", transaction)
                .execute().errors().verify().path("transactionSuggestions[0].requestId").entity(String.class).isEqualTo(request)
                .path("transactionSuggestions[0].why").entity(String.class).isEqualTo("NAME");

        graphQl(userToken(TREASURER)).document("mutation($id: ID!, $r: [ID!]!) { matchTransaction(id: $id, requestIds: $r) { status } }")
                .variable("id", transaction).variable("r", java.util.List.of(request)).execute().errors().verify();
        assertThat(jdbcClient.sql("SELECT status FROM membership").query(String.class).single()).isEqualTo("PAID");
        graphQl(userToken(TREASURER)).document("{ unmatchedTransactions { id } }").execute().errors().verify().path("unmatchedTransactions").entityList(Object.class).hasSize(0);
    }

    @Test
    void aMistypedReferenceIsSuggestedAndATransactionThatIsNotAMembershipPaymentIsDismissed() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));
        final String reference = referenceOf(request);
        final char wrong = reference.charAt(8) == 'A' ? 'B' : 'A';

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;50,00;" + reference.substring(0, 8) + wrong + ";Någon\n" + YEAR + "-06-03;99,00;Privat;Anna\n");

        final var transactions = graphQl(userToken(TREASURER)).document("{ unmatchedTransactions { id payer } }").execute().errors().verify();
        final String mistyped = transactions.path("unmatchedTransactions[?(@.payer == 'Någon')].id").entityList(String.class).get().getFirst();
        final String privateOne = transactions.path("unmatchedTransactions[?(@.payer == 'Anna')].id").entityList(String.class).get().getFirst();

        graphQl(userToken(TREASURER)).document("query($id: ID!) { transactionSuggestions(id: $id) { requestId why } }").variable("id", mistyped)
                .execute().errors().verify().path("transactionSuggestions[0].why").entity(String.class).isEqualTo("REFERENCE");
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { dismissTransaction(id: $id) { status } }").variable("id", privateOne).execute().errors().verify();
        assertThat(jdbcClient.sql("SELECT text FROM bank_transaction WHERE status = 'DISMISSED'").query(String.class).optional()).isEmpty();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM bank_transaction WHERE status = 'DISMISSED' AND payer IS NULL").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void aFileWithAnUnreadableRowImportsNothing() {
        assertThat(upload("Datum;Belopp;Text;Namn\nigår;200;x;y\n")).contains("added=0").contains("Row 2");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM bank_transaction").query(Long.class).single()).isZero();
    }

    @Test
    void onlyTheTreasurerImportsAndOnlyAnAdminDescribesTheBanksFormat() {
        graphQl(userToken(BOARD)).document("{ bankFormats { id } }").execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
        graphQl(userToken(TREASURER)).document("mutation { bankFormatDelete(id: \"x\") }").execute().errors().satisfy(errors -> assertThat(errors).isNotEmpty());
    }

    // Undoing a payment that came from the bank -------------------------------------------------------------------------

    private void undo(final String paymentId) {
        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }").variable("id", paymentId).execute().errors().verify();
    }

    private List<String> payments() {
        return jdbcClient.sql("SELECT id FROM payment ORDER BY pk").query(String.class).list();
    }

    private String match(final List<String> requests) {
        final String transaction = jdbcClient.sql("SELECT id FROM bank_transaction WHERE status = 'UNMATCHED'").query(String.class).single();

        graphQl(userToken(TREASURER)).document("mutation($id: ID!, $r: [ID!]!) { matchTransaction(id: $id, requestIds: $r) { status releasedAt } }")
                .variable("id", transaction).variable("r", requests).execute().errors().verify().path("matchTransaction.releasedAt").valueIsNull();
        return transaction;
    }

    private String transactionStatus() {
        return jdbcClient.sql("SELECT status FROM bank_transaction").query(String.class).single();
    }

    private void cleanUp() {
        graphQl(userToken(ADMIN)).document("mutation { runMaintenanceJob(name: \"BANK_CLEANUP\") { lastSucceeded } }").execute().errors().verify()
                .path("runMaintenanceJob.lastSucceeded").entity(Boolean.class).isEqualTo(true);
    }

    @Test
    void undoingAPaymentFromTheBankFreesItsTransactionWhichIsNotMatchedAgainUntilTheTreasurerDoes() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));
        final String file = "Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;" + referenceOf(request) + ";GRETA TEST\n";

        assertThat(upload(file)).contains("matched=1");
        undo(payments().getFirst());

        graphQl(userToken(TREASURER)).document("{ unmatchedTransactions { amount payer text status releasedAt } }").execute().errors().verify()
                .path("unmatchedTransactions[0].payer").entity(String.class).isEqualTo("GRETA TEST")
                .path("unmatchedTransactions[0].status").entity(String.class).isEqualTo("UNMATCHED")
                .path("unmatchedTransactions[0].releasedAt").hasValue();
        assertThat(jdbcClient.sql("SELECT status FROM payment_request").query(String.class).single()).isEqualTo("OPEN");
        assertThat(jdbcClient.sql("SELECT action FROM audit_entry WHERE action IN ('PAYMENT_UNDONE', 'TRANSACTION_RELEASED') ORDER BY pk").query(String.class).list())
                .containsExactly("PAYMENT_UNDONE", "TRANSACTION_RELEASED");
        assertThat(jdbcClient.sql("SELECT subject FROM audit_entry WHERE action = 'TRANSACTION_RELEASED'").query(String.class).single())
                .isEqualTo(jdbcClient.sql("SELECT id FROM bank_transaction").query(String.class).single());

        // The same file again: the transaction is known, so its reference does not match it once more
        assertThat(upload(file)).contains("added=0").contains("duplicates=1").contains("matched=0");
        assertThat(payments()).isEmpty();

        match(List.of(request));
        assertThat(transactionStatus()).isEqualTo("MATCHED");
        assertThat(jdbcClient.sql("SELECT status FROM membership").query(String.class).single()).isEqualTo("PAID");
    }

    @Test
    void aTransactionLinkedByHandToAPaymentIsFreedWithIt() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        record(request, 200);
        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;Medlemsavgift;GRETA TEST\n");
        match(List.of(request));
        assertThat(payments()).hasSize(1);
        assertThat(transactionStatus()).isEqualTo("MATCHED");

        undo(payments().getFirst());
        assertThat(transactionStatus()).isEqualTo("UNMATCHED");
    }

    @Test
    void aTransactionThatPaysForTwoRequestsIsFreedWithTheLastOfThem() {
        final String first = requestPayment(createFee("STANDARD", YEAR, 200));
        final String second = requestPayment(createFee("STANDARD", YEAR + 1, 210));

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;410,00;Två år;GRETA TEST\n");
        match(List.of(first, second));

        final List<String> both = payments();

        undo(both.getFirst());
        assertThat(transactionStatus()).isEqualTo("MATCHED");
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM audit_entry WHERE action = 'TRANSACTION_RELEASED'").query(Long.class).single()).isZero();
        undo(both.getLast());
        assertThat(transactionStatus()).isEqualTo("UNMATCHED");
    }

    @Test
    void bothPaymentsOfATransactionUndoneAtTheSameTimeStillFreeIt() throws Exception {
        final List<String> requests = List.of(requestPayment(createFee("STANDARD", YEAR, 200)), requestPayment(createFee("STANDARD", YEAR + 1, 210)));

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;410,00;Två år;GRETA TEST\n");
        for (int round = 0; round < 10; round++) {
            match(requests);
            try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                for (final var done : pool.invokeAll(payments().stream().map(id -> java.util.concurrent.Executors.callable(() -> undo(id))).toList())) {
                    done.get();
                }
            }
            assertThat(payments()).isEmpty();
            assertThat(transactionStatus()).as("round " + round).isEqualTo("UNMATCHED");
        }
    }

    @Test
    void aPaymentThatWasRefundedKeepsItsTransaction() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;" + referenceOf(request) + ";GRETA TEST\n");
        graphQl(userToken(TREASURER)).document("mutation($i: RefundInput!) { recordRefund(input: $i) { id } }")
                .variable("i", Map.of("requestId", request, "refundedOn", YEAR + "-07-01", "amount", 50, "membershipIds", List.of(), "note", "x")).execute().errors().verify();

        graphQl(userToken(TREASURER)).document("mutation($id: ID!) { undoPayment(id: $id) }").variable("id", payments().getFirst()).execute().errors()
                .satisfy(errors -> assertThat(errors).hasSize(1));
        assertThat(transactionStatus()).isEqualTo("MATCHED");
    }

    @Test
    void aFreedTransactionIsKeptForNinetyDaysFromWhenItWasFreedAndNotFromTheImport() {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;" + referenceOf(request) + ";GRETA TEST\n");
        jdbcClient.sql("UPDATE bank_transaction SET imported_at = imported_at - INTERVAL 200 DAY").update();
        undo(payments().getFirst());
        cleanUp();
        assertThat(transactionStatus()).isEqualTo("UNMATCHED");

        jdbcClient.sql("UPDATE bank_transaction SET released_at = released_at - INTERVAL 89 DAY").update();
        cleanUp();
        assertThat(transactionStatus()).isEqualTo("UNMATCHED");

        jdbcClient.sql("UPDATE bank_transaction SET released_at = released_at - INTERVAL 2 DAY").update();
        cleanUp();
        assertThat(jdbcClient.sql("SELECT COUNT(*) FROM bank_transaction").query(Long.class).single()).isZero();
    }

    @Test
    void theMigrationFreesOnlyTheTransactionsThatAnEarlierUndoLeftMatchedToNothing() throws Exception {
        final String request = requestPayment(createFee("STANDARD", YEAR, 200));

        upload("Datum;Belopp;Text;Namn\n" + YEAR + "-06-02;200,00;" + referenceOf(request) + ";Betald\n" + YEAR + "-06-03;99,00;x;Strandad\n"
                + YEAR + "-06-04;98,00;y;Avfärdad\n" + YEAR + "-06-05;97,00;z;Omatchad\n");
        jdbcClient.sql("UPDATE bank_transaction SET status = 'MATCHED' WHERE payer = 'Strandad'").update();
        jdbcClient.sql("UPDATE bank_transaction SET status = 'DISMISSED' WHERE payer = 'Avfärdad'").update();

        try (var file = getClass().getResourceAsStream("/db/migration/V1_18__released_transactions.sql")) {
            final String script = new String(java.util.Objects.requireNonNull(file).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            jdbcClient.sql(script.substring(script.indexOf("UPDATE bank_transaction"), script.lastIndexOf(';'))).update();
        }

        assertThat(jdbcClient.sql("SELECT CONCAT(payer, ' ', status, IF(released_at IS NULL, '', ' released')) FROM bank_transaction ORDER BY pk").query(String.class).list())
                .containsExactly("Betald MATCHED", "Strandad UNMATCHED released", "Avfärdad DISMISSED", "Omatchad UNMATCHED");
    }
}
