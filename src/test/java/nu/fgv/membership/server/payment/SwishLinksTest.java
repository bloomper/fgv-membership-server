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
import org.springframework.web.client.RestClient;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class SwishLinksTest {

    private static SwishLinks links(final String number) {
        return new SwishLinks(RestClient.create(), PaymentSettings.fixed(new PaymentProperties(number, "", "FGV", "http://localhost:1/qr", Duration.ofDays(3), "FGV"), java.util.List.of()));
    }

    @Test
    void theLinkCarriesTheNumberTheAmountAndTheReferenceLocked() {
        final String link = links("123 456 78 90").link(200, "FGV27K7QX");
        final String data = URLDecoder.decode(link.substring("swish://payment?data=".length()), StandardCharsets.UTF_8);

        assertThat(link).startsWith("swish://payment?data=");
        assertThat(data).contains("\"value\":\"1234567890\"", "\"value\":200", "\"value\":\"FGV27K7QX\"");
        assertThat(data).contains("\"editable\":false");
    }

    @Test
    void withoutANumberThereIsNoLinkAndNoQrCode() {
        assertThat(links("").link(200, "FGV27K7QX")).isNull();
        assertThat(links(null).qr(200, "FGV27K7QX")).isNull();
    }

    @Test
    void aQrCodeThatCannotBeFetchedIsLeftOut() {
        assertThat(links("1234567890").qr(200, "FGV27K7QX")).isNull();
    }

    @Test
    void aQrCodeIsFetchedOnceForTheSameAmountAndReference() {
        final com.github.tomakehurst.wiremock.WireMockServer server = new com.github.tomakehurst.wiremock.WireMockServer(
                com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

        server.start();
        try {
            server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/qr")
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withBody(new byte[]{1, 2, 3})));

            final SwishLinks links = new SwishLinks(http11(), PaymentSettings.fixed(new PaymentProperties("1234567890", "", "FGV",
                    server.baseUrl() + "/qr", Duration.ofDays(3), "FGV"), java.util.List.of()));

            assertThat(links.qr(200, "FGV27K7QX")).isEqualTo("data:image/png;base64,AQID");
            assertThat(links.qr(200, "FGV27K7QX")).isEqualTo("data:image/png;base64,AQID");
            assertThat(server.getAllServeEvents()).hasSize(1);

            // Another amount is another code
            links.qr(150, "FGV27K7QX");
            assertThat(server.getAllServeEvents()).hasSize(2);
        } finally {
            server.stop();
        }
    }

    @Test
    void aFailureIsNotKept() {
        final com.github.tomakehurst.wiremock.WireMockServer server = new com.github.tomakehurst.wiremock.WireMockServer(
                com.github.tomakehurst.wiremock.core.WireMockConfiguration.options().bindAddress("127.0.0.1").dynamicPort());

        server.start();
        try {
            server.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post("/qr")
                    .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(503)));

            final SwishLinks links = new SwishLinks(http11(), PaymentSettings.fixed(new PaymentProperties("1234567890", "", "FGV",
                    server.baseUrl() + "/qr", Duration.ofDays(3), "FGV"), java.util.List.of()));

            assertThat(links.qr(200, "FGV27K7QX")).isNull();
            assertThat(links.qr(200, "FGV27K7QX")).isNull();
            assertThat(server.getAllServeEvents()).hasSize(2);
        } finally {
            server.stop();
        }
    }

    /** Plain HTTP/1.1: the JDK client's upgrade to HTTP/2 confuses WireMock. */
    private static RestClient http11() {
        return RestClient.builder().requestFactory(new org.springframework.http.client.SimpleClientHttpRequestFactory()).build();
    }
}
