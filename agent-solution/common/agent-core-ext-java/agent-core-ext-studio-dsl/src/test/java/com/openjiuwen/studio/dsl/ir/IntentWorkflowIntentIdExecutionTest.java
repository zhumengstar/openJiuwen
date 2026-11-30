/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.controller.ControllerMode;
import com.openjiuwen.studio.dsl.controller.common.ActionAfterCompletionType;
import com.openjiuwen.studio.dsl.controller.common.WorkflowType;
import com.openjiuwen.studio.dsl.controller.config.ControllerConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationConfig;
import com.openjiuwen.studio.dsl.controller.config.IntentIdentificationMethod;
import com.openjiuwen.studio.dsl.controller.config.WorkflowConfig;
import com.openjiuwen.studio.dsl.controller.context.ContextManager;
import com.openjiuwen.studio.dsl.controller.context.NodeExecutionInfo;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.controller.context.WorkflowStatus;
import com.openjiuwen.studio.dsl.controller.workflow.ControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowGraphControllerWorkflowExecutor;
import com.openjiuwen.studio.dsl.controller.workflow.WorkflowRun;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionLlmDetector;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.multiagent.core.StreamData;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * #439 regression on the real Studio-exported intent workflow (demo bundle
 * {@code 62e729c3}, the same IR the SIT E16 mounts): the End node declares
 * {@code intent_id} only in {@code outputs.userFields} while {@code inputs.userFields}
 * is empty, so without the {@code #end_} input injection the end result never carries
 * {@code intent_id} and the controller falls back to fine-grained LLM detection
 * (E16: Default workflow executed instead of the intent-routed Normal).
 *
 * <p>Executes the real Python code nodes ({@code exec_env=local}) — requires python3.</p>
 *
 * @since 0.1.3
 */
class IntentWorkflowIntentIdExecutionTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String FIXTURE = "/ir_fixtures/intent_workflow_62e729c3.json";
    private static boolean pythonAvailable;

    @BeforeAll
    static void checkPython() throws Exception {
        try {
            Process process = new ProcessBuilder("python3", "-c", "print(1)").start();
            try (java.io.InputStream out = process.getInputStream();
                    java.io.InputStream err = process.getErrorStream()) {
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                pythonAvailable = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
            }
        } catch (IOException ex) {
            pythonAvailable = false;
        }
    }

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                // Controlled model endpoint parity (SIT E16): fixed classification answer.
                return new AssistantMessage("{\"class\": \"理财\"}");
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                // The fixture LLM declares configs.stream=true, so Python (and the aligned
                // assembler) registers the STREAM ability and this path is the one executed.
                AssistantMessageChunk body = new AssistantMessageChunk();
                body.setContent("{\"class\": \"理财\"}");
                AssistantMessageChunk terminal = new AssistantMessageChunk();
                terminal.setContent("");
                terminal.setFinishReason("stop");
                return List.of(body, terminal).iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void realIntentWorkflowEndCarriesIntentId() throws Exception {
        assumeTrue(pythonAvailable, "python3 not available");
        Map<String, Object> ir = fixture();
        Workflow workflow = assemble(ir);

        WorkflowSession session =
                new WorkflowSession("wf-intent-62e729c3", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "帮我做A"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = endUserFields(out.getResult());
        // class_mapping {"其他":"1","理财":"2","贷款":"3"} → 理财 → "2"；End 声明 type=integer
        // 时数值被强转为 2L，路由侧 String.valueOf 归一，故按字符串断言。
        assertThat(String.valueOf(fields.get("intent_id")))
                .as("real intent workflow end must lift outputs-declared intent_id (#439)")
                .isEqualTo("2");
    }

    @Test
    void executorWorkflowEndFrameCarriesIntentId() throws Exception {
        // 与 WorkflowHandler.streamExecuteWorkflowForIntentDetection 同路径：executor 帧流
        // 的 {type:"workflow_end", data.user_fields} 必须携带 intent_id（SIT E16 消费点）。
        assumeTrue(pythonAvailable, "python3 not available");
        Map<String, Object> ir = fixture();
        WorkflowContext context =
                new WorkflowContext(
                        "wf-intent-62e729c3",
                        "intent-62e729c3",
                        "",
                        WorkflowStatus.PENDING,
                        new NodeExecutionInfo(),
                        ir,
                        Map.of(),
                        ActionAfterCompletionType.WAITING_USER_INPUT,
                        null,
                        WorkflowType.INTENT,
                        "iwf-1",
                        null,
                        null);
        WorkflowGraphControllerWorkflowExecutor executor =
                new WorkflowGraphControllerWorkflowExecutor(
                        // 真实 IR 装配 + 测试 LLM 桥接（等价 host 的 IrWorkflowGraphAssembler 委托）
                        ctx -> assemble(ir),
                        null);
        WorkflowRun run = executor.createRun(context, "conv-1");
        // 控制器真实信封（prepareIntentWorkflowInput 同构）：intents/messages 走
        // workflow_req_params.global_variables，与 SIT E16 的调用形态一致。
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", "帮我做A");
        input.put(
                "workflow_req_params",
                Map.of(
                        "global_variables",
                        Map.of(
                                "intents",
                                List.of(
                                        Map.of("id", "1", "name", "意图不明"),
                                        Map.of("id", "2", "name", "normal-a")),
                                "messages",
                                List.of(Map.of("role", "user", "content", "帮我做A")))));

        Iterator<Object> frames = run.astream(input);
        Map<String, Object> result = new LinkedHashMap<>();
        while (frames.hasNext()) {
            Object item = frames.next();
            if (item instanceof Map<?, ?> frame
                    && "workflow_end".equals(frame.get("type"))
                    && frame.get("data") instanceof Map<?, ?> data
                    && data.get("user_fields") instanceof Map<?, ?> uf) {
                uf.forEach((k, v) -> result.put(String.valueOf(k), v));
            }
        }
        assertThat(String.valueOf(result.get("intent_id")))
                .as("executor workflow_end frame must carry intent_id for the controller (#439)")
                .isEqualTo("2");
    }

    private static Workflow assemble(Map<String, Object> ir) {
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("wf-intent-62e729c3")
                        .buildContext(StudioEngineTestSupport.context("wf-intent-62e729c3"))
                        .modelMapping(modelMapping(ir))
                        .build());
    }

    @Test
    void controllerRoutesIntentWorkflowResultToNormalWorkflow() throws Exception {
        // SIT E16 完整复刻：ControllerMode + 真实图执行器 + 真实意图工作流（62e729c3）+
        // Normal A。命中意图后必须真正执行 Normal A（而非回落细粒度 LLM / Default）。
        assumeTrue(pythonAvailable, "python3 not available");
        ControllerConfig config = intentControllerConfig(fixture(), normalAIr());
        ContextManager cm = new ContextManager(config);

        AtomicInteger normalARuns = new AtomicInteger();
        AtomicInteger detectionLlmCalls = new AtomicInteger();
        IntentDetectionLlmDetector.ModelInvoker llm = messages -> {
            detectionLlmCalls.incrementAndGet();
            return "{\"class\": \"理财\"}";
        };
        ControllerMode mode = new ControllerMode(config, cm, llm, countingExecutor(normalARuns));

        drain(mode.stream("帮我做A", controllerRuntime("conv-e16")));

        assertThat(normalARuns.get())
                .as("intent workflow intent_id=2 must route to Normal A and execute it (#439)")
                .isEqualTo(1);
        assertThat(detectionLlmCalls.get())
                .as("coarse-grained hit must not fall back to fine-grained LLM detection")
                .isZero();
    }

    @Test
    void singleRoundWithRequiredParamStopsAtControllerAsk() throws Exception {
        // E16 观测形态复刻：意图命中 Normal A 后，Normal A 声明必填 city 未提供 →
        // 控制器先追问（CONTROLLER_ASK / INPUT_REQUIRED），工作流不执行；本轮唯一
        // 额外 LLM 调用是参数提取的 history pass（SIT 日志中的"兜底 LLM 调用"）。
        assumeTrue(pythonAvailable, "python3 not available");
        ControllerConfig config = intentControllerConfig(fixture(), normalAIrWithRequiredCity());
        ContextManager cm = new ContextManager(config);

        AtomicInteger normalARuns = new AtomicInteger();
        AtomicInteger llmCalls = new AtomicInteger();
        IntentDetectionLlmDetector.ModelInvoker llm = messages -> {
            llmCalls.incrementAndGet();
            return "{\"class\": \"理财\"}"; // SIT 受控模型：对所有 prompt 固定响应
        };
        ControllerMode mode = new ControllerMode(config, cm, llm, countingExecutor(normalARuns));

        List<Object> frames = drain(mode.stream("帮我做A", controllerRuntime("conv-e16-single")));

        assertThat(normalARuns.get())
                .as("missing-param ask happens before execution — Normal A must not run")
                .isZero();
        assertThat(frames)
                .as("controller must ask for the missing city (question stream 1206)")
                .anyMatch(item -> item instanceof StreamData data && data.getCode() == 1206);
        assertThat(llmCalls.get())
                .as("single extra LLM call in this round = questioner history-pass extraction")
                .isEqualTo(1);
    }

    /**
     * Controller config with the intent workflow (configName {@code iwf-1}) mounted plus one
     * Normal workflow (configName {@code normal-a}).
     *
     * @param intentIr intent workflow IR
     * @param normalAIr Normal workflow IR
     * @return controller config
     */
    private static ControllerConfig intentControllerConfig(
            Map<String, Object> intentIr, Map<String, Object> normalAIr) {
        ControllerConfig config = new ControllerConfig();
        config.setTaskId("task-1");
        config.setMaxIterations(5);
        WorkflowConfig intentWf = new WorkflowConfig();
        intentWf.setConfigName("iwf-1");
        intentWf.setWorkflowIr(intentIr);
        config.getIntentWorkflows().add(intentWf);
        WorkflowConfig normalA = new WorkflowConfig();
        normalA.setConfigName("normal-a");
        normalA.setWorkflowIr(normalAIr);
        config.getWorkflows().add(normalA);
        IntentIdentificationConfig intentConfig = new IntentIdentificationConfig();
        intentConfig.setMethod(IntentIdentificationMethod.WORKFLOW);
        intentConfig.setId("iwf-1");
        config.setIntentIdentification(intentConfig);
        return config;
    }

    /**
     * Real graph executor over test-assembled IR, wrapping a counter for Normal A runs.
     *
     * @param normalARuns Normal A createRun counter
     * @return counting executor
     */
    private static ControllerWorkflowExecutor countingExecutor(AtomicInteger normalARuns) {
        ControllerWorkflowExecutor real = new WorkflowGraphControllerWorkflowExecutor(
                ctx -> StudioIrSdk.loadWorkflow(
                        ctx.getWorkflowIr(),
                        IrAssembleContext.builder()
                                .workflowId(ctx.getWorkflowId())
                                .buildContext(StudioEngineTestSupport.context(ctx.getWorkflowId()))
                                .modelMapping(modelMapping(ctx.getWorkflowIr()))
                                .build()),
                null);
        return new ControllerWorkflowExecutor() {
            @Override
            public WorkflowRun createRun(WorkflowContext context, String conversationId) {
                if ("normal-a".equals(context.getWorkflowName())) {
                    normalARuns.incrementAndGet();
                }
                return real.createRun(context, conversationId);
            }

            @Override
            public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
                return real.resumeRun(context, conversationId, checkpoint);
            }
        };
    }

    private static Map<String, Object> controllerRuntime(String conversationId) {
        return Map.of(
                "runtime_context",
                Map.of("conversation_id", conversationId,
                        "agent_workflow_context", Map.of("workflow_req_params", Map.of())));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalAIrWithRequiredCity() {
        Map<String, Object> ir = normalAIr();
        List<Map<String, Object>> components = new ArrayList<>();
        for (Object compObj : (List<?>) ir.get("components")) {
            Map<String, Object> comp = (Map<String, Object>) compObj;
            if ("node_start".equals(comp.get("id"))) {
                Map<String, Object> cityField = new LinkedHashMap<>();
                cityField.put("id", "city");
                cityField.put("type", "String");
                cityField.put("required", true);
                cityField.put("description", "城市");
                Map<String, Object> replaced = new LinkedHashMap<>(comp);
                replaced.put("configs", Map.of("userFields", Map.of("inputs", List.of(cityField))));
                replaced.put("inputs", Map.of("userFields", Map.of("city", "")));
                components.add(replaced);
            } else {
                components.add(comp);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>(ir);
        out.put("components", components);
        return out;
    }

    private static List<Object> drain(Iterator<Object> iterator) {
        List<Object> frames = new ArrayList<>();
        while (iterator.hasNext()) {
            frames.add(iterator.next());
        }
        return frames;
    }

    /**
     * Minimal executable Normal workflow (start → code canary → end).
     *
     * @return IR map
     */
    private static Map<String, Object> normalAIr() {
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("id", "node_start");
        start.put("type", "jiuwen.start");
        start.put("configs", Map.of());
        start.put("inputs", Map.of());
        start.put("outputs", Map.of("systemFields", Map.of("query", "")));

        Map<String, Object> code = new LinkedHashMap<>();
        code.put("id", "node_code");
        code.put("type", "jiuwen.code");
        code.put(
                "configs",
                Map.of(
                        "language", "python",
                        "exec_env", "local",
                        "code", "def main(args):\n    return {'raw_output': 'NORMAL-A-CANARY'}\n"));
        code.put("inputs", Map.of());
        code.put("outputs", Map.of("userFields", Map.of("raw_output", "")));

        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode", "directResponse",
                        "responseTemplate", "{{result}}",
                        "isStreamOut", false,
                        "userFields", Map.of("inputs", List.of(), "outputs", List.of())));
        end.put("inputs", Map.of("userFields", Map.of("result", "${node_code.userFields.raw_output}")));
        end.put("outputs", Map.of("userFields", Map.of()));

        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-normal-a");
        ir.put("workflowName", "normal-a");
        ir.put("components", List.of(start, code, end));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", "node_code")),
                        Map.of(
                                "source", Map.of("componentId", "node_code"),
                                "target", Map.of("componentId", "node_end"))));
        return ir;
    }

    private static IrModelMapping modelMapping(Map<String, Object> ir) {
        return IrModelMapping.filledPlaceholders(
                IrModelMapping.collectModelNames(ir), "http://127.0.0.1:9", "k");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fixture() throws Exception {
        try (InputStream in = IntentWorkflowIntentIdExecutionTest.class.getResourceAsStream(FIXTURE)) {
            assertThat(in).as("fixture %s on classpath", FIXTURE).isNotNull();
            Map<String, Object> ir = MAPPER.readValue(in, new TypeReference<Map<String, Object>>() {});
            ir.put("workflowId", "wf-intent-62e729c3");
            ir.put("workflowName", "intent-62e729c3");
            return ir;
        }
    }

    /**
     * Extract the end userFields from an {@code invoke} result: this workflow's end rides the
     * {@code end node stream} chunk list (last payload wins), but plain result maps are also
     * accepted.
     *
     * @param result workflow invoke result (chunk list or result map)
     * @return end userFields (possibly empty)
     */
    private static Map<String, Object> endUserFields(Object result) {
        if (result instanceof List<?> list) {
            Map<String, Object> fields = new LinkedHashMap<>();
            for (Object item : list) {
                if (item instanceof OutputSchema output
                        && output.getPayload() instanceof Map<?, ?> payload
                        && payload.get("userFields") instanceof Map<?, ?> uf) {
                    fields.clear();
                    uf.forEach((k, v) -> fields.put(String.valueOf(k), v));
                }
            }
            return fields;
        }
        if (result instanceof Map<?, ?> map && map.get("userFields") instanceof Map<?, ?> uf) {
            Map<String, Object> fields = new LinkedHashMap<>();
            uf.forEach((k, v) -> fields.put(String.valueOf(k), v));
            return fields;
        }
        return new LinkedHashMap<>();
    }
}
