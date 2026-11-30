/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.studiodsl.sit.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.application.workflow.WorkflowAgent;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.session.tracer.TraceWorkflowSpan;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.service.adapters.agentcore.agentfw.JiuwenCoreAgentHandler;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;
import com.openjiuwen.studio.dsl.bridge.StudioWorkflowAgentBridge;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleResult;
import com.openjiuwen.studio.dsl.ir.IrAssembleTopologySnapshot;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingConfig;
import com.openjiuwen.studio.dsl.ir.IrCrossCuttingIoTrace;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.ir.StudioDslIoTraceAppLog;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A single hosted handler whose assembled workflow can be explicitly replaced by SIT.
 * Business traffic is always delegated to the stock {@link JiuwenCoreAgentHandler}.
 *
 * <p><b>已知规范偏离（FEAT-031 合规审视 2026-09-15，C7）</b>：docs-java
 * {@code spi/agent-handler.md} 与 {@code api/agent-runtime-java.md} 对基于 agent-core-java 的
 * Agent 要求「用 JiuwenCoreAgentHandler 直接包装、不子类化」。本类是为 SIT 运行期替换 IR 而
 * 存在的测试控制面宿主，不是业务交付形态；其内部 {@link MappedWorkflowAgentHandler} 仍按产品
 * Javadoc 明确开放的子类扩展点覆写 {@code runnerSession}，用于把 {@code llm_extra_configs.model_map}
 * 注入请求级 Session——该注入是 RT-031-04-27/E1b「模型映射执行期合同」的承重通道。
 * 完全去子类化会改动该已确认 Oracle 的验证通道，故本期保留并上报规范/实现冲突（G4），
 * 待 docs 责任人裁决后再整改。
 */
final class SwitchableStudioAgentHandler implements AgentHandler {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String AGENT_ID = "studio-dsl-ir-sit";

    /** 节点 I/O 样本聚合上限（字符），避免状态响应过大。 */
    private static final int SAMPLE_LIMIT = 8000;

    private final String initialJson;
    private final AtomicReference<Revision> active;
    private final AtomicLong loadCount = new AtomicLong();
    private final AtomicLong queryCount = new AtomicLong();
    private final AtomicLong streamQueryCount = new AtomicLong();

    /** 子流 IR 装载次数（Lazy 子流"首次 invoke/stream 再 assemble"的可观测面）。 */
    private final AtomicLong childIrLoadCount = new AtomicLong();

    /**
     * 节点 I/O 观测面（FEAT-031 §4.2 横切 I/O 日志，#293 / #302）。
     *
     * <p>宿主按 L2「Tracer I/O 级别由宿主消费配置对象」接线：IR {@code ioLogLevel} 非 OFF 时，请求
     * {@link StreamMode#TRACE} 并由 {@link StudioDslIoTraceAppLog} 输出节点 I/O。本计数记录产品实际
     * 回报的 TRACE I/O chunk 数，样本聚合其文本，供 SIT 断言"节点 I/O 可观测"与"能定位到节点"。</p>
     */
    private final AtomicLong ioTraceChunkCount = new AtomicLong();
    private final AtomicReference<String> ioTraceSample = new AtomicReference<>("");

    /** 当前生效的嵌套深度上限（未显式注入时为 null，表示使用 SDK 默认值）。 */
    private volatile Integer activeMaxNestingDepth;

    SwitchableStudioAgentHandler(String initialJson) {
        this.initialJson = initialJson;
        Map<String, Object> irData = readMap(initialJson);
        this.active = new AtomicReference<>(revision(
                "classpath:ir/sit-no-llm.json", initialJson, irData,
                StudioIrSdk.loadResult(irData)));
        loadCount.incrementAndGet();
    }

    synchronized Revision replace(
            Map<String, Object> ir,
            Map<String, Object> mapping,
            Map<String, Map<String, Object>> children,
            String source) {
        return replace(ir, mapping, children, source, null);
    }

