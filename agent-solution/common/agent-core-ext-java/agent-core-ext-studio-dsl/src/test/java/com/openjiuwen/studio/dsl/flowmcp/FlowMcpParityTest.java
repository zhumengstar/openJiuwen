/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionProcessConfig;
import com.openjiuwen.studio.dsl.exceptionrecovery.ExceptionRecovery;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parity tests vs Python {@code test_flow_mcp.py} (mock client paths).
 *
 * @since 2026-08-26
 */

class FlowMcpParityTest {
    private static final List<Map<String, Object>> MOCK_CONTENT =
            List.of(Map.of("type", "text", "text", "mock mcp response"));

    private RecordingMcpClient stubClient;

    @BeforeEach
    void setUp() {
        stubClient = RecordingMcpClient.withContent(MOCK_CONTENT);
    }
    private FlowMcpEngine engine() {
        return new FlowMcpEngine("n1", stubClient);
    }
    private static Map<String, Object> makeConf(boolean olderVersion) {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("type", "sse");
        conf.put("url", "http://localhost:3000/mcp");
        conf.put("name", "weather_mcp_server");
        conf.put("tool_name", "mock_tool");
        conf.put("description", "A mock MCP tool for testing");
        conf.put("headers", Map.of("Authorization", "Bearer test-token"));
        conf.put(
                "auth",
                Map.of("headers", Map.of(), "query", Map.of("key", "xxx"), "scope", "SERVICE"));
        conf.put("pluginDependency", Map.of());
        if (!olderVersion) {
            conf.put(
                    "arguments",
                    List.of(Map.of(
                            "name",
                            "query",
                            "description",
                            "查询内容",
                            "type",
                            "string",
                            "required",
                            true,
                            "method",
                            "Body")));
        }
        return conf;
    }

    @Nested
    class InitAndInvoke {
        @Test
        void initCreatesClient_newVersion() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            assertThat(engine.client()).isNotNull();
            assertThat(engine.isOlderVersion()).isFalse();
        }

