/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * Issue #406 M5 — Python {@code flow_api._format_api_outputs} parity when {@code errCode} is
 * missing or not an int.
 *
 * <p>Oracle ({@code jiuwen/extension/workflow_node/flow_api.py:508-511}):
 * <pre>
 * error_code = outputs.get("errCode", FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.value[0])
 * if error_code != FlowApiStatusCode.SUCCESS.value[0]:
 *     error_msg = outputs.get("errMessage", "plugin execution error, and no error information ...")
 *     if isinstance(error_code, int) and (error_code &lt; 105000 or error_code &gt; 105999):
 *         error_msg = f"plugin flow execute inner failed, errCode={error_code}, errMessage={error_msg}"
 *         error_code = FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.value[0]
 *     raise JiuWenBaseException(error_code=error_code, message=error_msg)
 * </pre>
 *
 * <p>A missing key therefore defaults to {@code 101745} and raises; a non-int value keeps the raw
 * value (Python never calls {@code int()} on it) instead of failing with a parse error.
 *
 * <p>Suppression ({@code exceptionEnable} / {@code exceptionSuppression}) stays a caller concern:
 * {@link FlowApiEngine#formatApiOutputs(Object, boolean)} always throws, {@code invoke} catches.
 *
 * @since 0.1.2
 */
class FlowApiErrCodeParityTest {
    /** Python default when {@code errMessage} is absent. */
    private static final String DEFAULT_ERR_MESSAGE =
            "plugin execution error, and no error information is specified";

    private static FlowApiEngine engine() {
        FlowApiEngine engine = new FlowApiEngine("node_plugin");
        engine.init(Map.of());
        return engine;
    }

    @Test
    void missingErrCodeTreatedAsExecuteError() {
        // Python: outputs.get("errCode", 101745) → 101745 != 0 → raise
        assertThatThrownBy(() -> engine().formatApiOutputs(Map.of("data", Map.of("k", "v")), true))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745")
                .hasMessageContaining(DEFAULT_ERR_MESSAGE);
    }

    @Test
    void nonNumericErrCodeKeptInMessage() {
        // Python: isinstance("x1", int) is False → no int() coercion, raw value reaches the caller
        assertThatThrownBy(() -> engine().formatApiOutputs(
                        Map.of("errCode", "x1", "errMessage", "boom"), false))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("x1")
                .hasMessageContaining("boom")
                .hasMessageContaining("pythonErrorCode=" + FlowApiStatusCode.WORKFLOW_API_EXECUTE_ERROR.code());
    }

    @Test
    void missingErrCodeKeepsSuppliedErrMessage() {
        assertThatThrownBy(() -> engine().formatApiOutputs(
                        Map.of("errMessage", "upstream down", "data", Map.of()), false))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745")
                .hasMessageContaining("upstream down");
    }

    @Test
    void successEnvelopeStillPassesThrough() {
        assertThat(engine().formatApiOutputs(Map.of("errCode", 0, "data", Map.of("k", "v")), true))
                .isEqualTo(Map.of("k", "v"));
    }

    @Test
    void invokeSuppressesMissingErrCodeWhenExceptionEnable() {
        FlowApiEngine engine = new FlowApiEngine("node_plugin");
        engine.init(Map.of(
                "mockResponse",
                Map.of("temp", 25),
                "exceptionEnable",
                true,
                "exceptionSuppression",
                "{\"fallback\": \"default_value\"}"));
        Map<String, Object> out = engine.invoke(
                Map.of("userFields", Map.of()),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(out.get(FlowApiEngine.USER_FIELDS)).isEqualTo(Map.of("fallback", "default_value"));
    }

    @Test
    void invokeWithoutExceptionEnableSurfacesExecuteError() {
        FlowApiEngine engine = new FlowApiEngine("node_plugin");
        engine.init(Map.of("mockResponse", Map.of("temp", 25)));
        assertThatThrownBy(() -> engine.invoke(
                        Map.of("userFields", Map.of()),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("101745");
    }
}
