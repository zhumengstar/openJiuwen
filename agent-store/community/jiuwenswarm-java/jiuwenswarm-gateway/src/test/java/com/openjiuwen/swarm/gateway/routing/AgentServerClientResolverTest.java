package com.openjiuwen.swarm.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class AgentServerClientResolverTest {
    @Test
    void resolvesWebsocketDefaultsAndNumericStrings() {
        assertThat(AgentServerClientResolver.resolve(Map.of())).isInstanceOf(WebSocketAgentServerClient.class);
        assertThat(AgentServerClientResolver.resolve(Map.of(
                "type", " WebSocket ", "connect_timeout_s", "2.5", "request_timeout_s", 9)))
                .isInstanceOf(WebSocketAgentServerClient.class);
    }

    @Test
    void resolvesServiceProviderAndRejectsUnavailableType() {
        AgentServerClient client = AgentServerClientResolver.resolve(Map.of("type", "test-provider", "marker", 7));
        assertThat(client).isInstanceOf(TestClient.class);
        assertThat(((TestClient) client).marker).isEqualTo(7);
        assertThatThrownBy(() -> AgentServerClientResolver.resolve(Map.of("type", "missing")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("provider module");
    }

    public static final class TestProvider implements AgentServerClientProvider {
        @Override public String getType() { return "test-provider"; }
        @Override public AgentServerClient create(Map<String, Object> config) {
            return new TestClient(((Number) config.get("marker")).intValue());
        }
    }

    private static final class TestClient implements AgentServerClient {
        private final int marker;
        private TestClient(int marker) { this.marker = marker; }
        @Override public CompletableFuture<Void> connect(String uri) { return CompletableFuture.completedFuture(null); }
        @Override public CompletableFuture<Void> disconnect() { return CompletableFuture.completedFuture(null); }
        @Override public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) { }
        @Override public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
            return CompletableFuture.completedFuture(null);
        }
        @Override public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) { return Stream.empty(); }
        @Override public void setServerPushHandler(
                Function<Map<String, Object>, CompletableFuture<Void>> handler) { }
    }
}