        @Test
        void initOlderVersion() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(true));
            assertThat(engine.isOlderVersion()).isTrue();
        }

        @Test
        void directInvoke_newVersion_skipsListTools() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> result =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "hello world")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(result).containsKey("userFields");
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get("userFields");
            assertThat(uf).containsEntry("isError", false).containsKey("content");
            assertThat(stubClient.listToolsCalls()).isZero();
            assertThat(stubClient.callToolCalls()).isEqualTo(1);
        }

        @Test
        void olderVersion_callsListTools() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(true));
            engine.invoke(
                    Map.of("userFields", Map.of("query", "hello", "extra_field", "x")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            assertThat(stubClient.listToolsCalls()).isEqualTo(1);
            assertThat(stubClient.callToolCalls()).isEqualTo(1);
        }

        @Test
        void coreExtractedTextString_restoredToContentList() {
            // #426: core McpClient.callTool (0.1.16 flattenToolTextContent / 0.1.17
            // extractMcpToolResultContent) returns CallToolResult.content already flattened
            // to the text string; the engine restores it to the standard content part list.
            stubClient = new RecordingMcpClient(null, (name, args) -> "mcp-canary");
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> result =
                    engine.invoke(Map.of("userFields", Map.of("query", "mcp-check")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get("userFields");
            assertThat(uf).containsEntry("isError", false);
            assertThat(uf.get("content"))
                    .isEqualTo(List.of(Map.of("type", "text", "text", "mcp-canary")));
        }

        @Test
        void multiTextPartFlattenedByCoreKeepsFullText() {
            // #426 评审补充：core 0.1.16 flattenToolTextContent 对多 text part 返回
            // String.join("\n", parts)（part 边界在 core 层已合并，不可还原）；
            // 引擎保底为单个 text part，全部文本无损保留——0.1.16 线的最大保真契约。
            stubClient = new RecordingMcpClient(null,
                    (name, args) -> "first part text" + "\n" + "second part text");
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> result =
                    engine.invoke(Map.of("userFields", Map.of("query", "mcp-check")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get("userFields");
            assertThat(uf).containsEntry("isError", false);
            List<?> content = (List<?>) uf.get("content");
            assertThat(content).hasSize(1);
            assertThat(((Map<?, ?>) content.get(0)).get("type")).isEqualTo("text");
            // 两个 part 的文本均完整保留（不丢内容）
            String text = String.valueOf(((Map<?, ?>) content.get(0)).get("text"));
            assertThat(text).contains("first part text").contains("second part text");
        }

        @Test
        void structuredResultMapKeepsPartListIntact() {
            // #426 评审补充：core 0.1.16 flatten 为 null（无 text part）时原始
            // CallToolResult result Map 完整透传（{"result": {content: [...], ...}}），
            // convertMcpResult 走 content 键路径——part 列表逐项完整保留，不 flatten。
            Map<String, Object> part1 = new LinkedHashMap<>();
            part1.put("type", "text");
            part1.put("text", "structured part 1");
            Map<String, Object> part2 = new LinkedHashMap<>();
            part2.put("type", "text");
            part2.put("text", "structured part 2");
            Map<String, Object> callToolResult = new LinkedHashMap<>();
            callToolResult.put("content", List.of(part1, part2));
            callToolResult.put("isError", false);
            stubClient = new RecordingMcpClient(null, (name, args) -> callToolResult);
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> result =
                    engine.invoke(Map.of("userFields", Map.of("query", "mcp-check")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get("userFields");
            assertThat(uf).containsEntry("isError", false);
            // part 边界完整：两个 part 原样进入 userFields.content
            assertThat(uf.get("content")).isEqualTo(List.of(part1, part2));
        }

        @Test
        void stdio_returnsDefaultWithoutClient() {
            Map<String, Object> conf = makeConf(false);
            conf.put("type", "stdio");
            FlowMcpEngine engine = engine();
            engine.init(conf);
            Map<String, Object> result =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "t")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get("userFields");
            assertThat(String.valueOf(uf.get("content"))).contains("not contain mcp api");
            assertThat(uf).containsEntry("isError", false);
        }
    }

    @Nested
    class FormatAndValidate {
        @Test
        void formatOutputs_list() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> out = engine.formatApiOutputs(Map.of(
                    "errCode",
                    0,
                    "data",
                    List.of(Map.of("type", "text", "text", "mock mcp response")),
                    "errMessage",
                    "success"));
            assertThat(out).containsEntry("isError", false);
            assertThat(out.get("content")).isInstanceOf(List.class);
        }

        @Test
        void formatOutputs_dict() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> out = engine.formatApiOutputs(
                    Map.of("errCode",
                            0, "data", Map.of("structured_key", "structured_value"), "errMessage", "success"));
            assertThat(out).containsEntry("structured_key", "structured_value");
        }

        @Test
        void formatOutputs_none() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("errCode", 0);
            data.put("data", null);
            data.put("errMessage", "success");
            assertThat(engine.formatApiOutputs(data)).isEqualTo(Map.of("content", List.of(), "isError", false));
        }

        @Test
        void formatOutputs_stringThrowsOutputsTypeError() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            // L1#9: String data aligns with oracle OUTPUTS_TYPE_ERROR (no text wrap).
            assertThatThrownBy(
                            () ->
                                    engine.formatApiOutputs(
                                            Map.of(
                                                    "errCode",
                                                    0,
                                                    "data",
                                                    "mcp-canary",
                                                    "errMessage",
                                                    "success")))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void formatOutputs_unexpectedType() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            assertThatThrownBy(() -> engine.formatApiOutputs(Map.of("errCode", 0, "data", Integer.valueOf(42))))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void formatApiInputs_ok() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            assertThat(engine.formatApiInputs(Map.of("query", "hello"))).isEqualTo(Map.of("query", "hello"));
        }

        @Test
        void formatApiInputs_unknownParam() {
            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            assertThatThrownBy(() -> engine.formatApiInputs(Map.of("unknown_param", "v")))
                    .isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void validate_unsupportedType() {
            Map<String, Object> conf = makeConf(false);
            conf.put("type", "unsupported");
            assertThatThrownBy(() -> new FlowMcpEngine("n1").init(conf)).isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void validate_missingUrl() {
            Map<String, Object> conf = makeConf(false);
            conf.remove("url");
            assertThatThrownBy(() -> new FlowMcpEngine("n1").init(conf)).isInstanceOf(NodeExecutionException.class);
        }

        @Test
        void validate_missingToolName() {
            Map<String, Object> conf = makeConf(false);
            conf.remove("tool_name");
            assertThatThrownBy(() -> new FlowMcpEngine("n1").init(conf)).isInstanceOf(NodeExecutionException.class);
        }

        /**
         * M2 (#406): boolean arguments follow Python {@code bool()} — {@code "false"} and
         * {@code "0"} are truthy, only the empty string, numeric zero and {@code None} are false.
         */
        @Test
        void booleanArgumentUsesPythonTruthiness() {
            assertThat(TypeTransform.transform("false", "boolean", "flag")).isEqualTo(true);
            assertThat(TypeTransform.transform("0", "boolean", "flag")).isEqualTo(true);
            assertThat(TypeTransform.transform("", "boolean", "flag")).isEqualTo(false);
            assertThat(TypeTransform.transform(0, "boolean", "flag")).isEqualTo(false);
            assertThat(TypeTransform.transform(2, "boolean", "flag")).isEqualTo(true);
            assertThat(TypeTransform.transform(null, "boolean", "flag")).isEqualTo(false);
        }
    }

    @Nested
    class RuntimeAuth {
        @Test
        void runtimeAuthInjectedAndPoppedFromCallArgs() {
            Map<String, Object> global = new LinkedHashMap<>();
            global.put(
                    "runtime_auth_headers",
                    Map.of(
                            "mock_tool",
                            Map.of("X-Custom-Auth", "token123"),
                            "default",
                            Map.of("X-Default", "default_token")));
            com.openjiuwen.core.session.internal.WorkflowSession wf =
                    new com.openjiuwen.core.session.internal.WorkflowSession(
                            "wf",
                            null,
                            "sess",
                            com.openjiuwen.core.session.state.InMemoryState.create(null, global, null, null, null),
                            null);
            NodeSessionApi session =
                    new NodeSessionApi(new com.openjiuwen.core.session.internal.NodeSession(wf, "n1"));

            FlowMcpEngine engine = engine();
            engine.init(makeConf(false));
            engine.invoke(Map.of("userFields", Map.of("query", "hello")), session, null);

            assertThat(stubClient.lastCallArguments()).doesNotContainKey(FlowMcpEngine.JIUWEN_RUNTIME_KWARGS);
            assertThat(stubClient.lastCallArguments()).containsEntry("query", "hello");
        }
    }

    @Test
    void mcpErrors_transmitStatusCodeThroughRecovery() {
        // Python build_mcp_error: the FlowMcpStatusCode code must reach the recovery artifact.
        NodeExecutionException failure = FlowMcpErrors.of(
                "mcp1", FlowMcpStatusCode.WORKFLOW_MCP_UNSUPPORTED_TYPE_ERROR, Map.of("mcp_type", "ws"));
        assertThat(failure.errorCode()).isEqualTo(FlowMcpStatusCode.WORKFLOW_MCP_UNSUPPORTED_TYPE_ERROR.code());

        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.mcp");
        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(failure, cfg);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) recovered.get("errorBody");
        assertThat(body).containsEntry("errorCode", 101870);
    }

    @Test
    void errCodeEnvelopeFailure_transmitsErrorCodeThroughRecovery() {
        // ensureMcpSuccess keeps the envelope errCode (Python flow_api parity surface).
        NodeExecutionException failure = catchThrowableOfType(
                () -> engine().formatApiOutputs(Map.of("errCode", 105001, "errMessage", "internal error")),
                NodeExecutionException.class);
        assertThat(failure).isNotNull();
        assertThat(failure.errorCode()).isEqualTo(105001);

        ExceptionProcessConfig cfg = ExceptionProcessConfig.parse(
                Map.of("exceptionProcess", Map.of("handleType", "defaultOutputs", "defaultOutputs", Map.of())),
                "jiuwen.mcp");
        Map<String, Object> recovered = ExceptionRecovery.handleDefaultOutputs(failure, cfg);
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) recovered.get("errorBody");
        assertThat(body).containsEntry("errorCode", 105001);
    }
}
