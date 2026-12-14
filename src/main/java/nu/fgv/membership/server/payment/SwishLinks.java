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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * Swish with the number, the amount and the reference filled in, and locked: a link that opens the app on a phone, and a
 * QR code from Swish's pre-filled QR code API for a computer. Swish never tells FGV that someone paid; the reference
 * is what lets the treasurer match the payment afterwards.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class SwishLinks {

    /**
     * QR codes made already, by Swish number, amount and reference: a personal link opened again, or by many after a
     * reminder, does not ask Swish again. A code never changes for the same three, so a day is only to free memory; a
     * code is some ten kilobytes.
     */
    static final Duration QR_KEPT = Duration.ofDays(1);
    static final int QR_MAX = 500;

    private final RestClient client;
    private final PaymentSettings properties;
    private final Cache<String, String> qrCodes = Caffeine.newBuilder().expireAfterWrite(QR_KEPT).maximumSize(QR_MAX).build();

    public SwishLinks(@Qualifier("plainRestClient") final RestClient client, final PaymentSettings properties) {
        this.client = client;
        this.properties = properties;
    }

    /**
     * @return {@code swish://payment?data=...}, or null when no Swish number is set
     */
    public String link(final int amount, final String reference) {
        if (properties.swishNumber() == null || properties.swishNumber().isBlank()) {
            return null;
        }

        final String json = "{\"version\":1,\"payee\":{\"value\":\"%s\",\"editable\":false},\"amount\":{\"value\":%d,\"editable\":false},\"message\":{\"value\":\"%s\",\"editable\":false}}"
                .formatted(digits(properties.swishNumber()), amount, reference);

        return "swish://payment?data=" + URLEncoder.encode(json, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * @return the QR code as a {@code data:image/png;base64,...} URI, or null when there is no Swish number or Swish
     * cannot be reached; the page then shows the text and the link only
     */
    public String qr(final int amount, final String reference) {
        if (properties.swishNumber() == null || properties.swishNumber().isBlank()) {
            return null;
        }

        final String number = digits(properties.swishNumber());
        final String key = number + "|" + amount + "|" + reference;
        final String known = qrCodes.getIfPresent(key);

        if (known != null) {
            return known;
        }
        try {
            final byte[] png = client.post().uri(properties.qrUrl()).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("format", "png", "size", 300, "transparent", false,
                            "payee", Map.of("value", number, "editable", false),
                            "amount", Map.of("value", amount, "editable", false),
                            "message", Map.of("value", reference, "editable", false)))
                    .retrieve().body(byte[].class);

            if (png == null) {
                return null;
            }

            final String qr = "data:image/png;base64," + Base64.getEncoder().encodeToString(png);

            // Kept only when Swish answered: the next page view tries again after a failure
            qrCodes.put(key, qr);
            return qr;
        } catch (final RuntimeException e) {
            return null;
        }
    }

    private static String digits(final String number) {
        return number.replaceAll("\\D", "");
    }
}