    synchronized Revision replace(
            Map<String, Object> ir,
            Map<String, Object> mapping,
            Map<String, Map<String, Object>> children,
            String source,
            Integer maxNestingDepth) {
        if (ir == null) {
            throw new IllegalArgumentException("ir must be a JSON object");
        }
        String json;
        try {
            json = MAPPER.writeValueAsString(ir);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("cannot serialize ir", exception);
        }
        IrModelMapping modelMapping = mapping == null
                ? IrModelMapping.empty()
                : IrModelMapping.fromJsonNode(MAPPER.valueToTree(mapping));
        String workflowId = String.valueOf(ir.getOrDefault("workflowId", "studio-ir-workflow"));
        IrAssembleContext.Builder context = IrAssembleContext.builder()
                .workflowId(workflowId)
                .modelMapping(modelMapping);
        if (maxNestingDepth != null) {
            com.openjiuwen.studio.dsl.config.StudioDslNodeProperties properties =
                    new com.openjiuwen.studio.dsl.config.StudioDslNodeProperties();
            properties.setMaxNestingDepth(maxNestingDepth);
            context.buildContext(com.openjiuwen.studio.dsl.exec.NodeBuildContext.root(
                    workflowId, properties, null,
                    com.openjiuwen.studio.dsl.contract.EmptyToolRegistry.INSTANCE, null));
            // 子流装配路径的深度检查读的是 IrAssembleContext 自己的 maxNestingDepth（默认 8）；
            // 只设置 NodeBuildContext.properties 不会生效，必须同时走 builder 参数。
            context.maxNestingDepth(maxNestingDepth);
        }
        activeMaxNestingDepth = maxNestingDepth;
        if (children != null && !children.isEmpty()) {
            Map<String, Map<String, Object>> childCopy = new LinkedHashMap<>(children);
            context.childIrLoader(path -> {
                childIrLoadCount.incrementAndGet();
                return jsonMap(childCopy.get(path), path);
            });
        }
        Map<String, Object> irData = jsonMap(ir, "ir");
        IrAssembleResult result = StudioIrSdk.loadResult(irData, context.build());
        Revision replacement = revision(source, json, irData, result);
        activate(replacement, result.workflow());
        loadCount.incrementAndGet();
        return replacement;
    }

    synchronized Revision reset() {
        Map<String, Object> irData = readMap(initialJson);
        IrAssembleResult assembled = StudioIrSdk.loadResult(irData);
        Revision replacement = revision("classpath:ir/sit-no-llm.json", initialJson, irData, assembled);
        activeMaxNestingDepth = null;
        activate(replacement, assembled.workflow());
        loadCount.incrementAndGet();
        return replacement;
    }

    /**
     * 切换 active handler 并处理生命周期。
     *
     * <p>runtime 0.1.3 起，Agent controller 要求 handler 处于已启动且已注册 workflows 的状态；
     * Spring 生命周期只在启动时对初始 handler 调用一次 {@code start()}，因此每次控制面替换后必须
     * 自行启动新 handler（并停掉旧的，避免会话泄漏）。</p>
     *
     * @param replacement 新的 revision
     * @param workflow 该 revision 装配出的 workflow，需按 {@code <workflowId>_<version>} 登记到资源管理器
     */
    private void activate(Revision replacement, Workflow workflow) {
        Revision previous = active.getAndSet(replacement);
        if (previous != null && previous.handler() != null) {
            try {
                previous.handler().stop();
            } catch (IllegalStateException | UnsupportedOperationException ignored) {
                // 旧 handler 可能尚未启动或已停止；此处不影响新 handler 的可用性。
            }
        }
        // runtime 0.1.3 起 Agent controller 通过 Runner.resourceMgr().getWorkflow("<id>_<version>")
        // 取 workflow；框架只在启动时登记初始 agent，动态替换必须由夹具按 WorkflowCard 自行登记。
        Runner.resourceMgr().addWorkflow(workflow.getCard(), () -> workflow, null);
        replacement.handler().start();
    }

    State state() {
        Revision revision = active.get();
        return new State(
                revision.source(),
                revision.workflowId(),
                revision.workflowVersion(),
                revision.irSha256(),
                revision.loadedAt(),
                loadCount.get(),
                queryCount.get(),
                streamQueryCount.get(),
                childIrLoadCount.get(),
                activeMaxNestingDepth,
                IrCrossCuttingIoTrace.isEnabled(revision.crossCutting()),
                ioTraceChunkCount.get(),
                ioTraceSample.get(),
                revision.componentIds(),
                revision.modelIds());
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        queryCount.incrementAndGet();
        return active.get().handler().query(request);
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        streamQueryCount.incrementAndGet();
        active.get().handler().streamQuery(request, observer);
    }

    @Override
    public void start() {
        active.get().handler().start();
    }

    @Override
    public void stop() {
        active.get().handler().stop();
    }

    @Override
    public void clearSession(String conversationId) {
        active.get().handler().clearSession(conversationId);
    }

