/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import com.moaagent.agent.execution.LocalAgentDelegate;
import com.moaagent.agent.execution.LocalExecutionRequest;
import com.moaagent.agent.execution.local.LocalDelegationIds;
import com.moaagent.agent.interaction.ConversationInteractionContext;
import com.moaagent.agent.interaction.EventEmitters;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.OutputEvent;
import com.moaagent.agent.interaction.narration.NarrationOutput;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Cancellations;
import com.moaagent.agent.support.Json;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;
import com.openjiuwen.service.adapters.agentcore.ext.context.RemoteResponseMetadataAccessor;
import com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * 在本进程内创建和调用 Skill 智能体，管理中断续接及资源释放。
 *
 * @since 0.1.0
 */
public final class LocalSkillDelegate implements LocalAgentDelegate {
    /**
     * 会话持久化状态使用的字段键。
     */
    public static final String STATE_KEY = "__moa_local_skill_delegate__";
    private static final Logger LOG = LoggerFactory.getLogger(LocalSkillDelegate.class);
    private static final int MAX_COMPLETION_FACTS_BYTES = 8192;

    private final Function<String, BiFunction<String, NarrationOutput, DeepAgent>> factories;
    private final ProgressNarrationCoordinator progress;
    private final SkillCompletionFactsProvider completionFacts;

    public LocalSkillDelegate(Function<String, DeepAgent> factory) {
        this((execution, output) -> factory.apply(execution), ProgressNarrationCoordinator.disabled());
    }

    /**
     * 创建本地 Skill 委托器，并将展示事件直接写入父请求；业务返回值及中断恢复仍走原子流。
     *
     * @param factory 按执行标识和展示输出创建本地 Skill 实例的工厂
     * @param progress 请求级进度话术协调器
     */
    public LocalSkillDelegate(BiFunction<String, NarrationOutput, DeepAgent> factory,
            ProgressNarrationCoordinator progress) {
        var checked = java.util.Objects.requireNonNull(factory);
        this.factories = definition -> checked;
        this.progress = java.util.Objects.requireNonNull(progress);
        this.completionFacts = (definition, operation, result) -> Map.of();
    }

    public LocalSkillDelegate(Map<String, BiFunction<String, NarrationOutput, DeepAgent>> factories,
            ProgressNarrationCoordinator progress) {
        this(factories, progress, (definition, operation, result) -> Map.of());
    }

    public LocalSkillDelegate(Map<String, BiFunction<String, NarrationOutput, DeepAgent>> factories,
            ProgressNarrationCoordinator progress, SkillCompletionFactsProvider completionFacts) {
        if (factories.isEmpty()) {
            throw new IllegalArgumentException("必须部署至少一个本地 Skill 定义");
        }
        this.factories = Map.copyOf(factories)::get;
        this.progress = java.util.Objects.requireNonNull(progress);
        this.completionFacts = java.util.Objects.requireNonNull(completionFacts);
    }

    @Override
    public Step start(AgentSessionApi parent, String parentCallId, LocalExecutionRequest request) {
        return advance(parent, parentCallId, java.util.Objects.requireNonNull(request), null);
    }

    @Override
    public Step resume(AgentSessionApi parent, String parentCallId, Object answer) {
        return advance(parent, parentCallId, null, java.util.Objects.requireNonNull(answer));
    }

    private Step advance(AgentSessionApi parent, String parentCallId, LocalExecutionRequest launch, Object answer) {
        Map<String, Object> pending = Json.object(parent.getState(STATE_KEY));
        validatePendingCall(parentCallId, launch == null, pending);
        String execution = launch == null ? String.valueOf(pending.get("execution"))
                : launch.executionId();
        String definition = launch == null ? String.valueOf(pending.get("definition")) : launch.agentId();
        var executionContext = new ExecutionContext(parentCallId, execution, definition, launch == null);
        var selectedFactory = factories.apply(definition);
        if (selectedFactory == null) {
            throw new IllegalArgumentException("本地 Skill 定义不存在或未获授权");
        }
        String identity = definition + ":" + execution;
        Object query = launch == null ? resumeInput(pending, answer) : launchInput(launch);
        return runChild(new ChildContext(parent, parentCallId, pending, executionContext), selectedFactory, identity,
                query);
    }

