package com.openjiuwen.swarm.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelLifecycleListener;
import com.openjiuwen.swarm.gateway.lifecycle.ChannelSessionEvent;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Assumptions;

@Tag("integration")
class GatewayServerIT {
    @Test
    void authenticatesTuiSessionForwardsRequestsAndRoutesResponses() throws Exception {
        int port = freePort();
        GatewayServerConfig config = new GatewayServerConfig();
        config.setHost("127.0.0.1");
        config.setPort(port);
        RouteConfig route = new RouteConfig("/cli", "tui");
        route.getForwardMethods().add("chat.send");
        config.getRoutes().put("/cli", route);
        GatewayServer server = new GatewayServer(config, new RobotMessageRouter());
        AtomicReference<Message> inbound = new AtomicReference<>();
        AtomicInteger disconnects = new AtomicInteger();
        ChannelLifecycleListener authentication = (event, context) -> {
            if (event == ChannelSessionEvent.DISCONNECTED) {
                disconnects.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            }
            if (!"good-token".equals(context.header("x-token"))) {
                return CompletableFuture.failedFuture(new SecurityException("invalid token"));
            }
            context.authenticateAs("alice");
            return CompletableFuture.completedFuture(null);
        };
        server.addLifecycleListener(authentication);
        server.onMessage(inbound::set);
        server.start().join();

        HttpClient http = HttpClient.newHttpClient();
        RecordingListener valid = new RecordingListener();
        WebSocket socket = http.newWebSocketBuilder().header("x-token", "good-token")
                .header("X-User-Id", "untrusted-user")
                .buildAsync(URI.create("ws://127.0.0.1:" + port + "/cli"), valid).join();
        try {
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(valid.frames()).anyMatch(frame -> frame.contains("connection.ack")));
            socket.sendText("{\"type\":\"req\",\"id\":\"r1\",\"method\":\"chat.send\","
                    + "\"params\":{\"session_id\":\"s1\",\"content\":\"hello\"}}", true).join();
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> inbound.get() != null);
            assertThat(inbound.get().getUserId()).isEqualTo("alice");
            assertThat(inbound.get().getSessionId()).isEqualTo("s1");

            Message response = new Message();
            response.setId("r1");
            response.setType("res");
            response.setChannelId("tui");
            response.setSessionId("s1");
            response.setOk(true);
            response.setPayload(Map.of("content", "answer"));
            server.send(response).join();
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(() -> assertThat(valid.frames()).anyMatch(frame -> frame.contains("answer")));

            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").join();
            assertThat(valid.closed().get(5, TimeUnit.SECONDS)).isEqualTo(WebSocket.NORMAL_CLOSURE);

            RecordingListener invalid = new RecordingListener();
            WebSocket denied = http.newWebSocketBuilder().header("x-token", "bad-token")
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/cli"), invalid).join();
            assertThat(invalid.closed().get(5, TimeUnit.SECONDS)).isEqualTo(1008);
            denied.abort();
            assertThat(disconnects).hasValueGreaterThanOrEqualTo(1);
        } finally {
            server.removeLifecycleListener(authentication);
            server.stop().join();
        }
    }

    private static int freePort() throws IOException {
        try {
            try (ServerSocket socket = new ServerSocket(0)) {
                return socket.getLocalPort();
            }
        } catch (SocketException ex) {
            Assumptions.assumeTrue(false,
                    "Loopback sockets are unavailable in this execution environment: " + ex.getMessage());
            return 0;
        }
    }

    private static final class RecordingListener implements WebSocket.Listener {
        private final List<String> frames = new CopyOnWriteArrayList<>();
        private final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();

        @Override public void onOpen(WebSocket webSocket) { webSocket.request(1); }
        @Override public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            synchronized (partial) {
                partial.append(data);
                if (last) {
                    frames.add(partial.toString());
                    partial.setLength(0);
                }
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }
        @Override public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            closed.complete(statusCode);
            return CompletableFuture.completedFuture(null);
        }
        @Override public void onError(WebSocket webSocket, Throwable error) {
            closed.completeExceptionally(error);
        }
        List<String> frames() { return List.copyOf(frames); }
        CompletableFuture<Integer> closed() { return closed; }
    }
}