    /**
     * 统计产品按 IR {@code ioLogLevel} 回报的节点 I/O（TRACE I/O chunk），并保留文本样本。
     *
     * <p>按开发确认的口径（2026-09-20）：主证据是 TRACE 流，宿主日志镜像只是补充。因此这里<b>由宿主
     * 消费</b> TRACE chunk——计数与取样后不再下发给 A2A 调用方（实测把 TRACE 下发会打断调用方的
     * chunked 流：{@code A2A stream error: chunked transfer encoding, state: READING_LENGTH}）。
     * {@code ioLogLevel} 未生效（OFF/未声明）时整条包装直接透传，因此计数为 0 可证明"没有节点 I/O 回报"。</p>
     *
     * @param source 上游（已由应用日志桥包装）的流式迭代器
     * @param crossCutting 装配产物中的横切配置
     * @param counter TRACE I/O chunk 计数
     * @param sample TRACE I/O 文本样本聚合
     * @return 透传的迭代器
     */
    private static Iterator<Object> observeIoTrace(
            Iterator<Object> source,
            IrCrossCuttingConfig crossCutting,
            AtomicLong counter,
            AtomicReference<String> sample) {
        if (!IrCrossCuttingIoTrace.isEnabled(crossCutting)) {
            return source;
        }
        return new Iterator<>() {
            private Object pending;
            private boolean hasPending;

            @Override
            public boolean hasNext() {
                if (hasPending) {
                    return true;
                }
                while (source.hasNext()) {
                    Object chunk = source.next();
                    if (chunk instanceof TraceSchema trace) {
                        counter.incrementAndGet();
                        String text = renderTrace(trace);
                        sample.updateAndGet(previous -> previous.length() > SAMPLE_LIMIT
                                ? previous
                                : (previous.isEmpty() ? text : previous + "\n" + text));
                        continue;
                    }
                    pending = chunk;
                    hasPending = true;
                    return true;
                }
                return false;
            }

            @Override
            public Object next() {
                if (!hasNext()) {
                    throw new java.util.NoSuchElementException();
                }
                Object outgoing = pending;
                pending = null;
                hasPending = false;
                return outgoing;
            }
        };
    }

    /**
     * 把一个 TRACE I/O chunk 渲染成可断言的文本（{@code TraceSchema} 未覆写 {@code toString()}）。
     *
     * <p>字段取法与产品应用日志桥（{@code StudioDslIoTraceAppLog.formatMessage}）一致，使用
     * {@link TraceWorkflowSpan} 的公开 getter，保证断言口径与产品渲染口径对齐。</p>
     *
     * @param trace TRACE chunk
     * @return 含 componentId / inputs / outputs 的单行文本
     */
    private static String renderTrace(TraceSchema trace) {
        Object payload = trace.getPayload();
        if (payload instanceof TraceWorkflowSpan span) {
            return "type=" + trace.getType()
                    + " componentId=" + span.getComponentId()
                    + " invokeId=" + span.getInvokeId()
                    + " inputs=" + String.valueOf(span.getInputs())
                    + " outputs=" + String.valueOf(span.getOutputs());
        }
        return "type=" + trace.getType() + " payload=" + String.valueOf(payload);
    }

