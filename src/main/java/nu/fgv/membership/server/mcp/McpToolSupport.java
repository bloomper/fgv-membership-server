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
package nu.fgv.membership.server.mcp;

import nu.fgv.membership.server.util.security.MembershipRole;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Function;

/**
 * Shared by the MCP tools: who calls, the role a tool needs, and refusals as readable messages.
 *
 * <p>The GraphQL API checks roles on its controllers, which the tools don't go through, so each tool names the role it
 * needs here; no tool needs more than {@code BOARD}.</p>
 *
 * @author Anders Jacobsson
 * @since 1.0
 */
@Component
public class McpToolSupport {

    /**
     * Runs a tool for the caller, who must hold the role. A refusal becomes a tool error such as
     * "FORBIDDEN: This needs the role BOARD".
     *
     * @param body given the caller's user id (the token's subject)
     */
    <T> T call(final MembershipRole role, final Function<String, T> body) {
        final Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (!(authentication instanceof JwtAuthenticationToken token) || !holds(token, role)) {
            throw new McpToolRefusal("FORBIDDEN: This needs the role %s on Medlemskap".formatted(role.name()), null);
        }
        try {
            return body.apply(token.getToken().getSubject());
        } catch (final AccessDeniedException e) {
            throw new McpToolRefusal("FORBIDDEN: " + e.getMessage(), e);
        } catch (final IllegalArgumentException e) {
            throw new McpToolRefusal("BAD_REQUEST: " + e.getMessage(), e);
        }
    }

    private static boolean holds(final Authentication authentication, final MembershipRole role) {
        return authentication.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch(role.authority()::equals);
    }

    static final class McpToolRefusal extends RuntimeException {

        McpToolRefusal(final String message, final Throwable cause) {
            super(message, cause);
        }
    }

    public record ListResult<T>(List<T> items) {
    }
}
