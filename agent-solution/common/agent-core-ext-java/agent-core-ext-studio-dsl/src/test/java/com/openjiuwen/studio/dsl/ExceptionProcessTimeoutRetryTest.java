/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionProcessConfig;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.model.NodePayload;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * H6 parity: {@code exceptionProcess.timeout} / {@code retryTimes} (Python
 * {@code ir_converter._parse_exception_config} + {@code _do_invoke_with_exception_handle}).
 *
 * @since 2026-09-28
 */
class ExceptionProcessTimeoutRetryTest {
    @Test
    void parse_defaultsTimeout7200AndRetryZero() {
        ExceptionProcessConfig cfg =
                ExceptionProcessConfig.parse(
                        Map.of("exceptionProcess", Map.of("handleType", "interrupt")), "jiuwen.code");
        assertThat(cfg.configured()).isTrue();
        assertThat(cfg.timeoutSeconds()).isEqualTo(ExceptionProcessConfig.DEFAULT_TIMEOUT_SECONDS);
        assertThat(cfg.retryTimes()).isZero();
        assertThat(cfg.effectiveRetryTimes()).isZero();
        assertThat(cfg.appliesTimeoutRetry()).isTrue();
    }

    @Test
    void parse_explicitTimeoutAndRetry() {
        ExceptionProcessConfig cfg =
                ExceptionProcessConfig.parse(
                        Map.of(
                                "exceptionProcess",
                                Map.of("handleType", "interrupt", "timeout", 30, "retryTimes", 2)),
                        "jiuwen.code");
        assertThat(cfg.timeoutSeconds()).isEqualTo(30.0d);
        assertThat(cfg.retryTimes()).isEqualTo(2);
        assertThat(cfg.effectiveRetryTimes()).isEqualTo(2);
    }

    @Test
    void parse_invalidTimeoutFallsBackToDefault() {
        ExceptionProcessConfig cfg =
                ExceptionProcessConfig.parse(
                        Map.of("exceptionProcess", Map.of("timeout", -5, "retryTimes", -1)),
                        "jiuwen.code");
        assertThat(cfg.timeoutSeconds()).isEqualTo(ExceptionProcessConfig.DEFAULT_TIMEOUT_SECONDS);
        assertThat(cfg.retryTimes()).isZero();
    }

    @Test
    void parse_floatRetryTimesTreatedAsZero() {
        ExceptionProcessConfig cfg =
                ExceptionProcessConfig.parse(
                        Map.of("exceptionProcess", Map.of("retryTimes", 1.5d)), "jiuwen.code");
        assertThat(cfg.retryTimes()).isZero();
    }

    @Test
    void subWorkflow_forcesEffectiveRetryZero() {
        ExceptionProcessConfig cfg =
                ExceptionProcessConfig.parse(
                        Map.of("exceptionProcess", Map.of("retryTimes", 3, "timeout", 10)),
                        "jiuwen.subWorkflow");
        assertThat(cfg.retryTimes()).isEqualTo(3);
        assertThat(cfg.nodeDisallowsRetry()).isTrue();
        assertThat(cfg.effectiveRetryTimes()).isZero();
        assertThat(cfg.appliesTimeoutRetry()).isTrue();
    }

    @Test
    void none_doesNotApplyTimeoutRetry() {
        assertThat(ExceptionProcessConfig.none().appliesTimeoutRetry()).isFalse();
        assertThat(ExceptionProcessConfig.none().timeoutSeconds())
                .isEqualTo(ExceptionProcessConfig.NO_TIMEOUT);
    }

    @Test
    void retry_customRuntimeException_stillRetriesAndRecovers() {
        // H6: custom RuntimeException must enter retry + defaultOutputs (not only JDK whitelist).
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of(
                                "handleType",
                                "defaultOutputs",
                                "timeout",
                                30,
                                "retryTimes",
                                1,
                                "defaultOutputs",
                                Map.of("answer", "from-custom")));
        CustomRuntimeFlakyNode node = new CustomRuntimeFlakyNode("n-custom", configs, 5);

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of(),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(node.attempts()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("answer", "from-custom").containsEntry("isSuccess", false);
    }

    @Test
    void retry_succeedsOnSecondAttempt() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put(
                "exceptionProcess",
                Map.of("handleType", "interrupt", "timeout", 30, "retryTimes", 1));
        FlakyNode node = new FlakyNode("n1", "jiuwen.code", configs, 1);

