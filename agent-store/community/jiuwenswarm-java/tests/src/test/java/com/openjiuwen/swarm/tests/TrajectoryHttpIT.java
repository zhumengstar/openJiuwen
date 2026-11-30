/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.tests;

import com.openjiuwen.extensions.trajectory.OtlpSpanRecord;
import com.openjiuwen.swarm.common.session.FileSessionStore;
import com.openjiuwen.swarm.common.session.SessionCreateRequest;
import com.openjiuwen.swarm.common.session.SessionCreateResult;
import com.openjiuwen.swarm.common.trajectory.TrajectorySettings;
import com.openjiuwen.swarm.common.trajectory.TrajectoryStore;
import com.openjiuwen.swarm.gateway.channel_manager.RobotMessageRouter;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannel;
import com.openjiuwen.swarm.gateway.channel_manager.web.WebChannelConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test of the Gateway {@code /api/trajectory} HTTP contract served
 * by {@code WebUiHttpHandler} against a seeded per-session trajectory store.
 *
 * @since 0.2.5
 */
@Tag("integration")
class TrajectoryHttpIT {

    private static final String TRACE = "a".repeat(32);
    private static final String SPAN = "1".repeat(16);
    private static final String OTLP = "{\"resourceSpans\":[{\"scopeSpans\":[{\"spans\":[{"
            + "\"traceId\":\"" + TRACE + "\",\"spanId\":\"" + SPAN + "\","
            + "\"startTimeUnixNano\":\"1000\",\"endTimeUnixNano\":\"2000\","
            + "\"attributes\":[{\"key\":\"openjiuwen.inference.id\","
            + "\"value\":{\"stringValue\":\"inf-it\"}}]}]}]}]}";

    @TempDir
    Path temporaryDirectory;

    private WebChannel channel;
    private int httpPort;

    @AfterEach
    void closeChannel() {
        if (channel != null) {
            channel.stop().join();
        }
    }

    @Test
    void disabledPipelineAnswersTrajectoryDisabled() throws Exception {
        startChannel(null);
        HttpResponse<String> response = get("/api/trajectory/sessions/any/subjects");
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.body()).contains("TRAJECTORY_DISABLED");
    }

    @Test
    void servesTrajectoryContractFromSharedStore() throws Exception {
        TrajectorySettings settings = enabledSettings();
        String sessionId = startChannel(settings);

        Path dbRoot = Path.of(settings.dbPath());
        try (TrajectoryStore store = TrajectoryStore.open(sessionId, dbRoot)) {
            store.upsertFinal(new OtlpSpanRecord(TRACE, SPAN, null, sessionId, "req-1",
                    "run-1", "work", "main", "Assistant", "main_agent", null, sessionId,
                    "inference", 0L, "2", false, 2000L, OTLP));
        }

        HttpResponse<String> subjects = get(
                "/api/trajectory/sessions/" + sessionId + "/subjects");
        assertThat(subjects.statusCode()).isEqualTo(200);
        assertThat(subjects.body()).contains("\"subject_id\":\"main\"")
                .contains("\"trace_count\":1").contains("\"running\":false");

        HttpResponse<String> records = get(
                "/api/trajectory/sessions/" + sessionId + "/subjects/main/records");
        assertThat(records.statusCode()).isEqualTo(200);
        assertThat(records.body()).contains("\"record_id\":\"" + TRACE + ":" + SPAN + "\"")
                .contains("resourceSpans").contains("\"lifecycle\":\"final\"");

        HttpResponse<String> raw = get("/api/trajectory/sessions/" + sessionId
                + "/traces/" + TRACE + "/spans/" + SPAN + "/raw");
        assertThat(raw.statusCode()).isEqualTo(200);
        assertThat(raw.body()).contains("resourceSpans").contains("inf-it");

        HttpResponse<String> archive = get(
                "/api/trajectory/sessions/" + sessionId + "/archive?format=addressed");
        assertThat(archive.statusCode()).isEqualTo(200);
        assertThat(archive.body()).contains("openjiuwen.trajectory.archive")
                .contains("content_addressed").contains("raw_json_base64");

        HttpResponse<String> unknownSession = get(
                "/api/trajectory/sessions/does-not-exist/subjects");
        assertThat(unknownSession.statusCode()).isEqualTo(404);

        HttpResponse<String> unknownRoute = get(
                "/api/trajectory/sessions/" + sessionId + "/unknown");
        assertThat(unknownRoute.statusCode()).isEqualTo(404);
    }

    private String startChannel(TrajectorySettings settings) {
        httpPort = freePort();
        FileSessionStore store = new FileSessionStore(
                temporaryDirectory.resolve("sessions"));
        SessionCreateResult created = store.create(new SessionCreateRequest("it-token",
                "web", "user", "title", "agent", "work", null, "default", null));
        String sessionId = created.metadata().sessionId();
        WebChannelConfig config = new WebChannelConfig();
        config.setEnabled(true);
        config.setHost("127.0.0.1");
        config.setPort(httpPort);
        config.setPath("/ws");
        channel = new WebChannel(config, new RobotMessageRouter());
        channel.configureGitEndpoint(null, store, null);
        if (settings != null) {
            channel.configureTrajectorySettings(() -> settings);
        }
        channel.start().join();
        return sessionId;
    }

    private TrajectorySettings enabledSettings() {
        return new TrajectorySettings(true,
                temporaryDirectory.resolve("trace").toString(), 7, 64, 8, 50,
                4 * 1024 * 1024);
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + httpPort + path))
                .header("Origin", "http://127.0.0.1:" + httpPort)
                .GET().build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static int freePort() {
        try (var socket = new java.net.ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("no free port", ex);
        }
    }
}
