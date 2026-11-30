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
package nu.fgv.membership.server.approval;

import nu.fgv.membership.server.account.AccountRuleService;
import nu.fgv.membership.server.membership.MembershipStartedToCount;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Gives waiting accounts their access once a membership that counts has been committed, so that Keycloak is never told
 * about a payment that was rolled back.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class MembershipCountedListener {

    private final ApprovalService approvals;
    private final AccountRuleService accounts;

    public MembershipCountedListener(final ApprovalService approvals, final AccountRuleService accounts) {
        this.approvals = approvals;
        this.accounts = accounts;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onCounted(final MembershipStartedToCount event) {
        approvals.membershipCounted(event.membershipId());
        // An account disabled for not paying opens again as soon as it is paid for (spec 5.14)
        accounts.enablePaid();
    }
}
