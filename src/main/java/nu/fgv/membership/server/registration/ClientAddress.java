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

import jakarta.servlet.http.HttpServletRequest;
import nu.fgv.membership.server.config.MembershipProperties;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Optional;

/**
 * The visitor's address, for the limits on the public endpoints and for Turnstile. The web names it in
 * {@value #CLIENT_IP_HEADER} together with the secret it shares with the API in {@value #CLIENT_IP_SECRET_HEADER}; a
 * named address without the right secret is ignored, because the API's hostname is public and its callers could
 * otherwise pick their own. Without one the caller's own address is used. As Spexgram does.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class ClientAddress {

    public static final String CLIENT_IP_HEADER = "X-Client-IP";
    public static final String CLIENT_IP_SECRET_HEADER = "X-Client-IP-Secret";

    private final byte @Nullable [] secret;

    public ClientAddress(final @Nullable MembershipProperties properties) {
        this.secret = Optional.ofNullable(properties).map(MembershipProperties::security)
                .map(MembershipProperties.Security::clientIpSecret)
                .filter(StringUtils::hasText)
                .map(value -> value.getBytes(StandardCharsets.UTF_8))
                .orElse(null);
    }

    /**
     * @return the address the web named with the shared secret, else the caller's own
     */
    public String of(final HttpServletRequest request) {
        final String named = request.getHeader(CLIENT_IP_HEADER);

        return StringUtils.hasText(named) && fromWeb(request.getHeader(CLIENT_IP_SECRET_HEADER)) ? named.strip() : request.getRemoteAddr();
    }

    private boolean fromWeb(final @Nullable String given) {
        return secret != null && given != null && MessageDigest.isEqual(secret, given.getBytes(StandardCharsets.UTF_8));
    }
}
