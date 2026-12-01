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
package nu.fgv.membership.server;

import org.junit.jupiter.api.Test;
import org.springframework.boot.json.JacksonJsonParser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MCP server: only {@code fgv-membership-mcp} tokens with its audience, only tools that read, the caller's own data
 * for members and numbers only for the board.
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
class McpIntegrationTest extends AbstractIntegrationTest {

    private static final List<String> TOOLS = List.of("get_my_membership", "get_payee", "list_fee_levels", "get_my_application",
            "get_member_trend", "count_waiting_applications");
    private static final JacksonJsonParser JSON = new JacksonJsonParser();

    private final AtomicInteger requestId = new AtomicInteger();

    private HttpStatus status(final String authorization) {
        return HttpStatus.valueOf(http().post().uri(MCP_PATH)
                .headers(headers -> {
                    if (authorization != null) {
                        headers.set(HttpHeaders.AUTHORIZATION, authorization);
                    }
                })
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .bodyValue(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"))
                .exchange()
                .returnResult(String.class)
                .getStatus()
                .value());
    }

    private Map<String, Object> rpc(final String authorization, final String method, final Map<String, Object> params) {
        final String body = http().post().uri(MCP_PATH)
                .header(HttpHeaders.AUTHORIZATION, authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .bodyValue(Map.of("jsonrpc", "2.0", "id", requestId.incrementAndGet(), "method", method, "params", params))
                .exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody();

        return JSON.parseMap(body);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> result(final String user, final String tool) {
        return (Map<String, Object>) rpc(mcpToken(user), "tools/call", Map.of("name", tool, "arguments", Map.of())).get("result");
    }

    @SuppressWarnings("unchecked")
    private String text(final Map<String, Object> result) {
        return String.valueOf(((List<Map<String, Object>>) result.get("content")).getFirst().get("text"));
    }

    private String ok(final String user, final String tool) {
        final Map<String, Object> result = result(user, tool);

        assertThat(result.get("isError")).as(tool + ": " + result).isNotEqualTo(true);
        return text(result);
    }

    private String refused(final String user, final String tool) {
        final Map<String, Object> result = result(user, tool);

        assertThat(result.get("isError")).as(tool + ": " + result).isEqualTo(true);
        return text(result);
    }

    @Test
    void onlyTheMcpClientsTokensWithItsAudienceAreAccepted() {
        assertThat(status(null)).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(userToken(MEMBER))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(publicClientToken(MEMBER, UNBOUND_MCP_CLIENT_ID))).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(status(mcpToken(MEMBER))).isEqualTo(HttpStatus.OK);
        // An MCP client's token opens nothing else
        http().post().uri("/api/graphql").header(HttpHeaders.AUTHORIZATION, mcpToken(MEMBER))
                .contentType(MediaType.APPLICATION_JSON).bodyValue(Map.of("query", "{ payee { name } }"))
                .exchange().expectStatus().isUnauthorized();
        // MCP clients find the authorization server without a token
        http().get().uri("/.well-known/oauth-protected-resource" + MCP_PATH).exchange().expectStatus().isOk();
    }

    @Test
    @SuppressWarnings("unchecked")
    void theToolsOnlyRead() {
        final List<String> names = new ArrayList<>();

        for (final Object item : (List<Object>) ((Map<String, Object>) rpc(mcpToken(MEMBER), "tools/list", Map.of()).get("result")).get("tools")) {
            final Map<String, Object> tool = (Map<String, Object>) item;
            final Map<String, Object> annotations = (Map<String, Object>) tool.get("annotations");

            names.add(String.valueOf(tool.get("name")));
            assertThat(annotations.get("readOnlyHint")).as(String.valueOf(tool.get("name"))).isEqualTo(true);
            assertThat(annotations.get("destructiveHint")).as(String.valueOf(tool.get("name"))).isEqualTo(false);
        }
        assertThat(names).containsExactlyInAnyOrderElementsOf(TOOLS);
    }

    @Test
    void aMemberReadsTheirOwnMembershipAndHowToPay() {
        spexregister("medlemskapSpexareForUser", "{\"medlemskapSpexareForUser\":" + person(SPEXARE_ID, "Greta", "Test", MEMBER) + "}");

        assertThat(ok(MEMBER, "get_my_membership")).contains("\"linked\":true", "\"memberships\"", "\"requests\"");
        assertThat(ok(MEMBER, "get_payee")).contains("123 456 78 90");
        assertThat(ok(MEMBER, "list_fee_levels")).contains("\"items\"");
        ok(MEMBER, "get_my_application");
    }

    @Test
    void theBoardsNumbersAreForTheBoardOnly() {
        assertThat(refused(MEMBER, "get_member_trend")).contains("FORBIDDEN");
        assertThat(refused(MEMBER, "count_waiting_applications")).contains("FORBIDDEN");

        assertThat(ok(BOARD, "get_member_trend")).contains("\"items\"");
        assertThat(ok(BOARD, "count_waiting_applications")).contains("\"count\":0");
        // ADMIN includes BOARD, also for a user who was given ADMIN alone
        assertThat(ok(ADMIN, "count_waiting_applications")).contains("\"count\":0");
    }
}
