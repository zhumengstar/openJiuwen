/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.channel_manager.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;

import org.eclipse.jetty.websocket.api.Session;
import org.eclipse.jetty.websocket.client.WebSocketClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Regression test for the media.persist upload path: a base64 image payload
 * easily exceeds Jetty's 64KB default text-frame limit, which used to close
 * the socket with 1009 before {@code media.persist} reached its handler.
 */
class WebChannelLargeTextFrameTest {
    private WebChannel channel;
    private WebSocketClient client;
    private Session session;
    private final LinkedBlockingQueue<String> responseFrames = new LinkedBlockingQueue<>();
    private final Session.Listener listener = new FrameCollector(responseFrames);

    @BeforeEach
    void startChannelAndClient() throws Exception {
        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        config.setPort(0);
        channel = new WebChannel(config, new RobotMessageRouter());
        channel.registerMethod("test.echo", (socket, requestId, params, sessionId) ->
                channel.sendResponse(socket, requestId, true,
                        Map.of("payloadLength", String.valueOf(params).length()), null, null));
        channel.start().join();
        assertThat(channel.boundPort()).isPositive();

        client = new WebSocketClient();
        client.start();
        session = client.connect(listener, URI.create("ws://127.0.0.1:" + channel.boundPort() + "/ws"))
                .get(10, TimeUnit.SECONDS);
        assertThat(session.isOpen()).isTrue();
    }

    @AfterEach
    void stopChannelAndClient() throws Exception {
        if (session != null && session.isOpen()) {
            session.close();
        }
        if (client != null) {
            client.stop();
        }
        if (channel != null) {
            channel.stop().join();
        }
    }

    @Test
    @Timeout(30)
    void textFrameBeyondTheLegacyLimitIsAcceptedAndConnectionStaysUsable() throws Exception {
        // One byte beyond the Jetty default limit that produced the 1009 close.
        String padding = "x".repeat(66_340);
        String request = Json.stringify(Map.of(
                "type", "req", "id", "big-1", "method", "test.echo", "params", Map.of("padding", padding)));
        assertThat(request.length()).isGreaterThan(65_536);

        session.sendText(request, org.eclipse.jetty.websocket.api.Callback.NOOP);

        String response = responseFrames.poll(10, TimeUnit.SECONDS);
        assertThat(response).isNotNull();
        assertThat(response).contains("\"id\":\"big-1\"").contains("payloadLength");

        // The connection must remain usable for follow-up requests on the same socket.
        session.sendText(Json.stringify(Map.of(
                "type", "req", "id", "small-1", "method", "test.echo", "params", Map.of("padding", "y"))),
                org.eclipse.jetty.websocket.api.Callback.NOOP);
        String followUp = responseFrames.poll(10, TimeUnit.SECONDS);
        assertThat(followUp).contains("\"id\":\"small-1\"");
        assertThat(session.isOpen()).isTrue();
    }

    /** Jetty resolves listener methods reflectively, so the holder class must be public. */
    public static final class FrameCollector implements Session.Listener {
        private final LinkedBlockingQueue<String> frames;
        private volatile Session connected;

        public FrameCollector(LinkedBlockingQueue<String> frames) {
            this.frames = frames;
        }

        @Override
        public void onWebSocketOpen(Session session) {
            connected = session;
            // Jetty 12 flow control: every delivered frame consumes one demand.
            demand();
        }

        @Override
        public void onWebSocketText(String message) {
            frames.add(message);
            demand();
        }

        private void demand() {
            if (connected != null) {
                connected.demand();
            }
        }
    }
}
