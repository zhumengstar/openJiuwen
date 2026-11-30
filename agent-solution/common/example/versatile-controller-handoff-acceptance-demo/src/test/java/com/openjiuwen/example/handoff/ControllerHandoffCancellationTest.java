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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 上游取消（§7.2 场景16）单元测试验收：客户端断开后 observer.isCancelled()==true，
 * handler 须协作式停止消费——不产出 chunk、不 onComplete、不 onError，且不向上冒泡异常。
 *
 * <p>该路径无法在 demo 的 legacy servlet 传输层被 e2e 可靠触发（取消信号到达
 * handler 消费线程有延迟），因此用 mock observer 直接断言取消语义。
 *
 * @since 2026-08-25
 */
class ControllerHandoffCancellationTest {
    private HttpServer server;
    private String controllerUrl;

    /** isCancelled() 恒为 true 的观察者，并记录是否被回填任何终态。 */
    static final class CancelledObserver implements QueryStreamObserver {
        boolean nextCalled;
        boolean completed;
        boolean errored;

        @Override
        public void onNext(QueryChunk chunk) {
            this.nextCalled = true;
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
            return true;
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
        p.setForwardMetadataKeys(List.of("customCtx"));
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
        r.setConversationId("conv-cancel");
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
    void cancelledObserverStopsConsumptionWithoutAnyCallback() {
        // 控制器输出转调命中 + end 收尾；isCancelled() 恒 true 时，
        // consumeControllerLine 首行即抛 CancellationException，协作式停止消费。
        controllerResponds(handoffLine(""), "{\"event\":\"end\"}");
        CancelledObserver observer = new CancelledObserver();
        // 不应向外冒泡异常（CancellationException 被 handler 吞并记 warn 日志）
        handler().streamQuery(request("订机票"), observer);
        assertThat(observer.nextCalled)
                .as("取消后不得产出任何 chunk（含 a2a_delegate 中断）").isFalse();
        assertThat(observer.completed).as("取消后不得补 onComplete").isFalse();
        assertThat(observer.errored).as("取消后不得补 onError").isFalse();
    }
}