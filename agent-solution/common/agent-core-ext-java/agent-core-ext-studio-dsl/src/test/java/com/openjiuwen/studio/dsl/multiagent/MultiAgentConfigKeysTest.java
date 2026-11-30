/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.studio.dsl.multiagent.config.AgentConfig;
import com.openjiuwen.studio.dsl.multiagent.config.AgentGroupConfig;
import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;
import com.openjiuwen.studio.dsl.multiagent.stream.StreamHandler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * External configuration key consumption (issue #243): the new
 * {@code STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS} / {@code STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS}
 * system-property/env keys must drive {@link AgentGroupConfig#getMaxAgentCalls()} and the
 * {@link StreamHandler} frame timeout, while the legacy {@code STREAM_FRAME_TIMEOUT} key and the
 * explicit Java API keep working. System properties are injected instead of real environment
 * variables (same technique as {@code HierarchicalControlAgentTest}); both share one read path.
 * An explicit {@code maxAgentCalls} must be {@code >= 1} (issue #425), while a configured value
 * that is unparsable or {@code <= 0} falls back to the default {@code 10}.
 *
 * @since 0.1.1
 */
class MultiAgentConfigKeysTest {
    private static final String MAX_AGENT_CALLS_KEY = "STUDIO_DSL_MULTI_AGENT_MAX_AGENT_CALLS";
    private static final String STREAM_TIMEOUT_KEY = "STUDIO_DSL_MULTI_AGENT_STREAM_TIMEOUT_SECONDS";
    private static final String LEGACY_STREAM_TIMEOUT_KEY = "STREAM_FRAME_TIMEOUT";

    @AfterEach
    void cleanUp() {
        System.clearProperty(MAX_AGENT_CALLS_KEY);
        System.clearProperty(STREAM_TIMEOUT_KEY);
        System.clearProperty(LEGACY_STREAM_TIMEOUT_KEY);
    }

    @Test
    void maxAgentCallsKeyConfiguresNewGroupConfig() {
        System.setProperty(MAX_AGENT_CALLS_KEY, "1");

        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .build();

        assertThat(config.getMaxAgentCalls()).isEqualTo(1);
    }

    @Test
    void explicitMaxAgentCallsWinsOverEnvKey() {
        System.setProperty(MAX_AGENT_CALLS_KEY, "1");

        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .maxAgentCalls(7)
                .build();

        assertThat(config.getMaxAgentCalls()).isEqualTo(7);
    }

    @Test
    void invalidMaxAgentCallsKeyFallsBackToDefault() {
        System.setProperty(MAX_AGENT_CALLS_KEY, "not-a-number");

        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .build();

        assertThat(config.getMaxAgentCalls()).isEqualTo(10);
    }

    @Test
    void zeroMaxAgentCallsKeyFallsBackToDefault() {
        System.setProperty(MAX_AGENT_CALLS_KEY, "0");

        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .build();

        assertThat(config.getMaxAgentCalls()).isEqualTo(10);
    }

    @Test
    void explicitZeroMaxAgentCallsFails() {
        assertThatThrownBy(() -> AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .maxAgentCalls(0)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAgentCalls");
    }

    @Test
    void explicitNegativeMaxAgentCallsFails() {
        assertThatThrownBy(() -> AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .maxAgentCalls(-3)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxAgentCalls");
    }

    @Test
    void explicitOneMaxAgentCallsAllowed() {
        AgentGroupConfig config = AgentGroupConfig.builder()
                .groupId("g1")
                .mainAgent(AgentConfig.builder().id("main").build())
                .maxAgentCalls(1)
                .build();

        assertThat(config.getMaxAgentCalls()).isEqualTo(1);
    }

    @Test
    void streamTimeoutKeyBoundsNoFrameStream() throws Exception {
        System.setProperty(STREAM_TIMEOUT_KEY, "1");

        assertFrameTimeoutWithin(new StreamHandler(), 5,
                "new stream timeout key should bound a frame-less stream to ~1s");
    }

    @Test
    void streamTimeoutKeyWinsOverLegacyKey() throws Exception {
        System.setProperty(STREAM_TIMEOUT_KEY, "1");
        System.setProperty(LEGACY_STREAM_TIMEOUT_KEY, "300");

        assertFrameTimeoutWithin(new StreamHandler(), 5,
                "new stream timeout key should take precedence over the legacy key");
    }

    @Test
    void legacyStreamTimeoutKeyStillAppliesWhenNewKeyAbsent() throws Exception {
        System.setProperty(LEGACY_STREAM_TIMEOUT_KEY, "1");

        assertFrameTimeoutWithin(new StreamHandler(), 5,
                "legacy stream timeout key should remain honored when the new key is absent");
    }

    private static void assertFrameTimeoutWithin(StreamHandler handler, int maxWaitSeconds, String label)
            throws Exception {
        // 线程池显式用 ThreadPoolExecutor 构造
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        try {
            Future<?> future = executor.submit(() -> handler.streamOutput().hasNext());
            Throwable failure;
            try {
                future.get(maxWaitSeconds, TimeUnit.SECONDS);
                failure = null;
            } catch (ExecutionException e) {
                failure = e.getCause();
            } catch (TimeoutException e) {
                failure = new AssertionError(label + ": no frame timeout within " + maxWaitSeconds + "s");
            }
            assertThat(failure)
                    .as(label)
                    .isInstanceOf(BaseError.class);
            assertThat(asBaseError(failure).getParams().get("reason_code"))
                    .isEqualTo(MultiAgentReasonCode.STREAM_FRAME_TIMEOUT.name());
        } finally {
            executor.shutdownNow();
        }
    }

    private static BaseError asBaseError(Throwable error) {
        if (error instanceof BaseError baseError) {
            return baseError;
        }
        throw new AssertionError("异常不是 BaseError: " + error);
    }
}
