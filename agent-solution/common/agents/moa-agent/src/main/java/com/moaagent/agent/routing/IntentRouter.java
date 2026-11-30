/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.HandoffSpec;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.leadout.ServiceLeadOutDiagnostics;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.context.IntentHandoff;
import com.moaagent.agent.routing.context.RoutingAnalysisInput;
import com.moaagent.agent.routing.policy.DefaultRequestRoutingPolicy;
import com.moaagent.agent.routing.policy.RequestRoutingPolicy;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.support.BusinessInvocation;
import com.moaagent.agent.support.LogFields;
import com.openjiuwen.core.session.AgentSessionApi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 校验请求与交接约束，为路由策略提供请求级分析服务并校验其决策。
 *
 * @since 0.1.0
 */
public final class IntentRouter implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(IntentRouter.class);

    private final ProgressNarrationCoordinator progress;

    private final RequestRoutingPolicy routingPolicy;

    private final Services services;

    private final CandidatePack pack;

    private final Duration timeout;

    private final ThreadPoolExecutor executor;

    private final Duration arbitrationTimeout;

    private final ThreadPoolExecutor arbitrationExecutor;

    public IntentRouter(IntentRecognition recognition, TaskCardinalityAnalysis taskCardinality, CandidatePack pack,
            Duration
            timeout) {
        this(recognition, taskCardinality, pack, timeout, (query, candidates) -> List.of(), timeout);
    }

    public IntentRouter(IntentRecognition recognition, TaskCardinalityAnalysis taskCardinality, CandidatePack pack,
            Duration
            timeout,
            IntentArbitration arbitration, Duration arbitrationTimeout) {
        this(new Services(recognition, taskCardinality, arbitration), pack, timeout, arbitrationTimeout,
                ProgressNarrationCoordinator.disabled());
    }

    /**
     * 创建支持统一进度的路由器，业务 SPI 与播放机制相互独立。
     *
     * @param services 意图分析及仲裁 SPI
     * @param pack 已加载的能力目录
     * @param timeout 并行分析超时
     * @param arbitrationTimeout 仲裁超时
     * @param progress 进度播放服务
     */
    public IntentRouter(Services services, CandidatePack pack, Duration timeout, Duration arbitrationTimeout,
            ProgressNarrationCoordinator progress) {
        this(services, pack, timeout, arbitrationTimeout, progress, new DefaultRequestRoutingPolicy());
    }

    public IntentRouter(Services services, CandidatePack pack, Duration timeout, Duration arbitrationTimeout,
            ProgressNarrationCoordinator progress, RequestRoutingPolicy routingPolicy) {
        this.routingPolicy = java.util.Objects.requireNonNull(routingPolicy);
        IntentRecognition recognitionService = services.recognition();
        TaskCardinalityAnalysis taskCardinalityService = services.cardinality();
        IntentArbitration arbitrationService = services.arbitration();
        this.progress = progress;
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("意图分析超时必须为正数");
        }
        java.util.Objects.requireNonNull(recognitionService);
        java.util.Objects.requireNonNull(taskCardinalityService);
        this.services = services;
        this.pack = pack;
        this.timeout = timeout;
        if (arbitrationService == null || arbitrationTimeout == null || arbitrationTimeout.isNegative()
                || arbitrationTimeout.isZero()) {
            throw new IllegalArgumentException("仲裁器与正数超时必须提供");
        }
        this.arbitrationTimeout = arbitrationTimeout;
        AtomicInteger sequence = new AtomicInteger();
        executor = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), runnable -> {
            Thread thread = new Thread(runnable, "moa-intent-" + sequence.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failedThread, failure) ->
                    LOGGER.error("[MOA-THREAD] name={} errorType={}",
                            failedThread.getName(), failure.getClass().getSimpleName()));
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        AtomicInteger arbitrationSequence = new AtomicInteger();
        arbitrationExecutor = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32),
                runnable -> {
            Thread thread = new Thread(runnable, "moa-arbitration-" + arbitrationSequence.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((failedThread, failure) ->
                    LOGGER.error("[MOA-THREAD] name={} errorType={}",
                            failedThread.getName(), failure.getClass().getSimpleName()));
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * 并发分析任务数和召回意图，必要时仲裁并选择路由路径。
     *
     * @param query 本次用户请求文本
     * @param explicitIntent 请求显式携带的意图
     * @param session 当前请求所属会话
     * @return 并发分析任务数和召回意图，必要时仲裁并选择路由路径
     */
    public Decision route(String query, String explicitIntent, AgentSessionApi session) {
        return route(query, explicitIntent, session, null);
    }

    /**
     * 结合输入、候选及业务策略决定本次请求的处理路径。
     *
     * @param query 本次用户输入原文
     * @param explicitIntent 请求显式携带的意图标识
     * @param session 当前请求所属会话
     * @param recognized 已识别的候选列表；为 null 时按需执行意图识别
     * @return 当前请求的快路径、慢路径、候选选择或直接应答决策
     */
    public Decision route(String query, String explicitIntent, AgentSessionApi session,
            List<CandidateCard> recognized) {
        return route(query, explicitIntent, session, recognized, false);
    }

    /**
     * Routes a request after a downstream intent switch leaves the original handoff.
     *
     * @param query switched user query
     * @param explicitIntent optional explicit intent
     * @param session current session
     * @return routing decision for the switched request
     */
    public Decision routeSwitch(String query, String explicitIntent, AgentSessionApi session) {
        return route(query, explicitIntent, session, null, true);
    }

    private Decision route(String query, String explicitIntent, AgentSessionApi session, List<CandidateCard> recognized,
            boolean switching) {
        IntentHandoff handoff;
        List<CandidateCard> scope;
        try {
            handoff = switching ? null : IntentHandoff.incoming(session, query).orElse(null);
            scope = handoff == null ? pack.cards() : handoff.scope(pack.cards());
            if (handoff != null) {
                Optional<Decision> early = handoffDecision(handoff, scope, explicitIntent);
                if (early.isPresent()) {
                    return early.orElseThrow();
                }
            }
        } catch (IllegalArgumentException exception) {
            return Decision.blocked("analysis_invalid_handoff");
        }
        List<CandidateCard> explicit = pack.cards().stream()
                .filter(card -> card.id().equals(explicitIntent) || card.intent().equals(explicitIntent)).toList();
        if (explicit.size() == 1) {
            LOGGER.info(("[MOA-INTENT] session={} source=explicit reason=explicit_single "
                    + "candidateCount=1 fastEligible=true matches={}"),
                    LogFields.session(session), LogFields.candidates(explicit));
            return Decision.fast(explicit, "explicit_single");
        }
        LOGGER.info("[MOA-INTENT] session={} source=analysis explicitProvided={} explicitMatchCount={} timeoutMs={}",
                LogFields.session(session), explicitIntent != null && !explicitIntent.isBlank(), explicit.size(),
                        timeout.toMillis());
        return routePolicy(new RoutingInput(query, explicitIntent, session,
                new RoutingAnalysisInput(query, IntentHandoff.visibleLeadOut(session, query))),
                new HandoffScope(handoff, scope), recognized);
    }

    private Decision routePolicy(RoutingInput input, HandoffScope scope, List<CandidateCard> recognized) {
        try (var analysisServices = new RoutingServices(input.analysisInput(), input.session(), services,
                executor, arbitrationExecutor, timeout, arbitrationTimeout, progress, recognized,
                scope.handoff() == null ? null : scope.candidates())) {
            Decision decision = BusinessInvocation.call(() -> routingPolicy.route(
                    new RequestRoutingPolicy.Request(input.query(), input.explicitIntent(), input.session(),
                            input.analysisInput().serviceLeadOut()), analysisServices));
            if (decision == null || scope.handoff() != null
                    && decision.candidates().stream().anyMatch(card -> !scope.candidates().contains(card))) {
                return Decision.blocked("analysis_invalid_policy_decision");
            }
            LOGGER.info("[MOA-ROUTE] session={} action=policy_decision policy={} decision={} reason={}"
                            + " candidateCount={} leadOut={}",
                    LogFields.session(input.session()), LogFields.text(routingPolicy.getClass().getSimpleName()),
                    decision.action(), LogFields.text(decision.reason()), decision.candidates().size(),
                    ServiceLeadOutDiagnostics.summary(input.analysisInput().serviceLeadOut()));
            return decision;
        } catch (BusinessInvocation.Failure exception) {
            if (exception.original() instanceof RoutingServices.Failure failure) {
                return Decision.blocked(failure.reason());
            }
            LOGGER.warn("[MOA-ROUTE] session={} policyError={}", LogFields.session(input.session()),
                    exception.original().getClass().getSimpleName());
            return Decision.blocked("analysis_policy_unavailable");
        }
    }

    private record RoutingInput(String query, String explicitIntent, AgentSessionApi session,
            RoutingAnalysisInput analysisInput) { }

    private Optional<Decision> handoffDecision(IntentHandoff handoff, List<CandidateCard> scope,
            String explicitIntent) {
        if (handoff.mode() == HandoffSpec.Mode.TARGET) {
            List<CandidateCard> targets = scope.stream().filter(card -> card.id().equals(handoff.targetIntent())
                    || card.intent().equals(handoff.targetIntent())).toList();
            if (targets.size() != 1 || explicitIntent != null && !explicitIntent.isBlank()
                    && !explicitIntent.equals(handoff.targetIntent())
                    && !explicitIntent.equals(targets.get(0).id())) {
                return Optional.of(Decision.blocked("analysis_invalid_handoff_target"));
            }
            return Optional.of(Decision.fast(targets, "handoff_target"));
        }
        if (explicitIntent != null && !explicitIntent.isBlank()) {
            return Optional.of(Decision.blocked("analysis_conflicting_handoff"));
        }
        if (handoff.mode() == HandoffSpec.Mode.COMPOSE) {
            return Optional.of(Decision.slow(scope, "handoff_compose"));
        }
        return Optional.empty();
    }

    /**
     * 按领域内切换信号解析候选，保留来源适配器约束。
     *
     * @param source 待读取的数据来源
     * @param intent 目标工作流细化意图
     * @return 按领域内切换信号解析候选，保留来源适配器约束
     */
    public CandidateCard inScopeCandidate(CandidateCard source, String intent) {
        if (source == null || intent == null || intent.isBlank()) {
            throw new IllegalArgumentException("领域内跳变缺少原执行候选或新意图");
        }
        List<CandidateCard> matches = pack.cards().stream()
                .filter(card -> card.adapter().equals(source.adapter()) && card.intent().equals(intent)).toList();
        if (matches.size() == 1) {
            return matches.get(0);
        }
        return new CandidateCard(CandidateCard.dynamicId(source.adapter(), intent), intent,
                "由下游服务返回的领域内意图，仅委派至原服务", List.of(), List.of(), source.adapter(), intent,
                CandidateCard.Risk.HIGH, null, CandidateCard.Kind.AGENT);
    }

    /**
     * 路由使用的业务扩展组件。
     *
     * @param recognition 意图识别
     * @param cardinality 任务数判断
     * @param arbitration 候选仲裁
     * @since 0.1.0
     */
    public record Services(IntentRecognition recognition, TaskCardinalityAnalysis cardinality,
            IntentArbitration arbitration) {
    }

    @Override
    public void close() {
        executor.shutdownNow();
        arbitrationExecutor.shutdownNow();
    }

    /**
     * 请求路由选择的处理路径。
     */
    public enum Action {
        FAST, SLOW, SELECT, REPLY, BLOCKED
    }

    public record Decision(Action action, List<CandidateCard> candidates, String reason,
            Object answer, java.util.Map<String, Object> metadata, int selectionLimit) {
        public Decision {
            java.util.Objects.requireNonNull(action);
            candidates = List.copyOf(candidates);
            metadata = java.util.Map.copyOf(metadata);
            if (action == Action.FAST && candidates.size() != 1 || action == Action.REPLY && answer == null
                    || selectionLimit < 1 || selectionLimit > 32) {
                throw new IllegalArgumentException("Invalid routing decision");
            }
        }

        /**
         * 判断或构造单候选直接执行的快路径决策。
         *
         * @return 当前决策为快路径时返回 true
         */
        public boolean fast() {
            return action == Action.FAST;
        }

        /**
         * 判断或构造单候选直接执行的快路径决策。
         *
         * @param candidates 参与当前路由决策的有序候选列表
         * @param reason 当前路由决策的原因标识
         * @return 单候选直接执行的快路径决策
         */
        public static Decision fast(List<CandidateCard> candidates, String reason) {
            return new Decision(Action.FAST, candidates, reason, null, java.util.Map.of(), 3);
        }

        /**
         * 创建交由模型分解任务的慢路径决策。
         *
         * @param candidates 参与当前路由决策的有序候选列表
         * @param reason 当前路由决策的原因标识
         * @return 交由模型规划的慢路径决策
         */
        public static Decision slow(List<CandidateCard> candidates, String reason) {
            return new Decision(Action.SLOW, candidates, reason, null, java.util.Map.of(), 3);
        }

        /**
         * 创建待用户选择候选的路由决策。
         *
         * @param candidates 参与当前路由决策的有序候选列表
         * @param reason 当前路由决策的原因标识
         * @param handoff 是否属于交接候选选择，用于确定选择数量上限
         * @return 等待用户选择业务候选的路由决策
         */
        public static Decision select(List<CandidateCard> candidates, String reason, boolean handoff) {
            return new Decision(Action.SELECT, candidates, reason, null, java.util.Map.of(), handoff ? 32 : 3);
        }

        /**
         * 创建直接应答的路由决策。
         *
         * @param answer 直接返回给用户的业务应答
         * @param metadata 请求或应答附带的元数据
         * @param reason 当前路由决策的原因标识
         * @return 携带应答及元数据的直接回复决策
         */
        public static Decision reply(Object answer, java.util.Map<String, Object> metadata, String reason) {
            return new Decision(Action.REPLY, List.of(), reason, answer, metadata, 3);
        }

        /**
         * 创建禁止执行新任务的路由决策。
         *
         * @param reason 当前路由决策的原因标识
         * @return 阻止本轮新任务执行的路由决策
         */
        public static Decision blocked(String reason) {
            return new Decision(Action.BLOCKED, List.of(), reason, null, java.util.Map.of(), 3);
        }
    }

    private record HandoffScope(IntentHandoff handoff, List<CandidateCard> candidates) {
    }
}
