/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import com.moaagent.agent.carryout.SuspendedTaskCarryout;
import com.moaagent.agent.continuation.IntentSwitch;
import com.moaagent.agent.continuation.IntentSwitchPolicy;
import com.moaagent.agent.continuation.IntentSwitchTool;
import com.moaagent.agent.continuation.UnmatchedIntentHandler;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.interaction.CandidateSelection;
import com.moaagent.agent.interaction.EventEmitters;
import com.moaagent.agent.interaction.FrontendEventType;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutDiagnostics;
import com.moaagent.agent.leadout.followup.ServiceLeadOutFollowUpCoordinator;
import com.moaagent.agent.leadout.followup.ServiceLeadOutRoutingContext;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.routing.context.RequestEnvelope;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.agent.routing.selection.FastCandidateSelection;
import com.moaagent.agent.skill.SkillOutput;
import com.moaagent.agent.support.BusinessInvocation;
import com.moaagent.agent.support.InterruptRequests;
import com.moaagent.agent.support.Json;
import com.moaagent.agent.support.LogFields;
import com.moaagent.agent.support.RequestContextAccessor;
import com.openjiuwen.core.common.constants.Constant;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.interaction.InteractionOutput;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.InvokeInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 处理请求路由、快路径执行及意图切换，将需规划的请求交给慢路径。
 *
 * @since 0.1.0
 */
public final class IntentRoutingRail extends AgentRail {
    /**
     * 快路径单任务执行工具名称。
     */
    public static final String FAST_TOOL = "moa_fast_delegate";

    /**
     * 标记新请求需要重置规划上下文的字段。
     */
    public static final String RESET_CONTEXT = "__moa_reset_context__";

    private static final Logger LOGGER = LoggerFactory.getLogger(IntentRoutingRail.class);
    private static final String PENDING_INTERRUPT = "moa.routing.pending_interrupt";

    private final IntentRouter router;
    private final CapabilityDiscovery discovery;
    private final StagePlanningRail planning;
    private final ExecutionEngine engine;
    private final ProgressNarrationCoordinator progress;
    private final ServiceLeadOutFollowUpCoordinator followUp;
    private final IntentSwitchPolicy switchPolicy;
    private final UnmatchedIntentHandler unmatchedHandler;
    private final SuspendedTaskCarryout suspendedCarryout = new SuspendedTaskCarryout();
    private final Object[] selectionLocks = java.util.stream.IntStream.range(0, 64).mapToObj(index -> new Object())
            .toArray();

    public IntentRoutingRail(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine) {
        this(router, discovery, planning, engine, ProgressNarrationCoordinator.disabled());
    }

    public IntentRoutingRail(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine, ProgressNarrationCoordinator progress) {
        this(router, discovery, planning, engine, progress,
                ServiceLeadOutFollowUpCoordinator.disabled());
    }

    public IntentRoutingRail(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine, ProgressNarrationCoordinator progress,
            ServiceLeadOutFollowUpCoordinator followUp) {
        this(router, discovery, planning, engine, progress, followUp, IntentSwitchPolicy.defaults());
    }

    public IntentRoutingRail(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine, ProgressNarrationCoordinator progress,
            ServiceLeadOutFollowUpCoordinator followUp, IntentSwitchPolicy switchPolicy) {
        this(router, discovery, planning, engine, progress, followUp, switchPolicy,
                UnmatchedIntentHandler.propagate());
    }

    public IntentRoutingRail(IntentRouter router, CapabilityDiscovery discovery, StagePlanningRail planning,
            ExecutionEngine engine, ProgressNarrationCoordinator progress,
            ServiceLeadOutFollowUpCoordinator followUp, IntentSwitchPolicy switchPolicy,
            UnmatchedIntentHandler unmatchedHandler) {
        this.switchPolicy = java.util.Objects.requireNonNull(switchPolicy);
        this.unmatchedHandler = java.util.Objects.requireNonNull(unmatchedHandler);
        this.followUp = java.util.Objects.requireNonNull(followUp);
        this.router = router;
        this.discovery = discovery;
        this.planning = planning;
        this.engine = engine;
        this.progress = progress;
        setPriority(2000);
    }

