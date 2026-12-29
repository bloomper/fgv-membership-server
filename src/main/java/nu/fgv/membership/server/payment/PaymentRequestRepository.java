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

package nu.fgv.membership.server.payment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * @author Anders Jacobsson
 * @since 1.0
 */
public interface PaymentRequestRepository extends JpaRepository<PaymentRequest, Long> {

    Optional<PaymentRequest> findById(String id);

    /**
     * The request with its row locked until the transaction ends, for changing it: two payments recorded at once (two
     * treasurers, or a double click) wait for each other instead of both seeing it unpaid.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from PaymentRequest r where r.id = :id")
    Optional<PaymentRequest> findLockedById(@org.springframework.data.repository.query.Param("id") String id);

    /**
     * As {@link #findLockedById}, by its primary key.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from PaymentRequest r where r.pk = :pk")
    Optional<PaymentRequest> findLockedByPk(@org.springframework.data.repository.query.Param("pk") Long pk);

    /**
     * As {@link #findLockedById}, by one of its payments.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from PaymentRequest r where r.pk = (select p.requestPk from Payment p where p.id = :paymentId)")
    Optional<PaymentRequest> findLockedByPaymentId(@org.springframework.data.repository.query.Param("paymentId") String paymentId);

    /**
     * As {@link #findLockedById}, by the reference in a bank transaction.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select r from PaymentRequest r where r.reference = :reference")
    Optional<PaymentRequest> findLockedByReference(@org.springframework.data.repository.query.Param("reference") String reference);

    boolean existsByReference(String reference);

    List<PaymentRequest> findBySpexareIdOrderByCreatedAtDesc(String spexareId);

    List<PaymentRequest> findByAccountIdOrderByCreatedAtDesc(String accountId);

    /**
     * The latest request that another application made with its own key.
     */
    Optional<PaymentRequest> findFirstByExternalSourceAndExternalReferenceOrderByCreatedAtDesc(String externalSource, String externalReference);

    /**
     * @return whether a membership is on a request that can still be paid
     */
    @org.springframework.data.jpa.repository.Query("""
            select count(r) > 0 from PaymentRequest r join r.memberships m
            where key(m) = :membershipId and r.status in (nu.fgv.membership.server.payment.PaymentStatus.OPEN, nu.fgv.membership.server.payment.PaymentStatus.REPORTED)""")
    boolean isOnOpenRequest(@org.springframework.data.repository.query.Param("membershipId") String membershipId);

    /**
     * @return the requests that can still be paid and have the membership on them, by id
     */
    @org.springframework.data.jpa.repository.Query("""
            select r.id from PaymentRequest r join r.memberships m
            where key(m) = :membershipId and r.status in (nu.fgv.membership.server.payment.PaymentStatus.OPEN, nu.fgv.membership.server.payment.PaymentStatus.REPORTED)
            order by r.pk""")
    List<String> findPayableIdsOn(@org.springframework.data.repository.query.Param("membershipId") String membershipId);

    /**
     * @param requestPk the request that is left out
     * @return whether another request that is paid, and was not refunded for it, pays for the membership too
     */
    @org.springframework.data.jpa.repository.Query("""
            select count(r) > 0 from PaymentRequest r join r.memberships m
            where key(m) = :membershipId and r.pk <> :requestPk and r.status = nu.fgv.membership.server.payment.PaymentStatus.MATCHED
              and not exists (select f from Refund f join f.endedMembershipIds e where f.requestPk = r.pk and e = :membershipId)""")
    boolean isPaidByAnother(@org.springframework.data.repository.query.Param("membershipId") String membershipId,
                            @org.springframework.data.repository.query.Param("requestPk") Long requestPk);

    List<PaymentRequest> findByStatusInOrderByCreatedAtAsc(java.util.Collection<PaymentStatus> statuses);

    List<PaymentRequest> findByStatusAndReminderSentAtIsNullAndCreatedAtBefore(PaymentStatus status, Instant before);
}
