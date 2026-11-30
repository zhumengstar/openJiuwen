/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.common.exception.BaseError;
import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.context.context.SessionModelContext;
import com.openjiuwen.core.context.schema.ContextEngineConfig;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.SystemMessage;
import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.session.AgentGroupSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.WorkflowSession;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.CustomSchema;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowChunk;
import com.openjiuwen.core.workflow.WorkflowChunkType;
import com.openjiuwen.core.workflow.WorkflowSessions;
import com.openjiuwen.studio.dsl.controller.context.WorkflowContext;
import com.openjiuwen.studio.dsl.flowmessage.FlowMessageEngine;
import com.openjiuwen.studio.dsl.util.DeepCopies;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Graph workflow executor for the controller slice (FEAT-031 §5) — runs the core
 * {@link Workflow} graph assembled by a host-injected {@link GraphWorkflowAssembler}
 * (§4 IR assembly or a hand-written test/demo graph) and synthesizes the controller stream
 * frames. Frame contract is identical to the retired chain executor:
 *
 * <ul>
 *   <li>normal finish → {@code message_end} frame (final answer) then {@code workflow_end}
 *       frame ({@code user_fields});</li>
 *   <li>questioner hang → core converts the graph interrupt to {@code INPUT_REQUIRED} state
 *       and an {@code INTERACTION} chunk; the executor projects it to a
 *       {@code controller_interrupt} frame + checkpoint ({@link WorkflowRun#getWorkflowState()});</li>
 *   <li>streamed output chunks → {@code partial_content} pass-through frames.</li>
 * </ul>
 *
 * <p>Failure surface (chain-executor parity): the retired chain executor had no internal
 * catch — node exceptions propagated to {@code ControllerMode.stream}'s catch, which emits
 * the Python-parity ERROR frame ("控制器流式执行失败"). The graph executor preserves that
 * surface: mid-stream {@code RuntimeException}s and {@code OutputSchema} chunks typed
 * {@link WorkflowChunkType#ERROR} are <em>not</em> folded into a silent empty run — the
 * executor sets {@code executeStatus} to {@code "error"} and propagates the failure to the
 * host (spec §5「ERROR state / ERROR chunk → executeStatus=error + 失败映射」).</p>
 *
 * <p>Session contract: the request {@code AgentSessionApi} is injected per request (group
 * rebuilt per request — same policy as the multi-agent bridge); the run creates a workflow
 * session from it via {@link WorkflowSessions} so the agent's global state (e.g. the IR
 * {@code llm_extra_configs.model_map}) copies into the graph run. Resume reuses the same
 * workflow session id so the core checkpointer restores the graph at the interrupt point, and
 * seeds the user reply as interactive input (the pending questioner consumes it on the same
 * round).</p>
 *
 * <p>Resume mechanism (core 0.1.16, spec §7 verification — recorded from this test): the
 * {@code WorkflowSession} facade has no state handle of its own (its {@code updateState}
 * does not exist in 0.1.16 — the run state is created fresh inside
 * {@code Workflow.stream}), so the seed cannot go through the session facade. Instead the
 * executor passes the user reply as {@code new InteractiveInput(reply)} — the graph input —
 * on the resume round: core's {@code CompiledGraph.prepareExecution} (restore mode, session
 * is a {@code WorkflowSession}) recognizes the {@code InteractiveInput} and routes it to the
 * checkpointer's {@code preWorkflowExecute} → {@code processInteractiveInputs}, which writes
 * {@code __interactive_input__} into the <em>workflow-level</em> state of the run
 * ({@code updateAndCommitWorkflowState}, the value is {@code rawInputs} — the reply string).
 * This happens on every resume round: with a restored checkpoint the graph resumes at the
 * interrupt point and the pending questioner consumes the seed directly; on a fresh session
 * (no checkpoint blob) the seed alone still drives the replayed run to complete the hang. The
 * questioner's {@code WorkflowInteraction} (created lazily by
 * {@code NodeSessionApi.interact}/{@code userLatestInput}) reads that workflow-level value in
 * its constructor ({@code getWorkflowInteractiveInput}, one-shot, then clears it) into
 * {@code interactiveInputs}/{@code latestInteractiveInputs}, so
 * {@code session.interact(ask)} ({@code waitUserInputs}) or
 * {@code session.userLatestInput(question)} returns the reply and the engine completes the
 * hang on the same round — the graph-execution equivalent of the retired chain executor's
 * {@code USER_RESPONSE} injection. The seeded reply surfaces in the questioner's output as
 * {@code USER_RESPONSE} (the resume output map is
 * {@code {USER_RESPONSE, QUESTION, STATUS:"end", questionerState:"answered", hangState:"Continue"}}).
 * <p><b>2026-10-15 core 0.1.17 update（#440 E17）</b>：the InteractiveInput-also-Map hybrid is
 * re-enabled and empirically verified — {@code Workflow.CheckpointerGraphAdapter} extracts the
 * {@code InteractiveInput} from the {@code {inputs: InteractiveInput, ...}} envelope for the
 * checkpointer recovery, while {@code CompiledGraph.commitUserInputs} commits the envelope's
 * remaining keys ({@code query} / {@code workflow_req_params}) to the global state. The resume
 * round therefore sees the controller's inputs: {@code ${query}} and
 * {@code ${workflow_req_params.global_variables.…}} refs resolve to the round-2 committed values
 * with type fidelity (extracted lists stay lists — the E17 Loop {@code arrLoopVar} shape; a bare
 * {@code InteractiveInput} short-circuits the commit and such refs resolve empty). The 0.1.16
 * short-circuit caveat below no longer applies on this line; the questioner reply still reaches
 * the hang via {@code rawInputs}.</p>
 *
 * <p>Session-id policy (superseded, <b>0.1.16 only</b>): core 0.1.16 restored loop-inner graph
 * bookkeeping on the same workflow session id and threw {@code "error results in round
 * process"} (101041) on the resume round, so the executor used a run-unique workflow session id
 * to force a fresh replay. That isolation also discarded the graph checkpoint and the
 * questioner's node state ({@code questionerState}), so every resume round re-ran the graph from
 * the start node and re-asked the pending question. On core 0.1.17 the workflow session id is
 * stable per conversation (see {@link GraphWorkflowRun}'s {@code createWorkflowSession()}): the
 * checkpointer restores the graph at the interrupt point — loop bookkeeping and node state
 * included — and the {@link InteractiveInput} seed completes the pending questioner hang on the
 * same round.</p>
 *
 * <p>Observed core 0.1.16 {@code Workflow.stream} chunk contract (spec §7 verification —
 * exact chunk shapes recorded from this executor's tests):</p>
 * <ul>
 *   <li>each node's streamed output arrives as an {@code OutputSchema} chunk with
 *       {@code type="custom"} whose payload is the node's stream-frame envelope
 *       {@code {type: "partial_content"|"message_end"|"workflow_end", index, data}}
 *       (the questioner hang also emits these before the interaction). These are
 *       <em>intermediate</em> node frames and are dropped — the controller frame contract has
 *       exactly one {@code message_end}/{@code workflow_end} pair, synthesized from the final
 *       chunk below (a pass-through of the core's own {@code message_end} envelope would be
 *       misclassified as the final message by the downstream {@code FrameView});</li>
 *   <li>normal finish ends with an {@code OutputSchema} chunk {@code type="workflow_final"}
 *       whose payload is the end-node output map carrying the merged
 *       {@code userFields} ({@code answer}/{@code result}/{@code raw_output} candidates);
 *       IR {@code isStreamOut} end nodes deviate (2026-09-22 e2e-verified): the workflow_final
 *       arrives with EMPTY userFields and the real end-node output rides the streamed
 *       node-frame envelopes (the {@code {type:"workflow_end", data:{answer, userFields, ...}}}
 *       envelopes passed through as partial_content) — the executor falls back to the last
 *       workflow_end envelope's data when the workflow_final answer is empty;</li>
 *   <li>questioner hang emits {@code OutputSchema} chunks {@code type="__interaction__"}
 *       (twice — {@code publishInterrupt} + {@code collectViaInteract}) whose payload is
 *       {@code InteractionOutput(nodeId, {type:"INPUT_REQUIRED", question, nodeId})} — the
 *       executor projects the first one to a {@code controller_interrupt} frame + checkpoint
 *       and stops consuming the stream;</li>
 *   <li>{@code CustomSchema} chunks were never observed on these paths (session
 *       {@code writeCustomStream} frames surface as {@code OutputSchema type="custom"}
 *       envelopes instead); the {@code CustomSchema} branch is kept as a defensive
 *       pass-through for unexpected shapes.</li>
 * </ul>
 *
 * <p>Input contract (same verification): the core resolves the start component's
 * {@code "${query}"}-style input schema against the <em>top-level</em> keys of the committed
 * stream inputs, so this executor flattens the controller's {@code userFields} envelope into
 * the top level; downstream nodes reference upstream outputs by component id
 * ({@code "${start.systemFields.query}"}, {@code "${msg1.result}"}) per the IR assembler
 * ({@code IrStartInputsSchemaParityTest} parity).</p>
 *
 * @since 0.1.2
 */
public final class WorkflowGraphControllerWorkflowExecutor implements ControllerWorkflowExecutor {
    private static final String USER_FIELDS = "userFields";
    private static final String ANSWER = "answer";
    private static final String RESULT = "result";
    private static final String RAW_OUTPUT = "raw_output";
    private static final String NODE_TYPE_QUESTIONER = "questioner";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final GraphWorkflowAssembler assembler;
    private final AgentSessionApi session;

    /**
     * Create the graph executor.
     *
     * @param assembler graph assembly hook (never null)
     * @param session   request session, may be {@code null} (standalone workflow session fallback)
     * @since 0.1.2
     */
    public WorkflowGraphControllerWorkflowExecutor(GraphWorkflowAssembler assembler, AgentSessionApi session) {
        this.assembler = Objects.requireNonNull(assembler, "assembler");
        this.session = session;
    }

    @Override
    public WorkflowRun createRun(WorkflowContext context, String conversationId) {
        return new GraphWorkflowRun(context, conversationId, null);
    }

    @Override
    public WorkflowRun resumeRun(WorkflowContext context, String conversationId, Object checkpoint) {
        return new GraphWorkflowRun(context, conversationId, checkpoint);
    }

    /**
     * 从控制器请求信封提取对话历史并转换为 core 模型消息（Python
     * {@code convert_conversation_history} 语义：只保留 user/assistant/system，跳过空内容与未知角色）。
     *
     * <p>来源优先级：顶层 {@code conversation_history} →
     * {@code workflow_req_params.conversation_history}（{@code WorkflowHandler#prepareWorkflowParams}
     * 的装配位）→ {@code inputs.conversation_history}。</p>
     *
     * @param workflowInput 控制器输入信封，可为 {@code null}
     * @return 模型上下文消息，永不为 {@code null}
     * @since 0.1.3
     */
    static List<BaseMessage> historyMessages(Map<String, Object> workflowInput) {
        Optional<Object> source = historySource(workflowInput);
        if (source.isEmpty() || !(source.get() instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<BaseMessage> messages = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            String role = entry.get("role") == null
                    ? "" : String.valueOf(entry.get("role")).trim().toLowerCase(Locale.ROOT);
            String content = contentOf(entry.get("content"));
            if (content.isEmpty()) {
                continue;
            }
            switch (role) {
                case "user" -> messages.add(new UserMessage(content));
                case "assistant" -> messages.add(new AssistantMessage(content));
                case "system" -> messages.add(new SystemMessage(content));
                default -> {
                    // Python convert_conversation_history: 未知角色（tool 等）跳过
                    continue;
                }
            }
        }
        return messages;
    }

    private static Optional<Object> historySource(Map<String, Object> workflowInput) {
        Object direct = workflowInput == null ? null : workflowInput.get("conversation_history");
        if (direct instanceof List<?>) {
            return Optional.of(direct);
        }
        Object params = workflowInput == null ? null : workflowInput.get("workflow_req_params");
        Object fromParams = params instanceof Map<?, ?> map ? map.get("conversation_history") : null;
        if (fromParams instanceof List<?>) {
            return Optional.of(fromParams);
        }
        Object inputs = workflowInput == null ? null : workflowInput.get("inputs");
        Object fromInputs = inputs instanceof Map<?, ?> map ? map.get("conversation_history") : null;
        return Optional.ofNullable(fromInputs);
    }

    private static String contentOf(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof Map<?, ?> || content instanceof List<?>) {
            try {
                return MAPPER.writeValueAsString(content);
            } catch (JsonProcessingException e) {
                return String.valueOf(content);
            }
        }
        return String.valueOf(content);
    }

    private final class GraphWorkflowRun implements WorkflowRun {
        private final WorkflowContext context;
        private final String conversationId;
        private final Object checkpoint;
        private Object workflowState;
        private String executeStatus = "running";

        private GraphWorkflowRun(WorkflowContext context, String conversationId, Object checkpoint) {
            this.context = context;
            this.conversationId = conversationId;
            this.checkpoint = checkpoint;
        }

        @Override
        public Iterator<Object> astream(Map<String, Object> workflowInput) {
            WorkflowSession wfSession = createWorkflowSession();
            FlowMessageEngine.clearSessionMessageOutputs(wfSession.getSessionId());
            try {
                return runGraph(workflowInput, wfSession);
            } finally {
                // 进程级 message_outputs 镜像只服务本轮兜底：成功（答案空/非空）、挂起中断、
                // 异常失败都必须释放，否则记录会驻留到该会话下一次运行（宿主为长驻进程）。
                FlowMessageEngine.clearSessionMessageOutputs(wfSession.getSessionId());
            }
        }

        /**
         * Execute the graph for one request on the session created by {@link #astream}.
         *
         * @param workflowInput request inputs
         * @param wfSession workflow session carrying the runtime state
         * @return controller frames (message_end/workflow_end) or interrupt payload frames
         */
        private Iterator<Object> runGraph(Map<String, Object> workflowInput, WorkflowSession wfSession) {
            Workflow workflow = assembler.assemble(context);
            List<Object> frames = new ArrayList<>();
            StreamScan scan = new StreamScan();
            try {
                Iterator<WorkflowChunk> chunks =
                        workflow.stream(resumeInputs(workflowInput), wfSession, buildModelContext(workflowInput));
                while (chunks.hasNext()) {
                    WorkflowChunk chunk = chunks.next();
                    if (consumeChunk(chunk, frames, scan)) {
                        // 图执行挂起：core 已把 GraphInterrupt 转成 INPUT_REQUIRED 状态，
                        // 载荷是 InteractionOutput(nodeId, ask{type,question,nodeId})
                        return interruptFrames(frames, scan.interruptOutput);
                    }
                }
            } catch (BaseError | IllegalStateException e) {
                // 失败面（链执行器同构）：不吞异常 —— 节点异常（core 统一包装为 BaseError，
                // 如 ExecutionError）/ERROR chunk 抛回宿主，ControllerMode.stream 的 catch
                // 合成 ERROR 帧「控制器流式执行失败」。不返回已累积帧（帧契约只有完整的
                // 一对 message_end/workflow_end）。
                executeStatus = "error";
                workflowState = null;
                throw e;
            }
            executeStatus = "finished";
            Map<String, Object> uf = resolveEndUserFields(scan.finalPayload, scan.streamedEndData);
            String answer = answerOf(uf);
            if (answer.isEmpty()) {
                // Python bpmn_workflow.format_interaction_res surfaces message_outputs separately;
                // when the IR end node carries no answer, the last jiuwen.message record is the
                // user-visible reply (e.g. "转账结束").
                String fromMessage = lastMessageOutputAnswer(wfSession);
                if (!fromMessage.isEmpty()) {
                    uf = new LinkedHashMap<>(uf);
                    uf.put(ANSWER, fromMessage);
                    answer = fromMessage;
                }
            }
            Map<String, Object> endData = new LinkedHashMap<>();
            endData.put(ANSWER, answer);
            frames.add(messageEndFrame(endData));
            Map<String, Object> wfEndData = new LinkedHashMap<>();
            wfEndData.put("user_fields", DeepCopies.map(uf));
            frames.add(workflowEndFrame(wfEndData));
            return frames.iterator();
        }

        /**
         * 消费单个 core chunk：转发节点流帧、记录收尾载荷；命中挂起时由调用方产出中断帧。
         *
         * @param chunk  core {@code Workflow.stream} 的 chunk
         * @param frames 已累积帧
         * @param scan   本轮收尾状态（workflow_final 载荷 / 流式 end 信封 / 挂起 chunk）
         * @return {@code true} 表示命中挂起（调用方产出 controller_interrupt 帧并停止消费）
         */
        private boolean consumeChunk(WorkflowChunk chunk, List<Object> frames, StreamScan scan) {
            if (chunk instanceof OutputSchema output) {
                if (Constant.INTERACTION.equals(output.getType())) {
                    scan.interruptOutput = output;
                    return true;
                }
                if (WorkflowChunkType.ERROR.getValue().equals(output.getType())) {
                    // ERROR chunk（spec §5）：等价于节点执行失败 —— 置 executeStatus=error
                    // 并把失败抛回宿主（ControllerMode.stream 的 catch 合成 ERROR 帧）
                    executeStatus = "error";
                    throw new IllegalStateException("workflow ERROR chunk: " + output.getPayload());
                }
                if ("workflow_final".equals(output.getType())) {
                    scan.finalPayload = output.getPayload();
                    return false;
                }
                if ("custom".equals(output.getType())) {
                    // QA need_reply 的结构化 message_end 是用户可见卡片（如 txType=004 确认卡片）：
                    // Python workflow_handler 会转发该帧，控制器中断时用户看到的是卡片内容而不是
                    // 纯文本问题。其余中间节点流帧仍不转发 —— 正常完成时帧契约只有一对
                    // message_end/workflow_end，由 workflow_final 合成。
                    if (output.getPayload() instanceof CustomSchema custom
                            && isQaStructMessageEnd(custom)) {
                        frames.add(customEnvelopeFrame(custom));
                    }
                    return false;
                }
                // 0.1.17：CustomSchema 退出 WorkflowChunk 联合体，questioner publishInterrupt 的
                // 自定义帧被 WorkflowChunk.from 包成 OutputSchema(type="output", payload=CustomSchema)
                // —— 原样透传（0.1.16 else 分支语义）；其余未知/扩展类型不属于帧契约，
                // 防御性兜底，不转发也不失败
                if (output.getPayload() instanceof CustomSchema custom) {
                    frames.add(customFrame(custom));
                    return false;
                }
                recordStreamedEndEnvelope(output, scan);
                frames.add(outputFrame(output));
            }
            return false;
        }

        /**
         * IR isStreamOut 路径（2026-09-22 e2e 实测）：end 节点的最终输出经节点流帧信封
         * {type:workflow_end, data:{answer, userFields, ...}} 逐 chunk 到达，而收尾的
         * workflow_final chunk 可能携带空载荷 —— 记录最后一个 workflow_end 信封的 data，
         * 供 {@code resolveEndUserFields} 空载荷回退。
         *
         * @param output 到达的 OUTPUT chunk
         * @param scan   本轮收尾状态（写入流式 end 信封 data）
         */
        private static void recordStreamedEndEnvelope(OutputSchema output, StreamScan scan) {
            Object payload = output.getPayload();
            if (payload instanceof Map<?, ?> envelope
                    && "workflow_end".equals(String.valueOf(envelope.get("type")))
                    && envelope.get("data") instanceof Map<?, ?> data) {
                @SuppressWarnings("unchecked")
                Map<String, Object> endData = (Map<String, Object>) data;
                scan.streamedEndData = endData;
            }
        }

        /**
         * 一次 chunk 流消费的收尾状态（workflow_final 载荷 / 流式 end 信封 / 挂起 chunk）。
         */
        private static final class StreamScan {
            private Object finalPayload;
            private Map<String, Object> streamedEndData;
            private OutputSchema interruptOutput;
        }

        @Override
        public Object getWorkflowState() {
            return workflowState;
        }

        @Override
        public String getExecuteStatus() {
            return executeStatus;
        }

        @Override
        public Map<String, Object> getRuntimeContext() {
            return Map.of();
        }

        @Override
        public void cleanup(boolean preserveState) {
            if (!preserveState) {
                workflowState = null;
            }
        }

        private static Optional<com.openjiuwen.core.session.BaseSession> innerOf(AgentSessionApi session) {
            if (session instanceof com.openjiuwen.core.session.AgentSession agentSession) {
                return Optional.ofNullable(agentSession.getInner());
            }
            if (session instanceof AgentGroupSession groupSession) {
                return Optional.ofNullable(groupSession.getInner());
            }
            if (session instanceof com.openjiuwen.core.session.AgentTeamSession teamSession) {
                return Optional.ofNullable(teamSession.getInner());
            }
            if (session instanceof WorkflowSession workflowSession) {
                return Optional.ofNullable(workflowSession.getInner());
            }
            return Optional.empty();
        }

        private WorkflowSession createWorkflowSession() {
            // 会话内稳定的 workflow session id：core checkpointer（graphStore / 内层 loop 图 /
            // NodeSession state）按 sessionId 键控，恢复轮必须与首轮同 id 才能从挂起点续跑
            // （图状态、loop 簿记、questionerState 都随 checkpoint 恢复；每轮新 id 会让
            // core 全新执行整图 —— 前处理重放、questioner 丢状态重新提问）。
            // 同一会话内的不同工作流由 workflowId（checkpointer ns）区分，互不覆盖。
            if (session == null) {
                return WorkflowSessions.createWorkflowSession(context.getWorkflowId());
            }
            return WorkflowSessions.createWorkflowSession(
                    innerOf(session).orElse(null), session.getSessionId(), session.getEnvs());
        }

        /**
         * 恢复策略（core 0.1.17，与链执行器同语义）：resume 轮把用户回复包装成
         * {@link InteractiveInput} 作为图输入 —— core 的 CompiledGraph.prepareExecution 在
         * restore 模式下识别 InteractiveInput，经 checkpointer（按稳定 workflow sessionId
         * 键控）走 preWorkflowExecute → processInteractiveInputs，把 rawInputs 写入图运行
         * workflow 级状态 {@code __interactive_input__}（updateAndCommitWorkflowState）；
         * 恢复后的 QuestionerEngine 经 {@code session.interact(ask)}（waitUserInputs）或
         * {@code session.userLatestInput(question)} 取到回复并完成挂起 —— 链路径
         * USER_RESPONSE 注入的图执行等价物。非 resume 轮保持 Map 契约（start schema 按顶层
         * key 解析）。
         *
         * <p>输入契约（core 0.1.17）：{@code {inputs: InteractiveInput, ...}} 混合信封 ——
         * {@code Workflow.CheckpointerGraphAdapter} 从信封提取 {@code InteractiveInput} 交给
         * checkpointer 恢复，{@code CompiledGraph.commitUserInputs} 把其余键提交 global state
         * （{@code ${query}} / {@code ${workflow_req_params...}} 引用可解析）。挂起于
         * questioner 时图结果携带 {@code __interrupt__}，checkpoint 保留到恢复轮；恢复后的
         * questioner 一次性消费 seed 并完成挂起。
         *
         * @param workflowInput 控制器输入信封（顶层键 + {@code userFields}；resume 轮含
         *                      {@code inputs.raw_inputs} 回复）
         * @return 图输入：非 resume 轮为展平后的输入 Map（{@link #initInputs}），
         *         resume 轮为展平 Map 且 {@code inputs} 键替换为 {@link InteractiveInput}
         *         （其余键保留 —— core 0.1.17 {@code commitUserInputs} 提交 global state，
         *         oracle 恢复轮同款形态；#440 E17）
         */
        private Object resumeInputs(Map<String, Object> workflowInput) {
            if (checkpoint == null) {
                return initInputs(workflowInput);
            }
            Optional<String> reply = replyOf(workflowInput);
            if (reply.isEmpty()) {
                return initInputs(workflowInput);
            }
            // oracle workflow_handler.py 恢复轮同款：inputs 键替换为 InteractiveInput、其余键保留。
            // core 0.1.17：CheckpointerGraphAdapter 从 {inputs: InteractiveInput, ...} 提取恢复输入；
            // CompiledGraph.commitUserInputs 对非 InteractiveInput 输入提交 global state ——
            // 恢复轮 ${query} / ${workflow_req_params...} 引用可解析（#440 E17）。
            Map<String, Object> envelope = initInputs(workflowInput);
            envelope.put("inputs", new InteractiveInput(reply.get()));
            return envelope;
        }

        /**
         * 请求级 {@link ModelContext}：把控制器请求信封里的对话历史升格为 core 的模型上下文。
         *
         * <p>Python 等价链路：{@code build_agent_input} 把平台会话历史放进
         * {@code runtime_context.agent_workflow_context.workflow_chat_history} → 控制器
         * {@code _prepare_workflow_kwargs} 取出为 {@code conversation_history} → core 工作流
         * 的 LLM/questioner 组件通过 {@code context} 读写历史。图执行此前传 {@code null}，
         * {@code LlmChainPrompt#getChatHistory} 恒空 —— 多轮/恢复轮的 LLM prompt 与平台
         * 语料不一致（离线 mock 回放全部未命中）。</p>
         *
         * <p>历史为空时也构造上下文：questioner/LLM 节点会在同一轮执行内经
         * {@code addMessages} 累积问答，对齐 Python
         * {@code llm_comp._write_user_message_to_context}。</p>
         *
         * @param workflowInput 控制器输入信封
         * @return 本轮使用的模型上下文，永不为 {@code null}
         * @since 0.1.3
         */
        private ModelContext buildModelContext(Map<String, Object> workflowInput) {
            return new SessionModelContext(
                    context.getWorkflowId() == null ? "" : context.getWorkflowId(),
                    conversationId == null ? "" : conversationId,
                    new ContextEngineConfig(),
                    historyMessages(workflowInput),
                    List.of(),
                    null);
        }

        private static Optional<String> replyOf(Map<String, Object> workflowInput) {
            if (workflowInput == null) {
                return Optional.empty();
            }
            Object rawInputs = workflowInput.get("inputs");
            if (rawInputs instanceof Map<?, ?> inputsMap) {
                Object raw = inputsMap.get("raw_inputs");
                if (raw != null) {
                    return Optional.of(String.valueOf(raw));
                }
            }
            Object query = workflowInput.get("query");
            return Optional.ofNullable(query).map(String::valueOf);
        }

        private Iterator<Object> interruptFrames(List<Object> frames, OutputSchema output) {
            String question = null;
            String nodeId = null;
            if (output.getPayload() instanceof InteractionOutput io) {
                Object value = io.getValue();
                if (value instanceof Map<?, ?> ask) {
                    question = stringOrNull(ask.get("question")).orElse(null);
                    nodeId = stringOrNull(ask.get("nodeId")).orElse(null);
                } else if (value != null) {
                    // QuestionerEngine passes the question string, matching Python interact(question).
                    question = String.valueOf(value);
                } else {
                    String.valueOf(Boolean.FALSE);
                }
                if (nodeId == null) {
                    nodeId = io.getId();
                }
            }
            Map<String, Object> checkpointMap = new LinkedHashMap<>();
            checkpointMap.put("nodeId", nodeId == null ? "controller_ask" : nodeId);
            checkpointMap.put("question", question);
            workflowState = checkpointMap;
            executeStatus = "interrupted";
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("question", question);
            data.put("node_id", nodeId);
            data.put("node_type", NODE_TYPE_QUESTIONER);
            frames.add(interruptFrame(data));
            return frames.iterator();
        }

        /**
         * Normalize the controller input envelope for the core graph: the core resolves
         * {@code "${query}"}-style start schemas against the <em>top-level</em> keys of the
         * committed stream inputs, so the nested {@code userFields} envelope is flattened
         * (top-level keys win) instead of wrapped (observed contract, spec §7).
         *
         * <p>Fresh-run envelope alignment with oracle {@code WorkflowWrapper.astream} +
         * {@code _build_global_state_params} (#440 E17): {@code workflow_req_params} is expanded
         * into top-level {@code _request} (its {@code global_variables} minus
         * {@code conversationId}/{@code sys}/{@code conversationHistory}) and
         * {@code global_variables} (verbatim), plus the oracle runtime keys promoted as-is
         * ({@code environment_variables} additionally mirrors {@code _env}). {@code commitUserInputs}
         * then persists them into the global state, so Start's declared fields are back-filled
         * from {@code _request} ({@code start.py _assemble_output}) and {@code ${_request.…}} /
         * {@code ${global_variables.…}} / {@code ${_env.…}} refs resolve.</p>
         *
         * @param workflowInput controller input envelope (may be {@code null})
         * @return flattened inputs for the core graph (never {@code null}; empty when input is null)
         */
        private static Map<String, Object> initInputs(Map<String, Object> workflowInput) {
            Map<String, Object> current = new LinkedHashMap<>();
            if (workflowInput == null) {
                return current;
            }
            Object uf = workflowInput.get(USER_FIELDS);
            if (uf instanceof Map<?, ?> fields) {
                fields.forEach((k, v) -> current.put(String.valueOf(k), v));
            }
            workflowInput.forEach((k, v) -> {
                if (!USER_FIELDS.equals(k)) {
                    current.put(k, v);
                }
            });
            spreadGlobalVariables(current, workflowInput);
            return current;
        }

        /**
         * 控制器请求参数（{@code workflow_req_params}）里的 {@code global_variables} 展开到图输入顶层。
         *
         * <p>Python {@code WorkflowWrapper._prepare_runtime_context}（{@code params.global_variables}
         * → runtime context {@code REQUEST_VARIABLES}）+ {@code Start._merge_request_inputs}
         * （声明字段从 {@code _request} 合并）的图输入等价物：start 声明的 userFields
         * （如 {@code questions}，{@code sourceType=null}，IR 注释「由调用方 metadata.inputs 提供」）
         * 经 {@code inputs_schema} 的 {@code ${field}} 从顶层 key 解析——不展开时只能落到声明
         * {@code default_value}（如空串），loop 等按 array 消费该字段的节点即失败。</p>
         *
         * <p>优先级：显式顶层键 / userFields &gt; global_variables（putIfAbsent），对齐 oracle
         * 「直接输入有效值 &gt; _request 同名非 None 值 &gt; Start 默认值」。</p>
         *
         * @param current 已展平的图输入（原地补键）
         * @param workflowInput 控制器输入信封
         */
        private static void spreadGlobalVariables(Map<String, Object> current, Map<String, Object> workflowInput) {
            Object reqParams = workflowInput.get("workflow_req_params");
            if (!(reqParams instanceof Map<?, ?> params)) {
                return;
            }
            if (!(params.get("global_variables") instanceof Map<?, ?> globals)) {
                return;
            }
            Map<String, Object> globalsCopy = new LinkedHashMap<>();
            globals.forEach((k, v) -> {
                String key = String.valueOf(k);
                globalsCopy.put(key, v);
                current.putIfAbsent(key, v);
            });
            current.putIfAbsent("global_variables", globalsCopy);
            current.putIfAbsent("_request", globalsCopy);
            current.putIfAbsent("_REQUEST", globalsCopy);
        }

        @SuppressWarnings("unchecked")
        private static Map<String, Object> userFieldsOf(Object finalPayload) {
            if (finalPayload instanceof Map<?, ?> map) {
                Object uf = map.get(USER_FIELDS);
                if (uf instanceof Map<?, ?> fields) {
                    Map<String, Object> out = new LinkedHashMap<>();
                    fields.forEach((k, v) -> out.put(String.valueOf(k), v));
                    return out;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            return new LinkedHashMap<>();
        }

        private static String answerOf(Map<String, Object> uf) {
            Object answer = uf.get(ANSWER);
            if (answer == null) {
                answer = uf.get(RESULT);
            }
            if (answer == null) {
                answer = uf.get(RAW_OUTPUT);
            }
            return answer == null ? "" : String.valueOf(answer);
        }

        private static Optional<String> stringOrNull(Object value) {
            return Optional.ofNullable(value).map(String::valueOf);
        }
    }

    // —— 帧构造（与链执行器同构）——

    /**
     * Resolve the final {@code userFields} for the {@code message_end}/{@code workflow_end}
     * pair (IR {@code isStreamOut} answer-fallback, 2026-09-22 e2e-verified contract):
     * the {@code workflow_final} payload's {@code userFields} win when they carry a non-empty
     * answer; otherwise the streamed end envelope's {@code userFields} (the last
     * {@code {type:"workflow_end", data:{answer, userFields, ...}}} envelope data) are used,
     * because under {@code isStreamOut} the real end-node output rides the streamed envelopes
     * and the trailing {@code workflow_final} chunk may arrive with empty userFields.
     *
     * @param finalPayload    payload of the trailing {@code workflow_final} chunk (may be null)
     * @param streamedEndData last streamed {@code workflow_end} envelope data (may be null)
     * @return the resolved userFields (never null)
     * @since 0.1.2
     */
    static Map<String, Object> resolveEndUserFields(Object finalPayload, Map<String, Object> streamedEndData) {
        Map<String, Object> uf = GraphWorkflowRun.userFieldsOf(finalPayload);
        if (GraphWorkflowRun.answerOf(uf).isEmpty() && streamedEndData != null) {
            // 空载荷回退：workflow_final 的 userFields 为空时，取流式 end 信封的 userFields
            // （IR isStreamOut 路径下最终答案只出现在信封里，实测契约）
            uf = GraphWorkflowRun.userFieldsOf(streamedEndData);
        }
        return uf;
    }

    /**
     * Last non-blank answer recorded by {@code jiuwen.message} nodes (Python
     * {@code message_outputs} runtime context).
     *
     * @param session workflow session (nullable)
     * @return last message answer, or empty string
     */
    private static String lastMessageOutputAnswer(WorkflowSession session) {
        if (session == null) {
            return "";
        }
        Object raw = null;
        try {
            java.util.List<Map<String, Object>> mirrored =
                    FlowMessageEngine.drainSessionMessageOutputs(session.getSessionId());
            if (!mirrored.isEmpty()) {
                for (int i = mirrored.size() - 1; i >= 0; i--) {
                    Object value = mirrored.get(i).get("output");
                    if (value == null || String.valueOf(value).isBlank()) {
                        value = mirrored.get(i).get(ANSWER);
                    }
                    if (value != null && !String.valueOf(value).isBlank()) {
                        return String.valueOf(value);
                    }
                }
            }
            raw = session.getState("message_outputs");
            com.openjiuwen.core.session.BaseSession inner = session.getInner();
            if (!(raw instanceof List<?>) && inner != null && inner.state() != null) {
                Map<String, Object> dump = inner.state().dump();
                raw = findMessageOutputs(dump).orElse(null);
                if (!(raw instanceof List<?>)) {
                    String messageAnswer = findMessageAnswer(dump);
                    if (!messageAnswer.isEmpty()) {
                        return messageAnswer;
                    }
                }
            }
        } catch (IllegalStateException | ClassCastException
                | NullPointerException | IllegalArgumentException e) {
            raw = null;
        }
        if (!(raw instanceof List<?> list)) {
            return "";
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (!(list.get(i) instanceof Map<?, ?> record)) {
                continue;
            }
            Object value = record.get(ANSWER);
            if (value == null || String.valueOf(value).isBlank()) {
                value = record.get("result");
            }
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    /**
     * Recursively locate the {@code message_outputs} list in a session state dump
     * ({@code updateGlobal} nests it under the message node id).
     *
     * @param node dump node (map/list/value)
     * @return message_outputs list, or empty when absent
     */
    private static Optional<Object> findMessageOutputs(Object node) {
        if (node instanceof Map<?, ?> map) {
            Object direct = map.get("message_outputs");
            if (direct instanceof List<?>) {
                return Optional.of(direct);
            }
            for (Object value : map.values()) {
                Optional<Object> found = findMessageOutputs(value);
                if (found.isPresent()) {
                    return found;
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object value : list) {
                Optional<Object> found = findMessageOutputs(value);
                if (found.isPresent()) {
                    return found;
                }
            }
        } else {
            return Optional.empty();
        }
        return Optional.empty();
    }

    /**
     * Recursively find a user-visible message node record in a session state dump
     * ({@code node_type=jiuwen.message/message} with a non-blank answer).
     *
     * @param node dump node
     * @return message answer, or empty string
     */
    private static String findMessageAnswer(Object node) {
        if (node instanceof Map<?, ?> map) {
            String direct = messageNodeAnswer(map);
            if (!direct.isEmpty()) {
                return direct;
            }
            for (Object value : map.values()) {
                String found = findMessageAnswer(value);
                if (!found.isEmpty()) {
                    return found;
                }
            }
        } else if (node instanceof List<?> list) {
            for (Object value : list) {
                String found = findMessageAnswer(value);
                if (!found.isEmpty()) {
                    return found;
                }
            }
        } else {
            return "";
        }
        return "";
    }

    /**
     * User-visible answer carried by one session-dump node when it is a
     * {@code jiuwen.message}/{@code message} record.
     *
     * @param map dump node map
     * @return the record's non-blank answer, or empty string when the node is not a message record
     */
    private static String messageNodeAnswer(Map<?, ?> map) {
        Object nodeType = map.get("node_type");
        if (nodeType == null) {
            return "";
        }
        String type = String.valueOf(nodeType);
        if (!"jiuwen.message".equals(type) && !"message".equals(type)) {
            return "";
        }
        Object answer = map.get("answer");
        if (answer == null || String.valueOf(answer).isBlank()) {
            answer = map.get("result");
        }
        if (answer != null && !String.valueOf(answer).isBlank()) {
            return String.valueOf(answer);
        }
        return "";
    }

    private static Map<String, Object> messageEndFrame(Map<String, Object> data) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "message_end");
        frame.put("index", 0);
        frame.put("data", data == null ? new LinkedHashMap<>() : data);
        return frame;
    }

    private static Map<String, Object> workflowEndFrame(Map<String, Object> data) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "workflow_end");
        frame.put("index", 1);
        frame.put("data", data == null ? new LinkedHashMap<>() : data);
        return frame;
    }

    private static Map<String, Object> interruptFrame(Map<String, Object> data) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "controller_interrupt");
        frame.put("index", 0);
        frame.put("data", data == null ? new LinkedHashMap<>() : data);
        return frame;
    }

    /**
     * OUTPUT chunk → partial_content 转发帧
     *
     * @param output core {@code Workflow.stream} 的 OUTPUT chunk
     * @return partial_content 转发帧（type/index/data）
     */
    private static Map<String, Object> outputFrame(OutputSchema output) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "partial_content");
        frame.put("index", output.getIndex());
        frame.put("data", payloadMap(output.getPayload()));
        return frame;
    }

    /**
     * 自定义 chunk（questioner publishInterrupt 的 partial_content 等）原样透传
     *
     * @param custom core {@code Workflow.stream} 的 CustomSchema chunk
     * @return partial_content 转发帧（data 透传 custom properties）
     */
    private static Map<String, Object> customFrame(CustomSchema custom) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "partial_content");
        frame.put("index", 0);
        Map<String, Object> data = new LinkedHashMap<>();
        if (custom.getProperties() != null) {
            data.putAll(custom.getProperties());
        }
        frame.put("data", data);
        return frame;
    }

    /**
     * Whether a core custom chunk is the QA {@code message_end} carrying a rendered struct card
     * (Python {@code flow_qa._write_interaction_stream}: {@code is_struct_message=True}).
     *
     * @param custom custom chunk
     * @return true for a user-visible QA struct message_end
     */
    private static boolean isQaStructMessageEnd(CustomSchema custom) {
        Map<String, Object> props = custom.getProperties();
        if (props == null || !"message_end".equals(String.valueOf(props.get("type")))) {
            return false;
        }
        if (!(props.get("data") instanceof Map<?, ?> data)) {
            return false;
        }
        return Boolean.TRUE.equals(data.get("is_struct_message"))
                && !Boolean.FALSE.equals(data.get("need_reply"));
    }

    /**
     * Unwrap the custom chunk envelope {@code {type, index, data}} so the controller sees the
     * same frame shape as Python's forwarded custom stream.
     *
     * @param custom custom chunk
     * @return frame map
     */
    private static Map<String, Object> customEnvelopeFrame(CustomSchema custom) {
        Map<String, Object> props = custom.getProperties();
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", props.getOrDefault("type", "partial_content"));
        frame.put("index", props.getOrDefault("index", 0));
        frame.put("data", payloadMap(props.get("data")));
        return frame;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadMap(Object payload) {
        if (payload instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (payload != null) {
            out.put("payload", payload);
        }
        return out;
    }
}