        @SuppressWarnings("unchecked")
        Map<String, Object> out = (Map<String, Object>) node.invoke(
                Map.of(),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(node.attempts()).isEqualTo(2);
        assertThat(node.resets()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("ok", true);
    }

    @Test
    void retry_exhausted_stillThrowsWhenInterrupt() {
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "interrupt", "timeout", 30, "retryTimes", 1));
        FlakyNode node = new FlakyNode("n2", "jiuwen.code", configs, 5);

        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of(),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .extracting(e -> e instanceof NodeExecutionException ne ? ne.causeCode() : null)
                .isEqualTo(NodeCauseCode.NODE_INVOKE_FAILED);
        assertThat(node.attempts()).isEqualTo(2);
        assertThat(node.resets()).isEqualTo(1);
    }

    @Test
    void retry_exhausted_recoversViaDefaultOutputs() {
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of(
                                "handleType",
                                "defaultOutputs",
                                "timeout",
                                30,
                                "retryTimes",
                                1,
                                "defaultOutputs",
                                Map.of("answer", "fallback")));
        FlakyNode node = new FlakyNode("n3", "jiuwen.code", configs, 5);

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of(),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(node.attempts()).isEqualTo(2);
        assertThat(node.resets()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("answer", "fallback").containsEntry("isSuccess", false);
    }

    @Test
    void subWorkflow_doesNotRetryDespiteConfiguredRetryTimes() {
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "interrupt", "timeout", 30, "retryTimes", 3));
        FlakyNode node = new FlakyNode("sw", "jiuwen.subWorkflow", configs, 5);

        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of(),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class);
        assertThat(node.attempts()).isEqualTo(1);
        assertThat(node.resets()).isZero();
    }

    @Test
    void timeout_raisesNodeInvokeFailed() {
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of("handleType", "interrupt", "timeout", 0.2d, "retryTimes", 0));
        SlowNode node = new SlowNode("slow", configs, 2_000L);

        assertThatThrownBy(
                        () ->
                                node.invoke(
                                        Map.of(),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("timed out");
    }

    @Test
    void timeout_recoversViaDefaultOutputs() {
        Map<String, Object> configs =
                Map.of(
                        "exceptionProcess",
                        Map.of(
                                "handleType",
                                "defaultOutputs",
                                "timeout",
                                0.2d,
                                "retryTimes",
                                0,
                                "defaultOutputs",
                                Map.of("answer", "from-timeout")));
        SlowNode node = new SlowNode("slow2", configs, 2_000L);

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>) node.invoke(
                        Map.of(),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("answer", "from-timeout").containsEntry("isSuccess", false);
    }

    /**
     * Test node that fails with a custom RuntimeException subclass.
     */
    private static final class CustomRuntimeFlakyNode extends AbstractStudioNode {
        private final int failBeforeSuccess;
        private final AtomicInteger attempts = new AtomicInteger();

        private CustomRuntimeFlakyNode(String nodeId, Map<String, Object> configs, int failBeforeSuccess) {
            super(nodeId, "jiuwen.code", configs);
            this.failBeforeSuccess = failBeforeSuccess;
        }

        private int attempts() {
            return attempts.get();
        }

        @Override
        protected NodePayload doInvoke(
                Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
            int n = attempts.incrementAndGet();
            if (n <= failBeforeSuccess) {
                throw new CustomInvokeBoom("custom-boom-" + n);
            }
            return NodePayload.userFields(Map.of("ok", true));
        }
    }

    /** Domain RuntimeException outside the former JDK whitelist. */
    private static final class CustomInvokeBoom extends RuntimeException {
        private CustomInvokeBoom(String message) {
            super(message);
        }
    }

    /**
     * Test node that fails the first {@code failBeforeSuccess} attempts.
     */
    private static final class FlakyNode extends AbstractStudioNode {
        private final int failBeforeSuccess;
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger resets = new AtomicInteger();

        private FlakyNode(String nodeId, String nodeType, Map<String, Object> configs, int failBeforeSuccess) {
            super(nodeId, nodeType, configs);
            this.failBeforeSuccess = failBeforeSuccess;
        }

        private int attempts() {
            return attempts.get();
        }

        private int resets() {
            return resets.get();
        }

        @Override
        protected void resetForRetry() {
            resets.incrementAndGet();
        }

        @Override
        protected NodePayload doInvoke(
                Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
            int n = attempts.incrementAndGet();
            if (n <= failBeforeSuccess) {
                throw new NodeExecutionException(
                        nodeId, nodeType, NodeCauseCode.NODE_INVOKE_FAILED, "flaky-" + n);
            }
            return NodePayload.userFields(Map.of("ok", true));
        }
    }

    /**
     * Test node that sleeps longer than the configured timeout.
     */
    private static final class SlowNode extends AbstractStudioNode {
        private final long sleepMs;

        private SlowNode(String nodeId, Map<String, Object> configs, long sleepMs) {
            super(nodeId, "jiuwen.code", configs);
            this.sleepMs = sleepMs;
        }

        @Override
        protected NodePayload doInvoke(
                Map<String, Object> inputs, NodeSessionApi session, ModelContext context) {
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                throw new IllegalStateException("interrupted", e);
            }
            return NodePayload.userFields(Map.of("ok", true));
        }
    }
}
