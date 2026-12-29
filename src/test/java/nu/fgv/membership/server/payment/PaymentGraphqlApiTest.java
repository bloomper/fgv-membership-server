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

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PaymentGraphqlApiTest {

    private final SwishLinks swish = mock(SwishLinks.class);
    private final PaymentGraphqlApi api = new PaymentGraphqlApi(mock(PaymentService.class), mock(FeeService.class),
            mock(nu.fgv.membership.server.membership.MembershipRepository.class), swish, mock(nu.fgv.membership.server.board.AuditService.class));

    private static PaymentView view(final PaymentStatus status, final int amount, final int paid) {
        return new PaymentView("r1", "FGV27K7QX", amount, status, Instant.EPOCH, null, null, null, null, List.of(), null, null, paid,
                null, false, false, null, null, 0);
    }

    @Test
    void aPartlyPaidRequestAsksSwishForWhatIsLeft() {
        when(swish.link(150, "FGV27K7QX")).thenReturn("swish://left");
        when(swish.qr(150, "FGV27K7QX")).thenReturn("data:left");

        assertThat(api.swishLink(view(PaymentStatus.OPEN, 400, 250))).isEqualTo("swish://left");
        assertThat(api.qr(view(PaymentStatus.REPORTED, 400, 250))).isEqualTo("data:left");
    }

    @Test
    void aRequestWithNothingLeftOrNotPayableHasNoLink() {
        assertThat(api.swishLink(view(PaymentStatus.OPEN, 400, 400))).isNull();
        assertThat(api.qr(view(PaymentStatus.MATCHED, 400, 400))).isNull();
        assertThat(api.swishLink(view(PaymentStatus.CANCELLED, 400, 0))).isNull();
        verify(swish, never()).link(anyInt(), anyString());
        verify(swish, never()).qr(anyInt(), anyString());
    }
}
