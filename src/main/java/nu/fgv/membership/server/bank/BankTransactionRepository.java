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

package nu.fgv.membership.server.bank;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * @author Anders Jacobsson
 * @since 1.0
 */
public interface BankTransactionRepository extends JpaRepository<BankTransaction, Long> {

    Optional<BankTransaction> findById(String id);

    /**
     * The transaction with its row locked until the transaction ends, for matching or dismissing it: two treasurers at
     * once wait for each other, and the second finds it matched.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from BankTransaction t where t.id = :id")
    Optional<BankTransaction> findLockedById(@Param("id") String id);

    /**
     * As {@link #findLockedById}, by its primary key.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from BankTransaction t where t.pk = :pk")
    Optional<BankTransaction> findLockedByPk(@Param("pk") Long pk);

    boolean existsByFingerprint(String fingerprint);

    List<BankTransaction> findByStatusOrderByBookedOnAsc(TransactionStatus status);

    /**
     * @return the transactions that have been unmatched since before a time: since they were imported, or since the payment
     * they were matched to was undone
     */
    @Query("""
            select t from BankTransaction t
            where t.status = nu.fgv.membership.server.bank.TransactionStatus.UNMATCHED and coalesce(t.releasedAt, t.importedAt) < :before""")
    List<BankTransaction> findUnmatchedSinceBefore(@Param("before") Instant before);

    List<BankTransaction> findByStatusAndDismissedAtBefore(TransactionStatus status, Instant before);
}
