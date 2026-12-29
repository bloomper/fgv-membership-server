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
package nu.fgv.membership.server.maintenance;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.Year;
import java.time.ZoneId;
import java.util.List;

/**
 * Deletes, for good, the records that the product spec (7) keeps for seven years after the end of the year they belong to:
 * payment requests with their payments, refunds and the bank transactions behind them, and the changes to users' access.
 * The memberships themselves are kept forever.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Service
public class RetentionService {

    static final int YEARS = 7;
    private static final ZoneId ZONE = ZoneId.of("Europe/Stockholm");
    private static final int BATCH = 500;

    private final JdbcClient jdbc;
    private final Clock clock;

    public RetentionService(final JdbcClient jdbc, final Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * A request belongs to the last year that anything happened to it: it was made, reported, paid or refunded, or one of
     * its memberships is for that year. It goes as a whole or not at all, so that a payment is never left without its
     * request. A bank transaction goes when no payment of it is left.
     *
     * @return how many requests, bank transactions and access changes were deleted
     */
    @Transactional
    public int removeOld() {
        // What belongs to 2026 is kept through 2033 and goes from the first day of 2034
        final LocalDate firstKept = Year.now(clock.withZone(ZONE)).minusYears(YEARS).atDay(1);
        final Timestamp since = Timestamp.from(firstKept.atStartOfDay(ZONE).toInstant());
        final List<Long> requests = jdbc.sql("""
                        SELECT r.pk FROM payment_request r
                        WHERE r.created_at < :since AND (r.reported_at IS NULL OR r.reported_at < :since)
                          AND NOT EXISTS (SELECT 1 FROM payment p LEFT JOIN bank_transaction t ON t.pk = p.transaction_pk
                                          WHERE p.request_pk = r.pk AND (p.recorded_at >= :since OR p.paid_on >= :day OR t.imported_at >= :since OR t.booked_on >= :day))
                          AND NOT EXISTS (SELECT 1 FROM refund f WHERE f.request_pk = r.pk AND (f.recorded_at >= :since OR f.refunded_on >= :day))
                          AND NOT EXISTS (SELECT 1 FROM payment_request_membership prm JOIN membership m ON m.id = prm.membership_id
                                          WHERE prm.request_pk = r.pk AND m.membership_year >= :year)""")
                .param("since", since).param("day", firstKept).param("year", firstKept.getYear()).query(Long.class).list();

        for (int i = 0; i < requests.size(); i += BATCH) {
            final List<Long> batch = requests.subList(i, Math.min(requests.size(), i + BATCH));

            // Children before parents
            jdbc.sql("DELETE FROM refund_membership WHERE refund_pk IN (SELECT pk FROM refund WHERE request_pk IN (:pks))").param("pks", batch).update();
            for (final String table : List.of("refund", "payment", "personal_link", "payment_request_membership")) {
                jdbc.sql("DELETE FROM " + table + " WHERE request_pk IN (:pks)").param("pks", batch).update();
            }
            jdbc.sql("DELETE FROM payment_request WHERE pk IN (:pks)").param("pks", batch).update();
        }

        final int transactions = jdbc.sql("""
                        DELETE FROM bank_transaction WHERE status = 'MATCHED' AND booked_on < :day AND imported_at < :since
                          AND NOT EXISTS (SELECT 1 FROM payment p WHERE p.transaction_pk = bank_transaction.pk)""")
                .param("day", firstKept).param("since", since).update();
        final int accessChanges = jdbc.sql("DELETE FROM access_change WHERE at < :since").param("since", since).update();

        return requests.size() + transactions + accessChanges;
    }
}
