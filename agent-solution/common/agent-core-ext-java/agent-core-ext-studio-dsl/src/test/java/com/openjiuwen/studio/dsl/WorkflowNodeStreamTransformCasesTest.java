/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine.StreamMetadata;
import com.openjiuwen.studio.dsl.flowstreamtransform.FlowStreamTransformEngine;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrAssembleTopologySnapshot;
import com.openjiuwen.studio.dsl.ir.IrDeclarationFidelity;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowStreamTransformNode;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Java port of {@code jiuwen/test/cases/workflow_node/test_flow_stream_transform.py}.
 *
 * <p>Async Python specifics are mapped to JVM {@link Iterable}/{@link java.util.Iterator} streams
 * and {@link NodeSessionApi#writeStream(Object)}.
 *
 * @since 2026-08-25
 */

class WorkflowNodeStreamTransformCasesTest {
private static Map<String, Object> baseTransformer() {
        return Map.of(
                "frame_template",
                Map.of("result", "{{value}}"),
                "variables",
                List.of(Map.of("name", "value", "src_path", "input")));
    }

    private static Map<String, Object> conf(Map<String, Object> extra) {
        Map<String, Object> c = new HashMap<>();
        c.put("transformer", baseTransformer());
        if (extra != null) {
            c.putAll(extra);
        }
        return c;
    }

    private ComponentExecutable create(String id, Map<String, Object> configs) {
        return FlowStreamTransformNode.fromConfigs("id", configs);
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeMap(Object out) {
        return (Map<String, Object>) out;
    }

    // --- TestFlowStreamTransformInit ---

    @Nested
    class InitCases {
        @Test
        void initWithValidConfig() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(Map.of("userFields", Map.of()), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
            verify(session, never()).writeStream(any());
        }

        @Test
        void initWithUserFieldsConfig() {
            Map<String, Object> configs = conf(Map.of(
                    "userFields",
                    Map.of(
                            "inputs", List.of(Map.of("id", "custom_input")),
                            "outputs", List.of(Map.of("id", "custom_output")))));
            ComponentExecutable exec = create("st1", configs);
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> stream = List.of(Map.of("input", "test"));
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("custom_input", stream)), session, null));
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(uf).containsKey("custom_output");
        }

        @Test
        void initWithInvalidTransformerConfig() {
            assertThatThrownBy(() -> create("st1", Map.of("transformer", "not_a_dict")))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("'transformer' must be a dict")
                    .hasMessageContaining("pythonErrorCode=" + FlowStreamTransformEngine.CONFIG_ERROR);
        }

        @Test
        void initWithEmptyTransformerConf() {
            ComponentExecutable exec = create("st1", Map.of());
            NodeSessionApi session = mock(NodeSessionApi.class);
            // empty transformer conf: init OK, invoke fails on from_dict
            assertThatThrownBy(() ->
                            exec.invoke(
                                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "x")))),
                                    session,
                                    null))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("pythonErrorCode=" + FlowStreamTransformEngine.TRANSFORMER_CONFIG_ERROR);
        }
    }

    // --- TestFlowStreamTransformInvoke ---

    @Nested
    class InvokeCases {
        @Test
        void invokeWithNoneStream() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(Map.of("userFields", Map.of()), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
            verify(session, never()).writeStream(any());
        }

        @Test
        void invokeWithNonAsyncIterable() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            assertThatThrownBy(() ->
                            exec.invoke(
                                    Map.of("userFields", Map.of("_input", "not_async_iterable")),
                                    session,
                                    null))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(e -> {
                        if (!(e instanceof NodeExecutionException ne)) {
                            throw new AssertionError("expected NodeExecutionException");
                        }
                        assertThat(ne.causeCode()).isEqualTo(NodeCauseCode.NODE_INVOKE_FAILED);
                    });
            assertThatThrownBy(() ->
                            exec.invoke(
                                    Map.of("userFields", Map.of("_input", "not_async_iterable")),
                                    session,
                                    null))
                    .hasMessageContaining("pythonErrorCode=" + FlowStreamTransformEngine.INPUT_INVALID);
        }

        @Test
        void invokeWithValidStream() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> stream = List.of(Map.of("input", "test1"), Map.of("input", "test2"));
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", stream)), session, null));
            assertThat(result).containsKey(FlowStreamTransformEngine.USER_FIELDS);
            verify(session, times(2)).writeStream(any());
        }
    }

    // --- TestFlowStreamTransformStreaming ---

    @Nested
    class StreamingCases {
        @Test
        void streamingOutputFormat() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> stream = List.of(Map.of("input", "test1"), Map.of("input", "test2"));
            exec.invoke(Map.of("userFields", Map.of("_input", stream)), session, null);

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session, times(2)).writeStream(captor.capture());
            List<Object> calls = captor.getAllValues();
            assertThat(calls.get(0)).isInstanceOf(OutputSchema.class);
            if (!(calls.get(0) instanceof OutputSchema first)) {
                throw new AssertionError("expected OutputSchema");
            }

            assertThat(first.getType()).isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_PARTIAL_CONTENT);
            assertThat(first.getIndex()).isEqualTo(0);
            if (!(calls.get(1) instanceof OutputSchema second)) {
                throw new AssertionError("expected OutputSchema");
            }

            assertThat(second.getType()).isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_MESSAGE_END);
            assertThat(second.getIndex()).isEqualTo(1);
        }

        @Test
        void streamingWithMetadata() {
            Map<String, Object> configs = conf(Map.of(
                    "node_id", "custom_node_id",
                    "node_type", "CustomType",
                    "node_name", "Custom Node"));
            ComponentExecutable exec = create("st1", configs);
            NodeSessionApi session = mock(NodeSessionApi.class);
            exec.invoke(Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test")))), session, null);

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session, times(1)).writeStream(captor.capture());
            if (!(captor.getValue() instanceof OutputSchema call)) {
                throw new AssertionError("expected OutputSchema");
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> payload = (Map<String, Object>) call.getPayload();
            assertThat(payload)
                    .containsEntry("node_id", "custom_node_id")
                    .containsEntry("node_type", "CustomType")
                    .containsEntry("node_name", "Custom Node");
        }
    }

    // --- TestFlowStreamTransformInputFormats ---

    @Nested
    class InputFormatCases {
        @Test
        void dictInputFormat() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test_value")))),
                    session,
                    null));
            assertThat(result).containsKey(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isInstanceOf(Map.class);
        }

        @Test
        void jsonStringInputFormat() throws Exception {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            String json = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("input", "test_value"));
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", List.of(json))), session, null));
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isNotNull();
        }

        @Test
        void sseFormatInput() throws Exception {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            String json = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("input", "test_value"));
            Map<String, Object> result = invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of("data: " + json))), session, null));
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isNotNull();
        }

        @Test
        void bytesInputFormat() throws Exception {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            byte[] bytes = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("input", "test_value"))
                    .getBytes(StandardCharsets.UTF_8);
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", List.of(bytes))), session, null));
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isNotNull();
        }

        @Test
        void parseJsonStringsDisabled() throws Exception {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", false)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            String json = new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(Map.of("input", "test_value"));
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", List.of(json))), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
            verify(session, never()).writeStream(any());
        }
    }

    // --- TestFlowStreamTransformErrorHandling ---

    @Nested
    class ErrorHandlingCases {
        @Test
        void invalidTransformerConfigError() {
            ComponentExecutable exec = create("st1", Map.of("transformer", mapOfNullFrameTemplate()));
            NodeSessionApi session = mock(NodeSessionApi.class);
            assertThatThrownBy(() ->
                            exec.invoke(
                                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test")))),
                                    session,
                                    null))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining(
                            "pythonErrorCode=" + FlowStreamTransformEngine.TRANSFORMER_CONFIG_ERROR);
        }

        private static Map<String, Object> mapOfNullFrameTemplate() {
            Map<String, Object> t = new HashMap<>();
            t.put("frame_template", null);
            return t;
        }
    }

    // --- TestGetDataOfStreamingWithMetadata ---

    @Nested
    class MetadataHelperCases {
        @Test
        void basicOutput() {
            StreamMetadata metadata =
                    new StreamMetadata("test_node_id", "StreamTransform", "Test Stream Transform", false);
            Map<String, Object> result =
                    FlowStreamTransformEngine.getDataOfStreamingWithMetadata("test_answer", metadata, null);
            assertThat(result)
                    .containsEntry("answer", "test_answer")
                    .containsEntry("node_id", "test_node_id")
                    .containsEntry("node_type", "StreamTransform")
                    .containsEntry("node_name", "Test Stream Transform")
                    .containsEntry("should_interrupt", false)
                    .doesNotContainKey("outputs");
        }

        @Test
        void outputWithOutputs() {
            StreamMetadata metadata =
                    new StreamMetadata("test_node_id", "StreamTransform", "Test Stream Transform", false);
            Map<String, Object> result = FlowStreamTransformEngine.getDataOfStreamingWithMetadata(
                    "test_answer", metadata, Map.of("key", "value"));
            assertThat(result).containsKey("outputs");
            @SuppressWarnings("unchecked")
            Map<String, Object> outputs = (Map<String, Object>) result.get("outputs");
            assertThat(outputs.get(FlowStreamTransformEngine.USER_FIELDS)).isEqualTo(Map.of("key", "value"));
        }

        @Test
        void dictAnswer() {
            StreamMetadata metadata =
                    new StreamMetadata("test_node_id", "StreamTransform", "Test Stream Transform", false);
            Map<String, Object> result = FlowStreamTransformEngine.getDataOfStreamingWithMetadata(
                    Map.of("key", "value"), metadata, null);
            assertThat(result.get("answer")).isEqualTo(Map.of("key", "value"));
        }
    }

    // --- TestBuildFlowStreamTransformError ---

    @Nested
    class BuildErrorCases {
        @Test
        void errorCreation() {
            NodeExecutionException error = FlowStreamTransformEngine.buildError(
                    "n1", FlowStreamTransformEngine.CONFIG_ERROR, "Test error message");
            assertThat(error.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
            assertThat(error.getMessage()).contains("Test error message");
            assertThat(error.getMessage())
                    .contains("pythonErrorCode=" + FlowStreamTransformEngine.CONFIG_ERROR);
        }
    }

    // --- TestFlowStreamTransformOutputField ---

    @Nested
    class OutputFieldCases {
        @Test
        void directAssignOutput() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test")))), session, null));
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isInstanceOf(Map.class);
        }

        @Test
        void outputFieldAssignment() {
            Map<String, Object> configs =
                    conf(Map.of("userFields", Map.of("outputs", List.of(Map.of("id", "custom_output")))));
            ComponentExecutable exec = create("st1", configs);
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test")))), session, null));
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(uf).containsKey("custom_output");
        }
    }

    // --- TestFlowStreamTransformCollectTransform (Python test_collect_transform) ---

    @Nested
    class CollectTransformCases {
        @Test
        void collectResolvesTopLevelGeneratorThenEmptyUserFields() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            // Python: top-level AsyncGenerator is joined; no userFields._input → null
            Map<String, Object> result =
                    invokeMap(exec.collect(Map.of("key", List.of("resolved_text")), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
            verify(session, never()).writeStream(any());
        }

        @Test
        void collectWithNullInput() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.collect(null, session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
        }

        @Test
        void transformYieldsPartialThenMessageEnd() {
            ComponentExecutable exec = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> stream =
                    List.of(Map.of("input", "chunk1"), Map.of("input", "chunk2"));
            Iterator<Object> it =
                    exec.transform(Map.of("userFields", Map.of("_input", stream)), session, null);
            List<Object> frames = new ArrayList<>();
            it.forEachRemaining(frames::add);
            assertThat(frames).hasSize(2);
            Object frame0 = frames.get(0);
            Object frame1 = frames.get(1);
            if (!(frame0 instanceof OutputSchema os0) || !(frame1 instanceof OutputSchema os1)) {
                throw new AssertionError("expected OutputSchema frames");
            }
            assertThat(os0.getType())
                    .isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_PARTIAL_CONTENT);
            assertThat(os1.getType())
                    .isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_MESSAGE_END);
            verify(session, never()).writeStream(any());
        }

        @Test
        void parsePythonLiteralDictString() {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<String> stream = List.of("{'input': 'from_literal'}");
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", stream)), session, null));
            assertThat(result.get(FlowStreamTransformEngine.USER_FIELDS)).isInstanceOf(Map.class);
            verify(session).writeStream(any());
        }
    }

    // --- TestFlowStreamTransformWorkflowIntegration (component-chain style) ---

    @Nested
    class WorkflowIntegrationCases {
        @Test
        void componentChainIntegration() {
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Map<String, Object>> streamItems =
                    List.of(Map.of("input", "hello"), Map.of("input", "world"), Map.of("input", "test"));
            Map<String, Object> genResult = Map.of("userFields", Map.of("_input", streamItems));

            ComponentExecutable transformer = create(
                    "flow_stream_transform",
                    conf(Map.of(
                            "node_id", "flow_stream_transform",
                            "node_type", "FlowStreamTransform",
                            "node_name", "Test Flow Stream Transform")));
            Map<String, Object> transformResult = invokeMap(transformer.invoke(genResult, session, null));
            assertThat(transformResult.get(FlowStreamTransformEngine.USER_FIELDS)).isNotNull();

            // StreamCollector analogue
            @SuppressWarnings("unchecked")
            Map<String, Object> collectedUf =
                    (Map<String, Object>) transformResult.get(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(collectedUf).isNotNull();
        }

        @Test
        void componentChainWithJsonStringInput() throws Exception {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            List<String> streamItems = List.of(
                    mapper.writeValueAsString(Map.of("input", "test1")),
                    mapper.writeValueAsString(Map.of("input", "test2")));
            ComponentExecutable transformer = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result =
                    invokeMap(transformer.invoke(Map.of("userFields", Map.of("_input", streamItems)), session, null));
            assertThat(result).containsKey(FlowStreamTransformEngine.USER_FIELDS);
        }

        @Test
        void componentChainWithCustomFields() {
            List<Map<String, Object>> streamItems = List.of(Map.of("data", "item1"), Map.of("data", "item2"));
            Map<String, Object> configs = new HashMap<>();
            configs.put(
                    "transformer",
                    Map.of(
                            "frame_template",
                            Map.of("result", "{{value}}"),
                            "variables",
                            List.of(Map.of("name", "value", "src_path", "data"))));
            configs.put(
                    "userFields",
                    Map.of(
                            "inputs", List.of(Map.of("id", "custom_input")),
                            "outputs", List.of(Map.of("id", "custom_output"))));
            ComponentExecutable transformer = create("st1", configs);
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(transformer.invoke(
                    Map.of("userFields", Map.of("custom_input", streamItems)), session, null));
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(uf).containsKey("custom_output");
        }

        @Test
        void componentChainEmptyStream() {
            ComponentExecutable transformer = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(transformer.invoke(
                    Map.of("userFields", Map.of("_input", List.of())), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
        }

        @Test
        void componentChainStreamingOutput() {
            List<Map<String, Object>> streamItems =
                    List.of(Map.of("input", "chunk1"), Map.of("input", "chunk2"), Map.of("input", "chunk3"));
            ComponentExecutable transformer = create("st1", conf(null));
            NodeSessionApi session = mock(NodeSessionApi.class);
            transformer.invoke(Map.of("userFields", Map.of("_input", streamItems)), session, null);

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session, times(3)).writeStream(captor.capture());
            List<Object> calls = captor.getAllValues();
            Object c0 = calls.get(0);
            Object c1 = calls.get(1);
            Object c2 = calls.get(2);
            if (!(c0 instanceof OutputSchema os0)
                    || !(c1 instanceof OutputSchema os1)
                    || !(c2 instanceof OutputSchema os2)) {
                throw new AssertionError("expected OutputSchema stream frames");
            }
            assertThat(os0.getType())
                    .isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_PARTIAL_CONTENT);
            assertThat(os1.getType())
                    .isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_PARTIAL_CONTENT);
            assertThat(os2.getType())
                    .isEqualTo(FlowStreamTransformEngine.STREAM_TYPE_MESSAGE_END);
        }

        @Test
        void componentChainWithMetadataPropagation() {
            Map<String, Object> configs = conf(Map.of(
                    "node_id", "custom_node_id",
                    "node_type", "CustomType",
                    "node_name", "Custom Node Name"));
            ComponentExecutable transformer = create("st1", configs);
            NodeSessionApi session = mock(NodeSessionApi.class);
            transformer.invoke(
                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "test")))), session, null);
            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session).writeStream(captor.capture());
            @SuppressWarnings("unchecked")
            Object cap = captor.getValue();
            if (!(cap instanceof OutputSchema osCap)) {
                throw new AssertionError("expected OutputSchema");
            }
            Map<String, Object> payload = (Map<String, Object>) osCap.getPayload();
            assertThat(payload)
                    .containsEntry("node_id", "custom_node_id")
                    .containsEntry("node_type", "CustomType")
                    .containsEntry("node_name", "Custom Node Name");
        }

        @Test
        void componentChainWithSseFormatInput() throws Exception {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            List<String> streamItems = List.of(
                    "data: " + mapper.writeValueAsString(Map.of("input", "test1")),
                    "data: " + mapper.writeValueAsString(Map.of("input", "test2")));
            ComponentExecutable transformer = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result =
                    invokeMap(transformer.invoke(Map.of("userFields", Map.of("_input", streamItems)), session, null));
            assertThat(result).containsKey(FlowStreamTransformEngine.USER_FIELDS);
        }

        @Test
        void componentChainWithBytesInput() throws Exception {
            var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
            List<byte[]> streamItems = List.of(
                    mapper.writeValueAsString(Map.of("input", "test1")).getBytes(StandardCharsets.UTF_8),
                    mapper.writeValueAsString(Map.of("input", "test2")).getBytes(StandardCharsets.UTF_8));
            ComponentExecutable transformer = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result =
                    invokeMap(transformer.invoke(Map.of("userFields", Map.of("_input", streamItems)), session, null));
            assertThat(result).containsKey(FlowStreamTransformEngine.USER_FIELDS);
        }
    }

    // --- M32 (issue #406): unparsable frames are skipped, Python literal_eval parity ---

    @Nested
    class UnparsableFrameCases {
        @Test
        void unparsableFramesAreSkippedInsteadOfInjectedAsEmptyDict() {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            // Python: literal_eval raises (plain text, trailing garbage) or result is not a dict (list)
            List<Object> stream = List.of(
                    "not a dict",
                    "{\"input\": \"one\"}",
                    "[1,2]",
                    "{\"input\": \"ignored\"} trailing",
                    "{'input': 'two'}",
                    "not a dict");
            invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", stream)), session, null));

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session, times(2)).writeStream(captor.capture());
            List<Object> calls = captor.getAllValues();
            assertThat(answerOf(calls.get(0))).containsEntry("result", "one");
            assertThat(answerOf(calls.get(1))).containsEntry("result", "two");
        }

        @Test
        void mixedQuoteLiteralFrameParses() {
            Map<String, Object> transformer = Map.of(
                    "frame_template", Map.of("result", "{{value}}"),
                    "variables", List.of(Map.of("name", "value", "src_path", "a")));
            ComponentExecutable exec =
                    create("st1", conf(Map.of("parse_json_strings", true, "transformer", transformer)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of("{'a': \"x\"}"))), session, null));

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session).writeStream(captor.capture());
            assertThat(answerOf(captor.getValue())).containsEntry("result", "x");
        }

        @Test
        void pythonLiteralsAreRewrittenOnlyOutsideStrings() {
            Map<String, Object> transformer = Map.of(
                    "frame_template",
                    Map.of("result", "{{value}}", "flag", "{{flag}}", "missing", "{{missing}}"),
                    "variables",
                    List.of(
                            Map.of("name", "value", "src_path", "input"),
                            Map.of("name", "flag", "src_path", "flag"),
                            Map.of("name", "missing", "src_path", "missing")));
            ComponentExecutable exec =
                    create("st1", conf(Map.of("parse_json_strings", true, "transformer", transformer)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            // literal_eval: 'True' stays a string, True/None become bool/None
            String frame = "{'input': 'True', 'flag': True, 'missing': None}";
            invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", List.of(frame))), session, null));

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session).writeStream(captor.capture());
            Map<String, Object> answer = answerOf(captor.getValue());
            assertThat(answer).containsEntry("result", "True").containsEntry("flag", true).containsKey("missing");
            assertThat(answer.get("missing")).isNull();
        }

        @Test
        void lastUnparsableFrameKeepsLastRealFrameAnswer() {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            List<Object> stream = List.of("{\"input\": \"first\"}", "{\"input\": \"second\"}", "not a dict");
            Map<String, Object> result =
                    invokeMap(exec.invoke(Map.of("userFields", Map.of("_input", stream)), session, null));

            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session, times(2)).writeStream(captor.capture());
            List<Object> calls = captor.getAllValues();
            assertThat(answerOf(calls.get(1))).containsEntry("result", "second");
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) result.get(FlowStreamTransformEngine.USER_FIELDS);
            assertThat(uf).containsEntry("result", "second");
        }

        @Test
        void allUnparsableFramesProduceNoOutput() {
            ComponentExecutable exec = create("st1", conf(Map.of("parse_json_strings", true)));
            NodeSessionApi session = mock(NodeSessionApi.class);
            Map<String, Object> result = invokeMap(exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of("not a dict", "[1,2]"))), session, null));
            assertThat(result).containsEntry(FlowStreamTransformEngine.USER_FIELDS, null);
            verify(session, never()).writeStream(any());
        }

        private static Map<String, Object> answerOf(Object call) {
            if (!(call instanceof OutputSchema schema)) {
                throw new AssertionError("expected OutputSchema");
            }
            if (!(schema.getPayload() instanceof Map<?, ?> payload)) {
                throw new AssertionError("expected payload map");
            }
            if (!(payload.get("answer") instanceof Map<?, ?> answer)) {
                throw new AssertionError("expected answer map");
            }
            Map<String, Object> out = new HashMap<>();
            answer.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
    }

    // --- M33 (issue #406): stream frames carry the canonical IR node type ---

    /**
     * Python {@code ir_converter.py:2443-2448} builds {@code WorkflowMetadata(node_type=node["type"])}
     * for {@code jiuwen.streamTransform}, so every emitted frame reports the IR type. Java nodes are
     * built from configs alone, so the assembler records it there.
     */
    @Nested
    class NodeTypeInjectionCases {
        @Test
        void assembledStreamTransformConfigsCarryCanonicalIrNodeType() {
            IrAssembleResult result = StudioIrSdk.loadResult(
                    streamTransformIr(), IrAssembleContext.builder().workflowId("wf-m33-st").build());
            assertThat(result.nodeConfigs().get("node_st"))
                    .containsEntry("node_type", "jiuwen.streamTransform");
        }

        /**
         * The injected {@code node_type} must not break the assembly-vs-IR config fidelity contract.
         * Python feeds the IR type to {@code WorkflowMetadata} without touching configs, so the Java
         * injection has to be mirrored by the fidelity expectation
         * ({@code IrNodeConfigExpectations.expectedProjection}) — this pins that mirror.
         */
        @Test
        void assembledStreamTransformStaysConfigFidelityClean() {
            Map<String, Object> ir = streamTransformIr();
            IrAssembleResult result = StudioIrSdk.loadResult(
                    ir, IrAssembleContext.builder().workflowId("wf-m33-st").build());

            assertThat(result.nodeConfigs().get("node_st"))
                    .containsEntry("node_type", "jiuwen.streamTransform");
            assertThat(IrDeclarationFidelity.diffAgainstIr(
                            IrAssembleTopologySnapshot.from(result, ir), ir))
                    .isEmpty();
        }

        @Test
        void assembledStreamTransformFramesCarryCanonicalIrNodeType() {
            IrAssembleResult result = StudioIrSdk.loadResult(
                    streamTransformIr(), IrAssembleContext.builder().workflowId("wf-m33-st").build());
            ComponentExecutable assembled = FlowStreamTransformNode.fromConfigs(
                    "node_st", result.nodeConfigs().get("node_st"));

            assertThat(nodeTypeOfEmittedFrame(assembled)).isEqualTo("jiuwen.streamTransform");
        }

        @Test
        void directConstructionDefaultsToCanonicalIrNodeType() {
            assertThat(nodeTypeOfEmittedFrame(create("st1", conf(null)))).isEqualTo("jiuwen.streamTransform");
        }

        /**
         * Invoke one transform over a single frame and read {@code node_type} off the emitted frame.
         *
         * @param exec stream-transform component
         * @return emitted payload node type
         */
        private static Object nodeTypeOfEmittedFrame(ComponentExecutable exec) {
            NodeSessionApi session = mock(NodeSessionApi.class);
            exec.invoke(
                    Map.of("userFields", Map.of("_input", List.of(Map.of("input", "chunk")))), session, null);
            ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
            verify(session).writeStream(captor.capture());
            if (!(captor.getValue() instanceof OutputSchema schema)
                    || !(schema.getPayload() instanceof Map<?, ?> payload)) {
                throw new AssertionError("expected OutputSchema with map payload");
            }
            return payload.get("node_type");
        }

        /**
         * start → streamTransform → end (mirrors {@code StreamEdgeTargetGateTest}).
         *
         * @return IR map
         */
        private static Map<String, Object> streamTransformIr() {
            Map<String, Object> configs = new LinkedHashMap<>();
            configs.put(
                    "transformer",
                    Map.of(
                            "frame_template",
                            Map.of("result", "{{value}}"),
                            "variables",
                            List.of(Map.of("name", "value", "src_path", "input"))));
            Map<String, Object> streamTransform = new LinkedHashMap<>();
            streamTransform.put("id", "node_st");
            streamTransform.put("type", "jiuwen.streamTransform");
            streamTransform.put("configs", configs);
            streamTransform.put("inputs", Map.of());
            streamTransform.put("outputs", Map.of("userFields", Map.of("raw_output", "")));

            Map<String, Object> start = new LinkedHashMap<>();
            start.put("id", "node_start");
            start.put("type", "jiuwen.start");
            start.put("configs", Map.of());
            start.put("inputs", Map.of());
            start.put("outputs", Map.of("systemFields", Map.of("query", "")));

            Map<String, Object> end = new LinkedHashMap<>();
            end.put("id", "node_end");
            end.put("type", "jiuwen.end");
            end.put("configs", Map.of(
                    "responseMode", "directResponse",
                    "responseTemplate", "{{result}}",
                    "isStreamOut", false));
            end.put("inputs", Map.of());
            end.put("outputs", Map.of("responseContent", ""));

            Map<String, Object> ir = new LinkedHashMap<>();
            ir.put("schemaVersion", "0.6.0");
            ir.put("workflowVersion", "0.6.0");
            ir.put("workflowId", "wf-m33-st");
            ir.put("components", List.of(start, streamTransform, end));
            ir.put(
                    "connections",
                    List.of(
                            Map.of(
                                    "source",
                                    Map.of("componentId", "node_start"),
                                    "target",
                                    Map.of("componentId", "node_st")),
                            Map.of(
                                    "source",
                                    Map.of("componentId", "node_st"),
                                    "target",
                                    Map.of("componentId", "node_end"))));
            return ir;
        }
    }
}
