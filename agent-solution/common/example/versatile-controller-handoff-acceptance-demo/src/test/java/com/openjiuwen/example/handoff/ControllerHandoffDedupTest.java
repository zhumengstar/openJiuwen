/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.handoff;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.versatile.autoconfigure.VersatileProperties;
import com.openjiuwen.service.adapters.versatile.controller.handoff.ControllerHandoffAgentHandler;
import com.openjiuwen.service.adapters.versatile.controller.handoff.HandoffTargetResolver;
import com.openjiuwen.service.adapters.versatile.controller.handoff.IntentHandoffClassifier;
import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.ControllerHandoffProperties;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * E11「重复转调帧只产生一次委托」（测试计划 FEAT-002 §E11）验收单元测试：
 * 同一次控制器 SSE 响应连续产生两条内容相同、目标相同的完整转调消息时，adapter
 * 命中首个转调消息后即停止处理当前控制器剩余输出，仅产生一个 {@code a2a_delegate}
 * 委托中断，首次命中后的剩余帧（含重复帧与尾随 end）全部抑制。
 *
 * <p>出站调用由 runtime 协调器承担（迁移设计稿 2），本单测在 handler 层验证
 * 「只产出一个委托中断」这一可观测契约；不要求恢复已退役的 DUPLICATE_MESSAGE 状态
 * 与跨请求去重体系。
 *
 * @since 2026-09-01
 */
class ControllerHandoffDedupTest {
    private HttpServer server;
    private String controllerUrl;

    /** 收集 chunk 与终态回调的记录观察者（取消恒为 false）。 */
    static final class RecordingObserver implements QueryStreamObserver {
        final List<QueryChunk> chunks = new ArrayList<>();
        boolean completed;
        boolean errored;

        @Override
        public void onNext(QueryChunk chunk) {
            this.chunks.add(chunk);
        }

        @Override
        public void onError(Throwable error) {
            this.errored = true;
        }

        @Override
        public void onComplete() {
            this.completed = true;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    }

    @BeforeEach
    void startController() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        controllerUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopController() {
        server.stop(0);
    }

    private void controllerResponds(String... sseLines) {
        server.createContext("/", exchange -> {
            byte[] body = String.join("\n", sseLines).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
    }

    private ControllerHandoffProperties handoffProperties() {
        ControllerHandoffProperties p = new ControllerHandoffProperties();
        ControllerHandoffProperties.Classify c = new ControllerHandoffProperties.Classify();
        c.setFieldPath("/data/code");
        c.setFieldValue(List.of("14000"));
        p.setClassify(c);
        ControllerHandoffProperties.Fields f = p.getFields();
        f.setHandoffType("/data/handoff_type");
        f.setIntentId("/data/intent_id");
        f.setBusinessDomain("/data/domain");
        f.setTargetAgentId("/data/target_agent/id");
        p.getTarget().setAllowedAgents(List.of("agent_card_hotel", "agent_card_flight", "agent_card_l1"));
        p.getTarget().setIntentMapping(Map.of("intent_flight", "agent_card_flight"));
        return p;
    }

    private ControllerHandoffAgentHandler handler() {
        VersatileProperties vp = new VersatileProperties();
        vp.setUrlTemplate(controllerUrl + "/v1/proj/agents/agent-1/conversations/{conversation_id}");
        vp.setTimeout(Duration.ofSeconds(5));
        ControllerHandoffProperties hp = handoffProperties();
        return new ControllerHandoffAgentHandler(vp,
                new IntentHandoffClassifier(hp), new HandoffTargetResolver(hp), hp);
    }

    private ServeRequest request(String userQuery) {
        ServeRequest r = new ServeRequest();
        r.setConversationId("conv-dedup");
        r.setStream(true);
        r.setMetadata(new HashMap<>());
        r.setMessages(List.of(Map.of("role", "user", "content", userQuery)));
        return r;
    }

    private String handoffLine(String targetAgentId) {
        return "{\"data\":{\"code\":14000,\"handoff_type\":\"L1_TO_L2\",\"intent_id\":\"intent_flight\","
                + "\"domain\":\"flight\",\"target_agent\":{\"id\":\"" + targetAgentId + "\"}}}";
    }

    @Test
    void duplicateHandoffFramesProduceSingleDelegateInterrupt() {
        controllerResponds(
                handoffLine("agent_card_flight"),
                handoffLine("agent_card_flight"),
                "{\"event\":\"end\"}");
        RecordingObserver observer = new RecordingObserver();
        handler().streamQuery(request("订机票"), observer);

        List<QueryChunk> interrupts = observer.chunks.stream()
                .filter(chunk -> QueryChunk.TYPE_INTERRUPT.equals(chunk.getType()))
                .toList();
        assertThat(interrupts)
                .as("两条重复转调帧只应产生一次 a2a_delegate 委托中断")
                .hasSize(1);

        assertThat(interrupts.get(0).getData()).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) interrupts.get(0).getData();
        assertThat(payload.get("agentName"))
                .as("唯一委托中断应指向命中帧解析出的目标 Agent")
                .isEqualTo("agent_card_flight");

        assertThat(observer.errored)
                .as("重复帧抑制路径不得报错")
                .isFalse();
    }
}