    /**
     * 创建快路径单任务委派工具。
     *
     * @return 创建快路径单任务委派工具
     */
    public static LocalFunction fastTool() {
        return new LocalFunction(ToolCard.builder().name(FAST_TOOL).description("仅供运行时恢复快路径委派")
                .inputParams(Map.of("type", "object", "properties", Map.of())).build(), inputs -> {
                    throw new IllegalStateException("禁止由模型直接调用快路径工具");
                });
    }

    @Override
    public void beforeInvoke(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof InvokeInputs inputs)) {
            return;
        }
        if (ctx.getSession().getState(InterruptConstants.INTERRUPTION_KEY) != null) {
            LOGGER.debug("[MOA-ROUTE] session={} action=continue_interrupted_call", LogFields.session(ctx
                    .getSession()));
            return;
        }
        if (inputs.getQuery() instanceof InteractiveInput) {
            finish(ctx, "该任务已结束或恢复凭据已过期，请重新发起业务请求。");
            return;
        }
        String query = inputs.getQuery() instanceof String text ? text : "";
        if (query == null || query.isBlank()) {
            return;
        }
        StagePlan plan = StagePlanningRail.load(ctx.getSession());
        if (plan.getPhase() != StagePlan.Phase.EMPTY && !plan.terminal()) {
            LOGGER.debug("[MOA-ROUTE] session={} action=continue_plan revision={} phase={}",
                    LogFields.session(ctx.getSession()), plan.getRevision(), plan.getPhase());
            return;
        }
        String currentQuery = RequestEnvelope.query(query);
        IntentSwitch.resetCount(ctx.getSession());
        IntentHandoff.beginRequest(ctx.getSession());
        try {
            var handoff = IntentHandoff.incoming(ctx.getSession(), currentQuery);
            if (handoff.isPresent()) {
                ServiceLeadOutRoutingContext.clear(ctx.getSession());
                route(ctx, query);
                return;
            }
        } catch (IllegalArgumentException exception) {
            finish(ctx, "交接上下文无效，未执行任何新任务，请重新发起请求。");
            return;
        }
        route(ctx, query);
    }

    private void route(AgentCallbackContext ctx, String rawQuery) {
        String query = RequestEnvelope.query(rawQuery);
        String explicit = RequestEnvelope.intent(rawQuery);
        ServiceLeadOutRoutingContext.clear(ctx.getSession());
        if (presentSuspendedTasks(ctx, query)) {
            return;
        }
        try {
            BusinessInvocation.run(() -> prepareLeadOutContext(ctx, query));
        } catch (BusinessInvocation.Failure exception) {
            finish(ctx, "意图分析暂时不可用，未执行任何新任务，请稍后重试。");
            return;
        }
        planning.clearServiceLeadOut(ctx.getSession());
        IntentRouter.Decision decision = router.route(query, explicit, ctx.getSession());
        dispatchDecision(ctx, query, explicit, decision);
    }

    private void prepareLeadOutContext(AgentCallbackContext ctx, String query) {
        var incoming = IntentHandoff.incoming(ctx.getSession(), query);
        if (incoming.isPresent()) {
            ServiceLeadOutRoutingContext.save(ctx.getSession(), query, incoming.orElseThrow().serviceLeadOut());
        } else {
            var snapshot = followUp.snapshot(ctx.getSession()).orElse(null);
            if (snapshot != null) {
                Map<String, Object> context = new LinkedHashMap<>(followUp.context(snapshot, query));
                StagePlan previous = StagePlanningRail.load(ctx.getSession());
                context.put("sourceAgent", previous.getTodos().stream()
                        .filter(todo -> snapshot.sourceTask().equals(todo.getId()) && todo.getBinding() != null)
                        .map(todo -> todo.getBinding().adapter()).findFirst().orElse(""));
                ServiceLeadOutRoutingContext.save(ctx.getSession(), query, context);
            }
        }
        LOGGER.info("[MOA-LEAD-OUT] session={} action=route_context source={} snapshot={}",
                LogFields.session(ctx.getSession()), incoming.isPresent() ? "handoff" : "session",
                ServiceLeadOutDiagnostics.summary(
                        ServiceLeadOutRoutingContext.current(ctx.getSession())));
    }

    private void dispatchDecision(AgentCallbackContext ctx, String query, String explicit,
            IntentRouter.Decision decision) {
        dispatchDecision(ctx, query, explicit, decision, null);
    }

    private void dispatchDecision(AgentCallbackContext ctx, String query, String explicit,
            IntentRouter.Decision decision, CandidateCard inScopeSource) {
        if (decision.action() == IntentRouter.Action.REPLY) {
            LOGGER.info("[MOA-ROUTE] session={} path=REPLY reason={} answerChars={}",
                    LogFields.session(ctx.getSession()), LogFields.text(decision.reason()),
                    decision.answer() instanceof String text ? text.length() : -1);
            decision.metadata().forEach((key, value) ->
                    com.openjiuwen.service.adapters.agentcore.ext.context.ResponseMetadataAccessor.put(
                            ctx.getSession(), key, value));
            // 直接回复绕过模型终答轨道，须显式输出前端读取的 custom.payload.content。
            EventEmitters.emit(ctx, FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", decision.answer()));
            // ReAct 流式终答读取 output；answer 字段不会进入公开应答流。
            ctx.requestForceFinish(Map.of("result_type", "answer", "output", decision.answer()));
            return;
        }
        if (decision.action() == IntentRouter.Action.SELECT && decision.selectionLimit() > 3) {
            selectHandoff(ctx, query, decision);
            return;
        }
        if (decision.action() == IntentRouter.Action.BLOCKED) {
            LOGGER.warn("[MOA-ROUTE] session={} path=BLOCKED reason={}", LogFields.session(ctx.getSession()),
                    decision.reason());
            finish(ctx, "意图分析暂时不可用，未执行任何新任务，请稍后重试。");
            return;
        }
        startRequest(ctx, query, explicit, decision, inScopeSource);
    }

    private void selectHandoff(AgentCallbackContext ctx, String query, IntentRouter.Decision decision) {
        if (!decision.candidates().isEmpty() && decision.candidates().size() <= 32
                && decision.candidates().stream().allMatch(engine::supports)) {
            planning.beginRequest(ctx.getSession(), query, decision.candidates());
            ctx.getSession().updateState(Map.of(RESET_CONTEXT, true));
            publishFastInterrupt(ctx, FastCandidateSelection.startHandoff(ctx.getSession()));
        } else {
            finish(ctx, "请明确您希望办理的具体服务，当前尚未执行任何新任务。");
        }
    }

    private void startRequest(AgentCallbackContext ctx, String query, String explicit, IntentRouter.Decision decision,
            CandidateCard inScopeSource) {
        CandidateResolution resolution;
        try {
            resolution = resolveCandidates(ctx, query, explicit, decision);
        } catch (BusinessInvocation.Failure exception) {
            finish(ctx, "能力召回暂时不可用，未执行任何新任务，请稍后重试。");
            return;
        }
        if (resolution.candidates().isEmpty()) {
            LOGGER.info("[MOA-ROUTE] session={} path=UNMATCHED reason={} intentCandidateCount={}"
                            + " catalogRecallCount={} inScopeSourcePresent={}",
                    LogFields.session(ctx.getSession()), LogFields.text(decision.reason()),
                    decision.candidates().size(), resolution.recalledCount(), inScopeSource != null);
            // Existing controllers own fine-grained in-scope intents that need not be in the MOA catalog.
            if (inScopeSource != null && !explicit.isBlank()) {
                routeInScope(ctx, inScopeSource, explicit, query);
            } else {
                finishUnmatched(ctx, query, explicit);
            }
            return;
        }
        LOGGER.info(("[MOA-ROUTE] session={} path={} reason={} intentCandidateCount={} "
                + "catalogRecallCount={} planningCandidateCount={} candidates={}"),
                LogFields.session(ctx.getSession()), resolution.fast() ? "FAST"
                        : resolution.fastSelection() ? "FAST_SELECT" : "SLOW",
                "arbitrated_multiple".equals(resolution.decision().reason())
                        && resolution.decision().candidates().size() > 3
                        ? "arbitration_candidate_limit"
                        : (resolution.decision().fast() && !resolution.fast()
                                || "arbitrated_multiple".equals(resolution.decision().reason())
                                && !resolution.fastSelection())
                        ? "executor_unsupported" : resolution.decision().reason(),
                resolution.decision().candidates().size(),
                resolution.recalledCount(), resolution.candidates().size(),
                LogFields.candidates(new ArrayList<>(resolution.candidates().values())));
        planning.beginRequest(ctx.getSession(), query, new ArrayList<>(resolution.candidates().values()));
        ctx.getSession().updateState(Map.of(RESET_CONTEXT, true));
        if (resolution.fast()) {
            delegateFast(ctx, resolution.decision().candidates().get(0), query);
            return;
        }
        if (resolution.fastSelection()) {
            publishFastInterrupt(ctx, FastCandidateSelection.start(ctx.getSession()));
        }
    }

    private CandidateResolution resolveCandidates(AgentCallbackContext ctx, String query, String explicit,
            IntentRouter.Decision decision) {
        Map<String, CandidateCard> candidates = new LinkedHashMap<>();
        decision.candidates().forEach(card -> candidates.put(card.id(), card));
        IntentRouter.Decision resolved = resolveReference(ctx, query, explicit, decision, candidates);
        boolean fast = resolved.fast() && engine.supports(resolved.candidates().get(0));
        boolean fastSelection = isFastSelection(resolved);
        if (fast || fastSelection) {
            return new CandidateResolution(resolved, candidates, 0, fast, fastSelection);
        }
        List<CandidateCard> recalled = recallCandidates(ctx, query, resolved);
        return new CandidateResolution(resolved, filterCandidates(ctx, query, resolved, recalled), recalled.size(),
                false, false);
    }

    private boolean isFastSelection(IntentRouter.Decision decision) {
        return decision.action() == IntentRouter.Action.SELECT && !decision.candidates().isEmpty()
                && decision.candidates().size() <= decision.selectionLimit()
                && decision.candidates().stream().allMatch(engine::supports);
    }

    private List<CandidateCard> recallCandidates(AgentCallbackContext ctx, String query,
            IntentRouter.Decision decision) {
        return BusinessInvocation.call(() -> List.copyOf(progress.call(ctx.getSession(),
                NarrationStage.CAPABILITY_DISCOVERY, Map.of("action", "recall"), () -> discovery.recall(
                        new RoutingAnalysisInput(query, IntentHandoff.visibleLeadOut(ctx.getSession(), query)),
                        List.copyOf(decision.candidates())))));
    }

    private Map<String, CandidateCard> filterCandidates(AgentCallbackContext ctx, String query,
            IntentRouter.Decision decision, List<CandidateCard> recalled) {
        IntentHandoff handoff = IntentHandoff.incoming(ctx.getSession(), query).orElse(null);
        Map<String, CandidateCard> candidates = new LinkedHashMap<>();
        for (CandidateCard card : recalled) {
            if (handoff != null && !handoff.candidateCapabilityIds().isEmpty()
                    && !handoff.candidateCapabilityIds().contains(card.id())) {
                continue;
            }
            if ("user_choice_reference".equals(decision.reason())
                    && decision.candidates().stream().noneMatch(choice -> choice.id().equals(card.id()))) {
                continue;
            }
            candidates.put(card.id(), card);
        }
        return candidates;
    }

    private IntentRouter.Decision resolveReference(AgentCallbackContext ctx, String query, String explicit,
            IntentRouter.Decision decision, Map<String, CandidateCard> candidates) {
        if (explicit.isBlank() && ("SINGLE".equals(decision.reason()) || decision.reason()
                .startsWith("arbitration_"))) {
            var resolved = CandidateChoices.resolve(ctx.getSession(), query, new ArrayList<>(candidates
                    .values()));
            if (resolved.isPresent()) {
                CandidateCard reference = resolved.orElseThrow();
                LOGGER.info("[MOA-REFERENCE] session={} source=user_candidate_choice outcome=RESOLVED candidate={}",
                        LogFields.session(ctx.getSession()), LogFields.candidate(reference));
                candidates.clear();
                candidates.put(reference.id(), reference);
                return IntentRouter.Decision.slow(List.of(reference), "user_choice_reference");
            }
        }
        return decision;
    }

    private boolean presentSuspendedTasks(AgentCallbackContext ctx, String query) {
        if (suspendedCarryout.matches(query)) {
            LOGGER.info("[MOA-ROUTE] session={} path=LOCAL reason=suspended_tasks_query", LogFields.session(ctx
                    .getSession()));
            finish(ctx, suspendedCarryout.present(ctx, true));
            return true;
        }
        return false;
    }

    private void delegateFast(AgentCallbackContext ctx, CandidateCard candidate, String query) {
        Optional<InterruptRequest> request = planning.startFast(ctx.getSession(), candidate, query);
        if (request.isEmpty()) {
            Map<String, Object> signal = IntentSwitch.takePending(ctx.getSession());
            if (!signal.isEmpty()) {
                handleIntentSwitch(ctx, null, signal, StagePlanningRail.load(ctx.getSession()));
                return;
            }
            finishFast(ctx);
            return;
        }
        publishFastInterrupt(ctx, request.orElseThrow());
    }

    private void publishFastInterrupt(AgentCallbackContext ctx, InterruptRequest request) {
        StagePlan plan = StagePlanningRail.load(ctx.getSession());
        ToolCall call = ToolCall.builder().id(plan.getPendingCall()).name(plan.getPendingTool()).arguments("{}")
                .build();
        request.putExtraField("interrupt_id", call.getId());
        ToolInterruptEntry entry = new ToolInterruptEntry();
        entry.setToolCall(call);
        entry.setInterruptRequests(Map.of(call.getId(), request));
        ToolInterruptionState state = new ToolInterruptionState();
        state.setIteration(0);
        state.setInterruptedTools(Map.of(call.getId(), entry));
        state.setOriginalQuery(plan.getRequest());
        state.getPendingRailIds().put(call.getId(), "stage_execute_next".equals(call.getName())
                ? StagePlanningRail.class.getName() : getClass().getName());
        // beforeInvoke 中先结束本轮，避免新版 ReAct 将刚创建的中断视为本轮待恢复调用。
        // 原生状态在 afterInvoke 保存，供下一次请求恢复。
        if (ctx.getInputs() instanceof InvokeInputs) {
            ctx.getExtra().put(PENDING_INTERRUPT, state);
        } else {
            ctx.getSession().updateState(Map.of(InterruptConstants.INTERRUPTION_KEY, state));
        }
        boolean localContext = Boolean.TRUE.equals(request.getExtraFields().get(
                com.moaagent.agent.execution.local.LocalDelegationIds.LOCAL_CONTEXT));
        if (request instanceof AskUserRequest choice && !localContext) {
            EventEmitters.emit(ctx, FrontendEventType.INTERRUPT_START, Map.of("tool", call.getName(),
                    "content", choice.getMessage(), "questions", choice.getQuestions(),
                    "stage_kind", "fast_candidate_selection", "interrupt_id", call.getId()));
            LOGGER.info("[MOA-FAST-SELECT] session={} action=await_selection candidateCount={} callId={}",
                    LogFields.session(ctx.getSession()), plan.getRecalled().size(), LogFields.text(call.getId()));
        }
        ToolCallInterruptRequest payload = ToolCallInterruptRequest.fromToolCall(request, call);
        ctx.requestForceFinish(Map.of("result_type", "interrupt", "interrupt_ids", List.of(call.getId()),
                "state", List.of(new OutputSchema(Constant.INTERACTION, 0,
                        new InteractionOutput(call.getId(), payload)))));
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs) || inputs.getToolCall() == null) {
            return;
        }
        if (!(inputs.getToolCall() instanceof ToolCall call)) {
            return;
        }
        if (FastCandidateSelection.TOOL.equals(call.getName())) {
            synchronized (selectionLocks[Math.floorMod(ctx.getSession().getSessionId().hashCode(), selectionLocks
                    .length)]) {
                resumeFastSelection(ctx, inputs, call);
            }
            return;
        }
        if (!FAST_TOOL.equals(call.getName()) && !"stage_execute_next".equals(call.getName())) {
            return;
        }
        resumeStageExecution(ctx, inputs, call);
    }

    private void resumeStageExecution(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall call) {
        Optional<Object> resumed = resumeAnswer(ctx, call);
        if (resumed.isEmpty()) {
            return;
        }
        Object answer = resumed.orElseThrow();
        StagePlan plan = StagePlanningRail.load(ctx.getSession());
        if (isStaleCallback(ctx, inputs, call, plan)) {
            return;
        }
        boolean skill = plan.getTodos().stream().anyMatch(todo -> todo.getStatus() == StagePlan.Status.RUNNING
                && todo.getBinding() != null && todo.getBinding().kind() == CandidateCard.Kind.SKILL);
        if (!skill && IntentSwitch.detected(answer)) {
            handleIntentSwitch(ctx, inputs, answer, plan);
            return;
        }
        if (FAST_TOOL.equals(call.getName())) {
            resumeFastTool(ctx, inputs, call, answer, plan);
        }
    }

    private Optional<Object> resumeAnswer(AgentCallbackContext ctx, ToolCall call) {
        String railId = "stage_execute_next".equals(call.getName())
                ? StagePlanningRail.class.getName() : getClass().getName();
        return InterruptRequests.userInput(ctx, call, railId);
    }

    private boolean isStaleCallback(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall call, StagePlan plan) {
        if (call.getId().equals(plan.getPendingCall()) && call.getName().equals(plan.getPendingTool())) {
            return false;
        }
        LOGGER.warn("[MOA-CALLBACK] session={} action=ignore_stale revision={} tool={} callId={}",
                LogFields.session(ctx.getSession()), plan.getRevision(), LogFields.text(call.getName()),
                LogFields.text(call.getId()));
        reject(ctx, inputs, "恢复凭据已过期，忽略重复回调。");
        finish(ctx, "该任务回调已处理。");
        return true;
    }

    private void resumeFastTool(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall call, Object answer,
            StagePlan plan) {
        Optional<InterruptRequest> pending = planning.finishFast(ctx.getSession(), call, answer);
        if (pending.isPresent()) {
            InterruptRequest request = pending.orElseThrow();
            request.putExtraField("interrupt_id", call.getId());
            throw new com.openjiuwen.core.singleagent.interrupt.ToolInterruptException(request, call);
        }
        Map<String, Object> signal = IntentSwitch.takePending(ctx.getSession());
        if (!signal.isEmpty()) {
            handleIntentSwitch(ctx, inputs, signal, plan);
            return;
        }
        reject(ctx, inputs, StagePlanningRail.load(ctx.getSession()).getTodos().get(0).getResult());
        finishFast(ctx);
    }

    private void handleIntentSwitch(AgentCallbackContext ctx, ToolCallInputs inputs,
            Object answer, StagePlan plan) {
        ToolCall call = inputs != null && inputs.getToolCall() instanceof ToolCall value ? value : null;
        // 下游已返回切换信号；此处仅补齐新请求原文，不根据用户文本自行判定切换。
        String runtimeQuery = RequestContextAccessor.latestUserQuery(ctx.getSession());
        String nextQuery = IntentSwitch.query(answer, runtimeQuery, plan
                .getRequest());
        if (nextQuery.isBlank() && IntentSwitch.payload(answer).get("user_query") instanceof String query) {
            nextQuery = query;
        }
        String signalType = IntentSwitch.type(answer);
        String nextIntent = IntentSwitch.intent(answer);
        CandidateCard source = plan.getTodos().stream().filter(todo -> todo.getStatus() == StagePlan.Status.RUNNING)
                .map(todo -> todo.getBinding()).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        LOGGER.info("[MOA-SWITCH] session={} signal={} revision={} tool={} newQueryAvailable={} intentProvided={}",
                LogFields.session(ctx.getSession()), signalType, plan.getRevision(),
                LogFields.text(call == null ? "local_skill" : call.getName()),
                !nextQuery.isBlank(), !nextIntent.isBlank());
        planning.suspend(ctx.getSession());
        IntentHandoff.invalidate(ctx.getSession());
        suspendedCarryout.present(ctx, false);
        if (inputs != null) {
            reject(ctx, inputs, "原计划已挂起，重新识别新请求。");
        }
        int hops = IntentSwitch.advanceCount(ctx.getSession(), answer);
        if (hops > switchPolicy.maxSwitches()) {
            finish(ctx, Json.write(Map.of("success", false, "error", "INTENT_SWITCH_LIMIT_EXCEEDED",
                    "message", "意图切换次数已达上限，本次处理已结束，请明确业务后重新发起请求。")));
            return;
        }
        if (nextQuery.isBlank()) {
            finish(ctx, "原任务已挂起；运行时未提供跳变后的用户原文，请重新发送要办理的业务。");
        } else {
            CandidateCard inScopeSource = IntentSwitch.IN_SCOPE_TYPE.equals(signalType) && source != null
                    && (source.kind() == CandidateCard.Kind.AGENT || source.kind() == CandidateCard.Kind.WORKFLOW)
                    ? source : null;
            routeLocalSwitch(ctx, nextQuery, nextIntent, inScopeSource);
        }
    }

    private void routeLocalSwitch(AgentCallbackContext ctx, String rawQuery, String intent,
            CandidateCard inScopeSource) {
        String query = RequestEnvelope.query(rawQuery);
        ServiceLeadOutRoutingContext.clear(ctx.getSession());
        IntentRouter.Decision decision = router.routeSwitch(query, intent, ctx.getSession());
        dispatchDecision(ctx, query, intent, decision, inScopeSource);
    }

    private void finishUnmatched(AgentCallbackContext ctx, String query, String intent) {
        int hops = IntentSwitch.count(ctx.getSession());
        try {
            Optional<String> reply = Optional.ofNullable(BusinessInvocation.call(() -> unmatchedHandler.reply(
                    new UnmatchedIntentHandler.Request(query, intent, hops, ctx.getSession()))))
                    .orElse(Optional.of(""));
            if (reply.isPresent() && reply.orElseThrow().isBlank()) {
                finish(ctx, "无匹配应答策略返回无效结果，未执行任何新任务，请稍后重试。");
                return;
            }
            LOGGER.info("[MOA-ROUTE] session={} action=finish_unmatched outcome={} switchCount={}",
                    LogFields.session(ctx.getSession()), reply.isPresent() ? "business_reply" : "propagate_signal",
                    hops);
            finish(ctx, reply.orElseGet(() -> Json.write(IntentSwitchTool.signal(query, hops))));
        } catch (BusinessInvocation.Failure exception) {
            finish(ctx, "无匹配应答暂时不可用，未执行任何新任务，请稍后重试。");
        }
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        Map<String, Object> signal = IntentSwitch.takePending(ctx.getSession());
        if (!signal.isEmpty()) {
            handleIntentSwitch(ctx, null, signal, StagePlanningRail.load(ctx.getSession()));
        }
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        Map<String, Object> signal = IntentSwitch.takePending(ctx.getSession());
        if (!signal.isEmpty()) {
            handleIntentSwitch(ctx, null, signal, StagePlanningRail.load(ctx.getSession()));
        }
    }

    private void resumeFastSelection(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall call) {
        StagePlan plan = StagePlanningRail.load(ctx.getSession());
        if (plan.getPhase() != StagePlan.Phase.SELECTING || !call.getId().equals(plan.getPendingCall())
                || !FastCandidateSelection.TOOL.equals(plan.getPendingTool())) {
            LOGGER.warn("[MOA-FAST-SELECT] session={} action=ignore_stale callId={}",
                    LogFields.session(ctx.getSession()), LogFields.text(call.getId()));
            reject(ctx, inputs, "选择凭据已过期，未执行任何新任务。");
            finish(ctx, "该选择已处理或已过期。");
            return;
        }
        Object answer = resumeAnswer(ctx, call).orElse(null);
        var selection = CandidateSelection.resolve(plan.getRecalled(), answer);
        if (selection.isEmpty()) {
            reject(ctx, inputs, "请回复当前候选的编号或完整名称，同名业务请使用编号。");
            publishFastInterrupt(ctx, FastCandidateSelection.question(plan));
            return;
        }
        CandidateCard selected = selection.orElseThrow();
        if (!engine.supports(selected)) {
            plan.setPhase(StagePlan.Phase.FAILED);
            plan.setPendingCall(null);
            plan.setPendingTool(null);
            StagePlanningRail.save(ctx.getSession(), plan);
            reject(ctx, inputs, "所选业务执行器尚未安装，未发起委派。");
            finish(ctx, "所选业务暂不可执行，请稍后重试。");
            return;
        }
        CandidateChoices.remember(ctx.getSession(), plan.getRequest(), selected);
        LOGGER.info("[MOA-FAST-SELECT] session={} action=selected candidate={}",
                LogFields.session(ctx.getSession()), LogFields.candidate(selected));
        plan.setPhase(StagePlan.Phase.EMPTY);
        plan.setPendingCall(null);
        plan.setPendingTool(null);
        StagePlanningRail.save(ctx.getSession(), plan);
        reject(ctx, inputs, "候选已选定，转入单任务快路径。");
        delegateFast(ctx, selected, plan.getRequest());
    }

    private void routeInScope(AgentCallbackContext ctx, CandidateCard source, String intent, String rawQuery) {
        String query = RequestEnvelope.query(rawQuery);
        CandidateCard candidate = router.inScopeCandidate(source, intent);
        if (!engine.supports(candidate)) {
            finish(ctx, "原任务已挂起；新意图的执行器尚未安装，未发起委派。");
            return;
        }
        LOGGER.info("[MOA-ROUTE] session={} path=FAST reason=in_scope_intent_change catalogRecallCount=0 candidate={}",
                LogFields.session(ctx.getSession()), LogFields.candidate(candidate));
        planning.beginRequest(ctx.getSession(), query, List.of(candidate));
        ctx.getSession().updateState(Map.of(RESET_CONTEXT, true));
        delegateFast(ctx, candidate, query);
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        if (ctx.getExtra().remove(PENDING_INTERRUPT) instanceof ToolInterruptionState state) {
            ctx.getSession().updateState(Map.of(InterruptConstants.INTERRUPTION_KEY, state));
        }
        suspendedCarryout.present(ctx, false);
    }

    private static void reject(AgentCallbackContext ctx, ToolCallInputs inputs, String result) {
        ctx.getExtra().put("_skip_tool", true);
        inputs.setToolResult(result);
        if (inputs.getToolCall() instanceof ToolCall call) {
            inputs.setToolMsg(ToolMessage.builder().content(result).toolCallId(call.getId()).build());
        }
    }

    private static void finish(AgentCallbackContext ctx, String result) {
        ctx.requestForceFinish(Map.of("result_type", "answer", "output", result));
    }

    private static void finishFast(AgentCallbackContext ctx) {
        StagePlan.Todo todo = StagePlanningRail.load(ctx.getSession()).getTodos().get(0);
        String result = todo.getResult();
        finish(ctx, todo.getBinding().kind() == CandidateCard.Kind.SKILL
                ? SkillOutput.naturalText(result).orElse(result) : result);
    }

    private record CandidateResolution(IntentRouter.Decision decision, Map<String, CandidateCard> candidates,
            int recalledCount, boolean fast, boolean fastSelection) {
    }
}
