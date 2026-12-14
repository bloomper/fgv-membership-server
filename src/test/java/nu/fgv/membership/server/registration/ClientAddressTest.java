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

package nu.fgv.membership.server.registration;

import nu.fgv.membership.server.config.MembershipProperties;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;

import static nu.fgv.membership.server.registration.ClientAddress.CLIENT_IP_HEADER;
import static nu.fgv.membership.server.registration.ClientAddress.CLIENT_IP_SECRET_HEADER;
import static org.assertj.core.api.Assertions.assertThat;

class ClientAddressTest {

    private static ClientAddress withSecret(final String secret) {
        return new ClientAddress(new MembershipProperties("https://medlem.example", null, null, null, null, List.of(),
                new MembershipProperties.Security(List.of("fgv-membership"), secret)));
    }

    private static MockHttpServletRequest request(final String named, final String secret) {
        final MockHttpServletRequest request = new MockHttpServletRequest();

        request.setRemoteAddr("198.51.100.9");
        if (named != null) {
            request.addHeader(CLIENT_IP_HEADER, named);
        }
        if (secret != null) {
            request.addHeader(CLIENT_IP_SECRET_HEADER, secret);
        }
        return request;
    }

    @Test
    void theAddressTheWebNamesWithTheSecretIsUsed() {
        assertThat(withSecret("s3cret").of(request(" 203.0.113.7 ", "s3cret"))).isEqualTo("203.0.113.7");
    }

    @Test
    void aNamedAddressWithoutTheRightSecretIsIgnored() {
        assertThat(withSecret("s3cret").of(request("203.0.113.7", "guess"))).isEqualTo("198.51.100.9");
        assertThat(withSecret("s3cret").of(request("203.0.113.7", null))).isEqualTo("198.51.100.9");
    }

    @Test
    void withoutASecretConfiguredNoNamedAddressIsTrusted() {
        assertThat(withSecret("").of(request("203.0.113.7", ""))).isEqualTo("198.51.100.9");
        assertThat(withSecret(null).of(request("203.0.113.7", ""))).isEqualTo("198.51.100.9");
        assertThat(new ClientAddress(null).of(request("203.0.113.7", "x"))).isEqualTo("198.51.100.9");
    }
}
