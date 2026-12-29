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

package nu.fgv.membership.server.membership;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

/**
 * @author Anders Jacobsson
 * @since 1.0
 */
public interface MembershipRepository extends JpaRepository<Membership, Long> {

    Optional<Membership> findBySpexareIdAndTypeAndYear(String spexareId, String type, int year);

    Optional<Membership> findById(String id);

    List<Membership> findBySpexareId(String spexareId);

    /**
     * The membership with its row locked until the transaction ends, for changing it.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Membership m where m.id = :id")
    Optional<Membership> findLockedById(@Param("id") String id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Membership m where m.spexareId = :spexareId")
    List<Membership> findLockedBySpexareId(@Param("spexareId") String spexareId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Membership m where m.accountId = :accountId")
    List<Membership> findLockedByAccountId(@Param("accountId") String accountId);

    Optional<Membership> findByAccountIdAndTypeAndYear(String accountId, String type, int year);

    List<Membership> findByAccountId(String accountId);

    /**
     * @return what a holder holds, a spexare or an account
     */
    default List<Membership> findByHolder(final Holder holder) {
        return holder.isSpexare() ? findBySpexareId(holder.spexareId()) : findByAccountId(holder.accountId());
    }

    /**
     * Locks what a holder holds until the transaction ends, so that two requests for the same holder at once (a double
     * click) wait for each other. Read first in the transaction: what is read after it is then as the other one left it.
     */
    default List<Membership> findLockedByHolder(final Holder holder) {
        return holder.isSpexare() ? findLockedBySpexareId(holder.spexareId()) : findLockedByAccountId(holder.accountId());
    }
}