    private Revision revision(
            String source, String json, Map<String, Object> irData, IrAssembleResult result) {
        Workflow workflow = result.workflow();
        IrModelMapping mapping = result.modelMapping();
        // 拓扑审计走公开装配快照，不读 core 内部图结构（docs-java《SPI 总览》禁止长期依赖内部类）。
        List<String> componentIds = IrAssembleTopologySnapshot.from(result, irData).componentIds();
        String version;
        try {
            version = MAPPER.readTree(json).path("workflowVersion").asText("");
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("cannot inspect workflowVersion", exception);
        }
        return new Revision(
                source == null || source.isBlank() ? "sit-request" : source,
                workflow.getCard().getId(),
                version,
                sha256(json),
                Instant.now().toString(),
                List.copyOf(componentIds),
                mapping.models().keySet(),
                result.crossCutting(),
                new MappedWorkflowAgentHandler(
                        StudioWorkflowAgentBridge.toWorkflowAgent(
                                workflow, AGENT_ID, "FEAT-031 section 4 replaceable IR fixture"),
                        mapping.toSessionModelMap(),
                        result.crossCutting(),
                        ioTraceChunkCount,
                        ioTraceSample));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMap(String json) {
        try {
            return MAPPER.readValue(json, Map.class);
        } catch (IOException exception) {
            throw new IllegalArgumentException("cannot parse IR json", exception);
        }
    }

    private static Map<String, Object> jsonMap(Map<String, Object> node, String label) {
        if (node == null) {
            throw new IllegalArgumentException(label + " must be a JSON object");
        }
        return new LinkedHashMap<>(node);
    }

    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().withUpperCase().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    /**
     * 按产品公开的子类扩展点覆写 {@code runnerSession}，把 model_map 放入请求级 Session。
     *
     * <p>{@code JiuwenCoreAgentHandler} 的 Javadoc 明确「Subclasses may override … request-scoped
     * envs must be visible to Core tools」，故此处使用的是产品开放扩展点而非内部实现细节。
     */
    private static final class MappedWorkflowAgentHandler extends JiuwenCoreAgentHandler {
        /** 当前请求，供 executeAgent/executeAgentStreaming 合并 {@code metadata.inputs}。 */
        private static final ThreadLocal<ServeRequest> CURRENT_REQUEST = new ThreadLocal<>();

        private final WorkflowAgent workflowAgent;
        private final Map<String, Object> modelMap;

        /** 装配产物中的横切配置；按 L2「Tracer I/O 级别由宿主消费配置对象」由宿主接线。 */
        private final IrCrossCuttingConfig crossCutting;
        private final AtomicLong ioTraceChunkCount;
        private final AtomicReference<String> ioTraceSample;

        private MappedWorkflowAgentHandler(
                WorkflowAgent agent,
                Map<String, Object> modelMap,
                IrCrossCuttingConfig crossCutting,
                AtomicLong ioTraceChunkCount,
                AtomicReference<String> ioTraceSample) {
            super(agent);
            this.workflowAgent = agent;
            this.modelMap = modelMap == null ? Map.of() : Map.copyOf(modelMap);
            this.crossCutting = crossCutting;
            this.ioTraceChunkCount = ioTraceChunkCount;
            this.ioTraceSample = ioTraceSample;
        }

        @Override
        public QueryResponse query(ServeRequest request) {
            CURRENT_REQUEST.set(request);
            try {
                return super.query(request);
            } finally {
                CURRENT_REQUEST.remove();
            }
        }

        @Override
        public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
            CURRENT_REQUEST.set(request);
            try {
                super.streamQuery(request, observer);
            } finally {
                CURRENT_REQUEST.remove();
            }
        }

        @Override
        protected Object runnerSession(ServeRequest request) {
            if (modelMap.isEmpty()) {
                return super.runnerSession(request);
            }
            String sessionId = request.getConversationId() == null || request.getConversationId().isBlank()
                    ? "default_session" : request.getConversationId();
            Map<String, Object> envs = new LinkedHashMap<>();
            envs.put("llm_extra_configs", Map.of("model_map", modelMap));
            // 0.1.17 起 AgentSessionApi 收敛为接口（无静态工厂），会话经 AgentSession 构造；
            // ioLogLevel 非 OFF 时的 TRACE 请求改由 executeAgentStreaming 的 StreamMode 形参
            // （ensureTraceModes）传入，core 据此创建 Tracer 产出节点 I/O。
            AgentSession session = AgentSession.createAgentSession(sessionId, envs, workflowAgent.getCard());
            session.updateState(Map.of("llm_extra_configs", Map.of("model_map", modelMap)));
            return session;
        }

        @Override
        protected Object executeAgent(Map<String, Object> inputs, Object session) {
            StudioDslInputMerge.mergeInto(inputs, CURRENT_REQUEST.get());
            return super.executeAgent(inputs, session);
        }

        @Override
        protected Iterator<Object> executeAgentStreaming(
                Map<String, Object> inputs, Object session, List<StreamMode> streamModes) {
            StudioDslInputMerge.mergeInto(inputs, CURRENT_REQUEST.get());
            List<StreamMode> modes = IrCrossCuttingIoTrace.ensureTraceModes(crossCutting, streamModes);
            Iterator<Object> source = super.executeAgentStreaming(inputs, session, modes);
            // 与产品 demo 同构：应用日志桥输出节点 I/O，外层再统计用于 SIT 断言。
            return observeIoTrace(
                    StudioDslIoTraceAppLog.loggingIterator(source, crossCutting),
                    crossCutting, ioTraceChunkCount, ioTraceSample);
        }
    }

    record State(
            String source,
            String workflowId,
            String workflowVersion,
            String irSha256,
            String loadedAt,
            long loadCount,
            long queryCount,
            long streamQueryCount,
            long childIrLoadCount,
            Integer maxNestingDepth,
            boolean ioLogActive,
            long ioTraceChunkCount,
            String ioTraceSample,
            List<String> componentIds,
            java.util.Set<String> modelIds) {
    }

    record Revision(
            String source,
            String workflowId,
            String workflowVersion,
            String irSha256,
            String loadedAt,
            List<String> componentIds,
            java.util.Set<String> modelIds,
            IrCrossCuttingConfig crossCutting,
            AgentHandler handler) {
    }
}
