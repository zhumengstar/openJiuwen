package com.openjiuwen.swarm.extensions.agentos.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class AgentOsAuthenticatorIT {
    @Test
    void verifiesBearerTokensAndMapsAllResponseClasses() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/auth/verify", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if ("Bearer valid".equals(authorization)) {
                respond(exchange, "{\"data\":{\"valid\":true,\"user_id\":\"u-1\","
                        + "\"username\":\"alice\",\"role\":\"developer\"}}");
            } else if ("Bearer denied".equals(authorization)) {
                respond(exchange, "{\"data\":{\"valid\":false,\"error\":\"denied\"}}");
            } else if ("Bearer invalid-shape".equals(authorization)) {
                respond(exchange, "{}");
            } else {
                respond(exchange, "not-json");
            }
        });
        server.start();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        try (AgentOsAuthenticator authenticator = new AgentOsAuthenticator(endpoint, 5)) {
            AuthResult valid = authenticator.authenticate(context("credentials", "Bearer valid")).join();
            assertThat(valid.success()).isTrue();
            assertThat(valid.userId()).isEqualTo("u-1");
            assertThat(valid.extensions()).containsEntry("username", "alice")
                    .containsEntry("auth_method", "token");
            assertThat(authenticator.authenticate(context("denied", null)).join().error()).isEqualTo("denied");
            assertThat(authenticator.authenticate(context("invalid-shape", null)).join().extensions())
                    .containsEntry("error_code", "INVALID_RESPONSE");
            assertThat(authenticator.authenticate(context("malformed", null)).join().success()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsMissingCredentialsAndUnavailableService() {
        try (AgentOsAuthenticator authenticator = new AgentOsAuthenticator("", 1)) {
            assertThat(authenticator.authenticate(new AuthContext("tui", Map.of(), Map.of(), "local")).join()
                    .extensions()).containsEntry("error_code", "UNSUPPORTED_CREDENTIAL");
            assertThat(authenticator.authenticate(context("  ", null)).join().extensions())
                    .containsEntry("error_code", "MISSING_TOKEN");
            assertThat(authenticator.authenticate(context("token", null)).join().extensions())
                    .containsEntry("error_code", "AUTH_SERVICE_UNAVAILABLE");
        }
    }

    private static AuthContext context(String credential, String authorization) {
        Map<String, String> headers = authorization == null ? Map.of() : Map.of("authorization", authorization);
        return new AuthContext("tui", Map.of("token", credential), headers, "127.0.0.1");
    }

    private static void respond(HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (var output = exchange.getResponseBody()) { output.write(bytes); }
    }
}
