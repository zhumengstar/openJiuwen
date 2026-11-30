/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.policy;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.RoutingServices;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.selection.CandidateChoices;
import com.moaagent.agent.support.LogFields;
import com.openjiuwen.core.session.AgentSessionApi;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 组合意图识别、任务数判断和候选仲裁，为需要重新分析的新请求生成默认路由决策。
 *
 * @since 0.1.0
 */
public final class DefaultRequestRoutingPolicy implements RequestRoutingPolicy {
    private static final Logger LOGGER = LoggerFactory.getLogger(DefaultRequestRoutingPolicy.class);

    @Override
    public IntentRouter.Decision route(Request request, RoutingServices services) {
        long started = System.nanoTime();
        try {
            RoutingServices.AnalysisSnapshot analysis = services.analyze();
            if (analysis.candidates().isEmpty() && !services.selectionCandidates().isEmpty()) {
                return IntentRouter.Decision.select(services.selectionCandidates(), "handoff_select_unresolved", true);
            }
            return decide(request, services, analysis, started);
        } catch (RoutingServices.Failure failure) {
            LOGGER.warn("[MOA-INTENT] session={} reason={} errorType={} elapsedMs={}",
                    LogFields.session(request.session()), failure.reason(),
                    failure.getCause().getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return IntentRouter.Decision.blocked(failure.reason());
        }
    }

    private IntentRouter.Decision decide(Request request, RoutingServices services,
            RoutingServices.AnalysisSnapshot analysis, long started) {
        String query = request.query();
        String explicitIntent = request.explicitIntent();
        AgentSessionApi session = request.session();
        List<CandidateCard> candidates = List.copyOf(analysis.candidates());
        TaskCardinality cardinality = analysis.cardinality();
        LOGGER.info(("[MOA-INTENT] session={} cardinality={} candidateCount={} "
                + "directFastEligible={} arbitrationRequired={} matches={} elapsedMs={}"),
                LogFields.session(session), cardinality, candidates.size(),
                candidates.size() == 1 && cardinality == TaskCardinality.SINGLE,
                candidates.size() > 1 && cardinality == TaskCardinality.SINGLE,
                LogFields.candidates(candidates), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        if (cardinality == TaskCardinality.SINGLE && candidates.size() > 1) {
            if ((explicitIntent == null || explicitIntent.isBlank()) && CandidateChoices.resolve(session, query,
                    candidates).isPresent()) {
                LOGGER.info("[MOA-ARBITRATE] session={} outcome=SKIPPED reason=user_choice_reference candidateCount={}",
                        LogFields.session(session), candidates.size());
                return IntentRouter.Decision.slow(candidates, "SINGLE");
            }
            return arbitrate(request, services, candidates);
        }
        return candidates.size() == 1 && cardinality == TaskCardinality.SINGLE
                ? IntentRouter.Decision.fast(candidates, cardinality.name())
                : IntentRouter.Decision.slow(candidates, cardinality.name());
    }

    private IntentRouter.Decision arbitrate(Request request, RoutingServices services, List<CandidateCard> candidates) {
        long started = System.nanoTime();
        AgentSessionApi session = request.session();
        LOGGER.info("[MOA-ARBITRATE] session={} action=begin candidateCount={}",
                LogFields.session(session), candidates.size());
        try {
            return arbitrationDecision(services.arbitrate(candidates), candidates, session, started);
        } catch (RoutingServices.Failure failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof ExecutionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            LOGGER.warn("[MOA-ARBITRATE] session={} outcome=UNAVAILABLE errorType={} elapsedMs={}",
                    LogFields.session(session), cause.getClass().getSimpleName(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (LOGGER.isDebugEnabled()) {
                LOGGER.debug("[MOA-ARBITRATE] session={} failureStack={}", LogFields.session(session),
                        java.util.Arrays.toString(cause.getStackTrace()));
            }
            return IntentRouter.Decision.slow(candidates, "arbitration_unavailable");
        }
    }

    private IntentRouter.Decision arbitrationDecision(List<Integer> selected, List<CandidateCard> candidates,
            AgentSessionApi session, long started) {
        if (selected.isEmpty()) {
            LOGGER.info("[MOA-ARBITRATE] session={} outcome=UNRESOLVED candidateCount={} elapsedMs={}",
                    LogFields.session(session), candidates.size(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime()
                            - started));
            return IntentRouter.Decision.slow(candidates, "arbitration_no_match");
        }
        List<CandidateCard> chosen = selected.stream().map(index -> candidates.get(index - 1)).toList();
        if (chosen.size() > 1) {
            LOGGER.info(("[MOA-ARBITRATE] session={} outcome=SHORTLISTED candidateCount={} "
                    + "selectedCount={} selectedIndices={} selected={} elapsedMs={}"),
                    LogFields.session(session), candidates.size(), chosen.size(), selected, LogFields
                            .candidates(chosen),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            return IntentRouter.Decision.select(chosen, "arbitrated_multiple", false);
        }
        LOGGER.info(("[MOA-ARBITRATE] session={} outcome=SELECTED candidateCount={} "
                + "selectedIndex={} selected={} elapsedMs={}"),
                LogFields.session(session), candidates.size(), selected.get(0), LogFields.candidate(chosen.get(0)),
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        return IntentRouter.Decision.fast(chosen, "arbitrated_single");
    }
}
