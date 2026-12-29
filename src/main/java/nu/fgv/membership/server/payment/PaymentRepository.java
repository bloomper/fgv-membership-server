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

/**
 * @author Anders Jacobsson
 * @since 1.0
 */
public interface PaymentRepository extends JpaRepository<Payment, Long> {

    java.util.List<Payment> findByRequestPk(Long requestPk);

    java.util.Optional<Payment> findById(String id);

    /**
     * @return the bank transaction a payment came from or was linked to, by its primary key
     */
    @org.springframework.data.jpa.repository.Query("select p.transactionPk from Payment p where p.id = :id")
    java.util.Optional<Long> findTransactionPkById(@org.springframework.data.repository.query.Param("id") String id);

    boolean existsByTransactionPk(Long transactionPk);

    java.util.List<Payment> findByRecordedAtGreaterThanEqualAndRecordedAtLessThanOrderByRecordedAtDesc(java.time.Instant from, java.time.Instant before);
}