    private Step runChild(ChildContext context, BiFunction<String, NarrationOutput, DeepAgent> selectedFactory,
            String identity, Object query) {
        AgentSessionApi parent = context.parent();
        String parentCallId = context.parentCallId();
        Map<String, Object> pending = context.pending();
        ExecutionContext executionContext = context.executionContext();
        String sessionId = null;
        Iterator<Object> stream = null;
        DeepAgent agent = null;
        AgentSession child = null;
        var output = new LocalSkillOutput(parent, parentCallId);
        String outcome = "failed";
        try {
            String agentId = UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8)).toString();
            agent = selectedFactory.apply(agentId, output);
            sessionId = parent.getSessionId() + ":local-skill:"
                    + UUID.nameUUIDFromBytes(agent.getCard().getId().getBytes(StandardCharsets.UTF_8));
            child = createChild(parent, agent, sessionId, pending, executionContext);
            LOG.info("[MOA-LOCAL-DELEGATE] session={} agent={} action={}", parent.getSessionId(),
                    agent.getCard().getId(), executionContext.resuming() ? "resume" : "start");
            Map<String, Object> inputs = Map.of("query", query, "conversation_id", sessionId);
            // 嵌入式 Skill 直接使用显式子会话，调用结束后读取回传的业务状态。
            child.preRun(Map.of("inputs", inputs));
            ToolCallInterruptRequest interruption;
            try {
                stream = agent.stream(inputs, child, List.of(StreamMode.OUTPUT));
                interruption = consumeStream(parent, parentCallId, stream);
            } finally {
                child.postRun();
            }
            Step step = completeStep(parent, executionContext, child, interruption);
            outcome = interruption == null ? "request_finished" : "tool_handoff";
            return step;
        } catch (InterruptedException exception) {
            throw Cancellations.propagate("MOA-LOCAL-DELEGATE interrupted", exception);
        } catch (Exception exception) {
            return failExecution(parent, exception);
        } finally {
            try {
                if (child != null) {
                    progress.endRequest(child, outcome);
                }
            } finally {
                output.close();
                cleanup(parent, sessionId, stream, agent);
            }
        }
    }

    private record ChildContext(AgentSessionApi parent, String parentCallId, Map<String, Object> pending,
            ExecutionContext executionContext) {
    }

    private static void validatePendingCall(String parentCallId, boolean resuming, Map<String, Object> pending) {
        if (!resuming && !pending.isEmpty() || resuming && (pending.isEmpty()
                || !parentCallId.equals(pending.get("parent_call")))) {
            throw new IllegalStateException("本地 Skill 委派与当前挂起调用不匹配");
        }
    }

    private static Step failExecution(AgentSessionApi parent, Exception exception) {
        parent.updateState(Map.of(STATE_KEY, "{}"));
        LOG.warn("[MOA-LOCAL-DELEGATE] session={} action=failed errorType={}",
                parent.getSessionId(), exception.getClass().getSimpleName());
        return new Step(null, failed("LOCAL_SKILL_EXECUTION_FAILED"), Map.of());
    }

    private static AgentSession createChild(AgentSessionApi parent, DeepAgent agent, String sessionId,
            Map<String, Object> pending, ExecutionContext executionContext) {
        if (parent instanceof AgentSession api && agent.getCard().getId().equals(api.getAgentId())) {
            throw new IllegalStateException("本地 Skill 与父智能体不能使用相同 Agent ID");
        }
        Map<String, Object> envs = parent.getEnvs() != null
                ? new LinkedHashMap<>(parent.getEnvs()) : new LinkedHashMap<>();
        envs.remove(ResponseMetadataAccessor.RESPONSE_METADATA);
        envs.remove(ConversationInteractionContext.ENV_KEY);
        envs.remove(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV);
        Map<String, Object> exchange = executionContext.resuming()
                ? IntentHandoff.projection(Json.object(pending.get("serviceLeadOut")))
                : IntentHandoff.current(parent);
        if (!exchange.isEmpty()) {
            envs.put(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV, exchange);
        }
        Map<String, Object> remote = Map.of();
        if (executionContext.resuming() && pending.get("child_call") instanceof String childCall) {
            remote = Map.of(childCall, RemoteResponseMetadataAccessor.forToolCall(parent,
                            LocalDelegationIds.external(executionContext.parentCallId(), childCall)));
        }
        envs.put(RemoteResponseMetadataAccessor.REMOTE_RESPONSE_METADATA, remote);
        AgentSession child = AgentSessions.create(sessionId, envs, agent.getCard(), List.of(StreamMode.OUTPUT));
        child.withTenantContext(parent.getTenantContext());
        return child;
    }

    private static ToolCallInterruptRequest consumeStream(AgentSessionApi parent, String parentCallId,
            Iterator<Object> stream) throws InterruptedException {
        ToolCallInterruptRequest interruption = null;
        while (stream.hasNext()) {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            Object raw = stream.next();
            if (!(raw instanceof OutputSchema output)) {
                continue;
            }
            if (("__interaction__".equals(output.getType()) || "interaction".equals(output.getType()))
                    && output.getPayload() instanceof InteractionOutput interaction
                    && interaction.getValue() instanceof ToolCallInterruptRequest request) {
                if (interruption != null) {
                    throw new IllegalStateException("本地 Skill 只允许串行中断");
                }
                interruption = request;
            } else if ("custom".equals(output.getType())) {
                relay(parent, parentCallId, output);
            } else if ("error".equals(output.getType())) {
                throw new IllegalStateException("本地 Skill 执行失败");
            } else {
                continue;
            }
        }
        return interruption;
    }

    private Step completeStep(AgentSessionApi parent, ExecutionContext executionContext, AgentSession child,
            ToolCallInterruptRequest interruption) {
        String parentCallId = executionContext.parentCallId();
        String execution = executionContext.execution();
        String definition = executionContext.definition();
        SkillSession state = SkillSession.load(child).orElse(null);
        Map<String, Object> outcome = state != null && execution.equals(state.getExecutionId()) && !"ACTIVE"
                .equals(state.getState())
                ? SkillOutput.result(state.getOutcome()) : Map.of();
        if (interruption != null) {
            if (!outcome.isEmpty()) {
                throw new IllegalStateException("本地 Skill 同时返回中断与结束结果");
            }
            Map<String, Object> saved = new LinkedHashMap<>(Map.of("execution", execution, "parent_call", parentCallId,
                    "child_call", interruption.getToolCallId(), "definition", definition));
            Map<String, Object> exchange = IntentHandoff.projection(Json.object(
                    child.getEnv(IntentHandoff.LOCAL_SKILL_EXCHANGE_ENV)));
            if (!exchange.isEmpty()) {
                saved.put("serviceLeadOut", exchange);
            }
            parent.updateState(Map.of(STATE_KEY, Json.write(saved)));
            LOG.info(("[MOA-LOCAL-DELEGATE] session={} execution={} parentCall={} childCall={} "
                    + "action=forward_interrupt kind={} adapter={}"),
                    parent.getSessionId(), execution, parentCallId, interruption.getToolCallId(),
                    interruption.getExtraFields().get("_interrupt_kind"),
                    interruption.getExtraFields().get("agentName"));
            return new Step(forward(interruption), null, Map.of());
        }
        parent.updateState(Map.of(STATE_KEY, "{}"));
        LOG.info("[MOA-LOCAL-DELEGATE] session={} action=complete status={} success={}",
                parent.getSessionId(), outcome.get("status"), outcome.get("success"));
        return new Step(null, outcome.isEmpty() ? failed("MISSING_SKILL_OUTCOME") : outcome,
                state != null && Boolean.TRUE.equals(outcome.get("success"))
                        ? state.getResponseMetadata() : Map.of(),
                state != null && Boolean.TRUE.equals(outcome.get("success"))
                        ? projectCompletionFacts(definition, state) : Map.of());
    }

    private Map<String, Object> projectCompletionFacts(String definition, SkillSession state) {
        try {
            var latest = state.getResultVersions().entrySet().stream()
                    .max(java.util.Map.Entry.comparingByValue()).orElse(null);
            if (latest == null) {
                return Map.of();
            }
            Map<String, Object> result = Json.object(state.getResults().get(latest.getKey()));
            Map<String, Object> facts = completionFacts.project(definition, latest.getKey(), Map.copyOf(result));
            if (facts == null || facts.isEmpty()) {
                return Map.of();
            }
            String snapshot = Json.write(facts);
            if (snapshot.getBytes(StandardCharsets.UTF_8).length > MAX_COMPLETION_FACTS_BYTES) {
                return Map.of();
            }
            return Json.object(snapshot);
        } catch (IllegalArgumentException | IllegalStateException exception) {
            LOG.warn("[MOA-LOCAL-DELEGATE] action=completion_facts_failed kind=invalid_result errorType={}",
                    exception.getClass().getSimpleName());
            return Map.of();
        } catch (RuntimeException exception) {
            // 事实投影 SPI 失败不能改变主业务结果，未知异常也只能丢弃附加事实。
            LOG.warn("[MOA-LOCAL-DELEGATE] action=completion_facts_failed kind=unexpected errorType={}",
                    exception.getClass().getSimpleName());
            return Map.of();
        }
    }

    private static void cleanup(AgentSessionApi parent, String sessionId, Iterator<Object> stream, DeepAgent agent) {
        CancellationException cancellation = null;
        if (stream instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (InterruptedException exception) {
                cancellation = Cancellations.propagate("MOA-LOCAL-DELEGATE close interrupted", exception);
            } catch (Exception exception) {
                LOG.warn("[MOA-LOCAL-DELEGATE] action=close_failed errorType={}", exception.getClass().getSimpleName());
            }
        }
        try {
            if (agent != null) {
                agent.close();
            }
            if (sessionId != null && Json.object(parent.getState(STATE_KEY)).isEmpty()) {
                Runner.release(sessionId);
            }
        } catch (IllegalStateException exception) {
            LOG.warn("[MOA-LOCAL-DELEGATE] action=cleanup_failed errorType={}", exception.getClass().getSimpleName());
        } catch (Exception exception) {
            LOG.warn("[MOA-LOCAL-DELEGATE] action=cleanup_failed errorType={}", exception.getClass().getSimpleName());
        }
        if (cancellation != null) {
            throw cancellation;
        }
    }

    private static String launchInput(LocalExecutionRequest request) {
        return Json.write(Map.of("protocol", "native_skill_v1", "capability", request.capability(),
                "query", request.query(), "intent", request.intent(), "todoId", request.todoId(),
                "planRevision", request.planRevision(), "idempotencyKey", request.executionId(),
                "taskDisplayName", request.taskDisplayName()));
    }

    private static InteractiveInput resumeInput(Map<String, Object> pending, Object answer) {
        if (answer == null) {
            throw new IllegalArgumentException("本地 Skill 恢复缺少响应");
        }
        Object response = answer;
        if (answer instanceof Map<?, ?> wrapped && wrapped.containsKey(LocalDelegationIds.CHILD_CALL)) {
            if (!pending.get("child_call").equals(wrapped.get(LocalDelegationIds.CHILD_CALL))) {
                throw new IllegalArgumentException("本地 Skill 恢复凭据已过期");
            }
            response = wrapped.get("answer");
        }
        InteractiveInput input = new InteractiveInput();
        input.setUserInputs(Map.of(String.valueOf(pending.get("child_call")), response));
        return input;
    }

    private static InterruptRequest forward(ToolCallInterruptRequest source) {
        InterruptRequest request;
        if (source.getExtraFields().get("questions") != null) {
            AskUserRequest question = new AskUserRequest();
            question.setQuestions(Json.MAPPER.convertValue(source.getExtraFields().get("questions"),
                    new com.fasterxml.jackson.core.type.TypeReference<List<Map<String, Object>>>() { }));
            request = question;
        } else {
            request = new InterruptRequest();
        }
        request.setMessage(source.getMessage());
        Map<String, Object> context = new LinkedHashMap<>(source.getExtraFields());
        context.put(LocalDelegationIds.LOCAL_CONTEXT, true);
        context.put(LocalDelegationIds.CHILD_CALL, source.getToolCallId());
        request.getExtraFields().putAll(context);
        request.setPayloadSchema(source.getPayloadSchema());
        request.setAutoConfirmKey(source.getAutoConfirmKey());
        return request;
    }

    private static void relay(AgentSessionApi parent, String parentCallId, OutputSchema output) {
        Map<String, Object> payload = Json.object(output.getPayload());
        Map<String, Object> event = new LinkedHashMap<>(payload);
        if (event.get("interrupt_id") instanceof String childCall && !childCall.isBlank()) {
            event.put("interrupt_id", LocalDelegationIds.external(parentCallId, childCall));
        }
        synchronized (parent) {
            var forwarded = OutputEvent.fromPayload(event);
            ConversationInteractionContext.output(parent, forwarded, Map.of());
            parent.writeStream(forwarded.toOutputSchema(output.getIndex()));
        }
    }

    /**
     * 子流迭代器会预读下一项；展示事件不经该队列，以免首句等到模型返回才送达父流。
     * 业务展示与进度走同一出口保持顺序；业务返回值、checkpoint 和恢复中断仍通过子流。
     * 输出端仅属于本次 advance，返回下游／用户交互前关闭，旧定时器不能写入后续请求。
     */
    private static final class LocalSkillOutput implements NarrationOutput, AutoCloseable {
        private final AgentSessionApi parent;
        private final String parentCallId;
        private boolean closed;

        private LocalSkillOutput(AgentSessionApi parent, String parentCallId) {
            this.parent = parent;
            this.parentCallId = parentCallId;
        }

        @Override
        public void emit(AgentSessionApi child, FrontendEventType event, Map<String, Object> payload) {
            synchronized (parent) {
                if (!closed) {
                    Map<String, Object> external = new LinkedHashMap<>(payload);
                    if (external.get("interrupt_id") instanceof String call && !call.isBlank()) {
                        external.put("interrupt_id", LocalDelegationIds.external(parentCallId, call));
                    }
                    EventEmitters.emit(AgentCallbackContext.builder().session(parent).build(), event, external);
                }
            }
        }

        @Override
        public void close() {
            synchronized (parent) {
                closed = true;
            }
        }
    }

    private static Map<String, Object> failed(String code) {
        return Map.of("protocol", "native_skill_v1", "success", false, "status", "failed", "error", code);
    }

    private record ExecutionContext(String parentCallId, String execution, String definition, boolean resuming) {
    }
}
