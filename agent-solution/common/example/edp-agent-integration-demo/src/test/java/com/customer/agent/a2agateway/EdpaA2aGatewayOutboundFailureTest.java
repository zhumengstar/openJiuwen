/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.customer.agent.a2agateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayCardResolver;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aChunkClassifier;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayMessageBuilder;
import com.openjiuwen.edp.a2a.gateway.EdpaA2aGatewayRemoteAgentCaller;
import com.openjiuwen.edp.config.EdpaA2aGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller.EventObserver;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;

import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TaskStatusUpdateEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A2A 网关出站「下游错误面」验收 —— 锁定存疑项 4（源 L2 §7.3「下游不支持
 * Part(data)」：显式失败，不降级）。
 *
 * <p>直接驱动 {@link EdpaA2aGatewayRemoteAgentCaller#callOutcome} + WireMock
 * 受控下游，断言「下游拒绝（4xx/5xx/连接拒绝）必须快速显式失败」，而非悬挂到
 * 超时、亦非把下游错误静默吞掉。此为端到端 E2E 链路的出站收敛点（LLM/rail 触发
 * 最终收敛到这里），先在此锁定错误面契约。</p>
 */
class EdpaA2aGatewayOutboundFailureTest {
    /** 空操作 Observer：本测试只观察出站失败语义，不消费事件。 */
    private static final EventObserver NOOP_OBSERVER = new EventObserver() {
        @Override
        public void onStatus(TaskStatusUpdateEvent event) {
        }

        @Override
        public void onArtifact(TaskArtifactUpdateEvent event) {
        }
    };

    private static EdpaA2aGatewayRemoteAgentCaller newCaller(EdpaA2aGatewayProperties props) {
        return new EdpaA2aGatewayRemoteAgentCaller(props,
                new EdpaA2aGatewayCardResolver(props), new EdpaA2aGatewayMessageBuilder(),
                new EdpaA2aChunkClassifier());
    }

    private static EdpaA2aGatewayProperties propsPointingTo(WireMockServer wireMock) {
        EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://localhost:" + wireMock.port());
        props.setToken("tok-abc");
        props.setJsonRpcPath("/a2a/SessionStart");
        return props;
    }

    private static RemoteCall plainEnvelopeCall() {
        return new RemoteCall("wealth-workflow",
                "{\"query\":\"推荐理财\",\"structured\":{\"intent\":\"wealth_recommendation\"}}",
                "ctx-1", "task-77", Map.of());
    }

    @Test
    void downstream4xxFailsExplicitlyNotByTimeout() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withStatus(400)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"detail\":\"Part(data) not supported\"}")));

            EdpaA2aGatewayRemoteAgentCaller caller = newCaller(propsPointingTo(wireMock));

            assertThatThrownBy(() -> caller.callOutcome(plainEnvelopeCall(), NOOP_OBSERVER)
                    .get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .satisfies(ex -> {
                        Throwable cause = rootCause(ex);
                        // 关键契约：是「下游拒绝」的显式失败，而非悬挂到 orTimeout 的超时
                        assertThat(cause).isNotInstanceOf(TimeoutException.class);
                        assertThat(cause.getMessage()).isNotNull();
                    });
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void downstream5xxFailsExplicitlyNotByTimeout() throws Exception {
        WireMockServer wireMock = new WireMockServer(options().dynamicPort());
        try {
            wireMock.start();
            wireMock.stubFor(post(urlPathMatching("/a2a/.*"))
                    .willReturn(aResponse().withStatus(500)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"error\":\"gateway internal error\"}")));

            EdpaA2aGatewayRemoteAgentCaller caller = newCaller(propsPointingTo(wireMock));

            assertThatThrownBy(() -> caller.callOutcome(plainEnvelopeCall(), NOOP_OBSERVER)
                    .get(10, TimeUnit.SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .satisfies(ex -> {
                        Throwable cause = rootCause(ex);
                        assertThat(cause).isNotInstanceOf(TimeoutException.class);
                    });
        } finally {
            wireMock.stop();
        }
    }

    @Test
    void connectionRefusedFailsExplicitlyNotByTimeout() throws Exception {
        // 指向未监听端口：连接拒绝（SUT 边界外网络故障）
        EdpaA2aGatewayProperties props = new EdpaA2aGatewayProperties();
        props.setBaseUrl("http://127.0.0.1:19999");
        props.setToken("tok-abc");
        props.setJsonRpcPath("/a2a/SessionStart");
        EdpaA2aGatewayRemoteAgentCaller caller = newCaller(props);

        assertThatThrownBy(() -> caller.callOutcome(plainEnvelopeCall(), NOOP_OBSERVER)
                .get(10, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .satisfies(ex -> {
                    Throwable cause = rootCause(ex);
                    assertThat(cause).isNotInstanceOf(TimeoutException.class);
                });
    }

    /**
     * 展开 ExecutionException 的最内层根因。
     *
     * @param t 待展开的异常
     * @return 最内层根因
     */
    private static Throwable rootCause(Throwable t) {
        Throwable cursor = t;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return cursor;
    }
}