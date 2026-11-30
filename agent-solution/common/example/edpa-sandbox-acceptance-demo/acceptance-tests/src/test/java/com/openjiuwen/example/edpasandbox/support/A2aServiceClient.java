/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.edpasandbox.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 验收驱动器：向 SUT 的 {@code /a2a/} 入口发 {@code SendStreamingMessage}，收集 SSE
 * {@code data:} 事件，解析 Task 终态与 taskId。
 *
 * <p>首轮 taskId 传 {@code null}，续接轮把首轮 taskId 放进 {@code message.taskId}；新
 * contextId 表示新会话。与 bank-intent-acceptance-demo 的驱动口径一致。</p>
 *
 * @since 0.1.2
 */
public final class A2aServiceClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_EVENTS = 5000;
    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    private final String a2aEndpoint;

    public A2aServiceClient(String baseUrl) {
        this.a2aEndpoint = baseUrl.replaceAll("/+$", "") + "/a2a/";
    }

    /**
     * 向 SUT 发送一轮 A2A 请求并解析返回的驱动结果。
     *
     * @param contextId 会话上下文 ID
     * @param taskId 续接轮次的 taskId，首轮传 null
     * @param userText 用户输入文本
     * @return 归一化的驱动结果
     */
    public DriveResult send(String contextId, String taskId, String userText) {
        String body = buildRequest(contextId, taskId, userText);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(a2aEndpoint))
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .header("Accept", "text/event-stream")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<InputStream> response =
                    HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofInputStream());
            StreamResult streamed = readStream(response.body());
            return new DriveResult(classify(streamed.terminalState()), response.statusCode(), streamed.events(),
                    streamed.taskId());
        } catch (IOException | InterruptedException e) {
            throw new IllegalStateException("A2A drive failed for contextId=" + contextId, e);
        }
    }

    private static StreamResult readStream(InputStream body) throws IOException {
        List<String> events = new ArrayList<>();
        String terminalState = null;
        String resolvedTaskId = null;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && events.size() < MAX_EVENTS) {
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isBlank()) {
                    continue;
                }
                events.add(payload);
                JsonNode event = MAPPER.readTree(payload);
                JsonNode result = event.path("result");
                JsonNode statusUpdate = result.path("statusUpdate");
                if (!statusUpdate.isMissingNode()) {
                    JsonNode state = statusUpdate.path("status").path("state");
                    if (state.isTextual() && !state.asText().isBlank()) {
                        terminalState = state.asText();
                    }
                    JsonNode tid = statusUpdate.path("taskId");
                    if (tid.isTextual() && !tid.asText().isBlank()) {
                        resolvedTaskId = tid.asText();
                    }
                }
                JsonNode artifactUpdate = result.path("artifactUpdate");
                if (!artifactUpdate.isMissingNode()) {
                    JsonNode tid = artifactUpdate.path("taskId");
                    if (tid.isTextual() && !tid.asText().isBlank()) {
                        resolvedTaskId = tid.asText();
                    }
                }
            }
        }
        return new StreamResult(events, terminalState, resolvedTaskId);
    }

    private static DriveResult.TaskState classify(String stateToken) {
        if (stateToken == null) {
            return DriveResult.TaskState.UNKNOWN;
        }
        return switch (stateToken) {
        case "TASK_STATE_COMPLETED" -> DriveResult.TaskState.COMPLETED;
        case "TASK_STATE_INPUT_REQUIRED" -> DriveResult.TaskState.INPUT_REQUIRED;
        case "TASK_STATE_FAILED" -> DriveResult.TaskState.FAILED;
        case "TASK_STATE_CANCELED" -> DriveResult.TaskState.CANCELED;
        case "TASK_STATE_REJECTED" -> DriveResult.TaskState.REJECTED;
        default -> DriveResult.TaskState.UNKNOWN;
        };
    }

    private static String buildRequest(String contextId, String taskId, String userText) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", UUID.randomUUID().toString());
        root.put("method", "SendStreamingMessage");

        ObjectNode params = root.putObject("params");
        ObjectNode message = params.putObject("message");
        message.put("role", "ROLE_USER");
        message.put("messageId", "m-" + UUID.randomUUID());
        message.put("contextId", contextId);
        if (taskId != null && !taskId.isBlank()) {
            message.put("taskId", taskId);
        }
        ArrayNode parts = message.putArray("parts");
        parts.addObject().put("text", userText);

        return root.toString();
    }

    private record StreamResult(List<String> events, String terminalState, String taskId) {
    }
}