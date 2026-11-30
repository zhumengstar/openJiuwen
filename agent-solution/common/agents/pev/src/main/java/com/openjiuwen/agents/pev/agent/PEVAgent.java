/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.pev.agent;

import com.openjiuwen.agents.pev.kernel.NodeResult;
import com.openjiuwen.agents.pev.kernel.PevKernel;
import com.openjiuwen.agents.pev.kernel.ReplanAction;
import com.openjiuwen.agents.pev.kernel.RootCause;
import com.openjiuwen.agents.pev.observability.PevTrace;
import com.openjiuwen.agents.pev.observability.PevTraceSink;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * PEV agent — a general agent-service-app on agent-core-java, running the closed loop
 * Plan → Execute → Verify → Diagnose → Dispatch inside {@link #invoke}.
 *
 * <p>Design:
 * <ul>
 *   <li><b>Self-contained control flow</b>: {@code invoke} runs the whole PEV loop; the
 *       serving handler (when wired) just forwards requests to {@code agent.invoke}. PEV
 *       control flow is fully internal to the agent, not split across a handler override.</li>
 *   <li><b>Three injected stages</b>: {@link PevComponents.Planner/Executor/Verifier} —
 *       mockable per-stage for control-flow tests.</li>
 *   <li><b>Rail seam at phase boundaries</b>: {@link AgentCallbackEvent#BEFORE_INVOKE} /
 *       {@code AFTER_MODEL_CALL} (plan) / {@code AFTER_TOOL_CALL} (execute) /
 *       {@code AFTER_INVOKE} (terminal). Any {@link com.openjiuwen.core.singleagent.rail.AgentRail}
 *       registered via {@link #registerRail} observes PEV phases — the seam for composing
 *       cognitive rails (Beta) and autoharness rails.</li>
 *   <li><b>Closed dispatch</b>: {@link PevKernel#toReplanAction} returns a sealed action
 *       hierarchy whose currently permitted variants are handled explicitly.</li>
 *   <li><b>terminalGuard</b>: caps the verify loop at {@code maxRetries}.</li>
 * </ul>
 *
 * <p>Honest boundaries (single-agent, structurally deferred):
 * <ul>
 *   <li>{@code stream} degrades to a single chunk after one invoke — real streaming needs
 *       the Executor to expose a {@code Flux}.</li>
 *   <li>LocalReplan re-executes failed nodes within the same agent (whole-step retry with
 *       feedback); precise per-node re-execution needs a DAG/multi-agent runtime.</li>
 * </ul>
 *
 * @since 2026-07
 */
public class PEVAgent extends BaseAgent {
    private static final String LINE_SEPARATOR = System.lineSeparator();

    private final PevComponents.Planner planner;
    private final PevComponents.Executor executor;
    private final PevComponents.Verifier verifier;
    private final PevTraceSink sink;
    private PevConfig config;

    public PEVAgent(AgentCard card, PevComponents.Planner planner, PevComponents.Executor executor,
            PevComponents.Verifier verifier) {
        this(card, planner, executor, verifier, PevTraceSink.noop());
    }

    /**
     * Constructs a PEVAgent with an explicit trace sink (host-logger / OTel / test collector).
     * Default sink is {@link PevTraceSink#noop()} (explicit opt-in — avoids the silent-install
     * footgun a mandatory-install entry point would create).
     *
     * @param card agent card
     * @param planner plan stage
     * @param executor execute stage
     * @param verifier verify stage
     * @param sink trace sink (null → noop)
     */
    public PEVAgent(AgentCard card, PevComponents.Planner planner, PevComponents.Executor executor,
            PevComponents.Verifier verifier, PevTraceSink sink) {
        super(card);
        this.planner = planner;
        this.executor = executor;
        this.verifier = verifier;
        this.sink = sink == null ? PevTraceSink.noop() : sink;
        this.config = PevConfig.defaults();
    }

    @Override
    public BaseAgent configure(Object cfg) {
        if (cfg instanceof PevConfig pc) {
            this.config = pc;
        }
        return this;
    }

    @Override
    public Object getConfig() {
        return config;
    }

    @Override
    public Object invoke(Object input, AgentSessionApi session) {
        String userInput = toUserInput(input);
        fire(AgentCallbackEvent.BEFORE_INVOKE, session, input);

        // Plan
        PevComponents.Plan plan = planner.plan(userInput);
        fire(AgentCallbackEvent.AFTER_MODEL_CALL, session, plan);

        // Execute + Verify-Diagnose-Dispatch loop, observed as a deterministic phase trace.
        Map<String, NodeResult> completed = new LinkedHashMap<>();
        boolean[] terminal = {false};
        List<PevTrace.Phase> phases = new ArrayList<>();
        recordPlanned(plan, phases);
        PevTrace.TerminalReason[] terminalReason = {null};
        runVerifyLoop(userInput, plan,
                new VerifyLoopState(completed, terminal, phases, terminalReason, 0, session));

        String output = assembleOutput(completed);
        PevTrace trace = new PevTrace(List.copyOf(phases), terminalReason[0],
                (int) phases.stream().filter(p -> p instanceof PevTrace.Verified).count());
        emitTrace(trace, session, output);
        return output;
    }

    @Override
    public Iterator<Object> stream(Object input, AgentSessionApi session, List<StreamMode> modes) {
        // Honest boundary: real streaming needs Executor to emit a Flux of node results.
        return List.of(invoke(input, session)).iterator();
    }

    /**
     * Record a Planned phase (eager snapshot of goal + nodes) into the trace.
     * Called at initial plan adoption, after LocalReplan, and after GlobalReplan,
     * so the trace shows plan evolution across replan cycles.
     *
     * @param plan the plan to project (goal + nodes eager-copied into NodeSnapshots)
     * @param phases the phase list to append the Planned phase to
     */
    private static void recordPlanned(PevComponents.Plan plan, List<PevTrace.Phase> phases) {
        phases.add(new PevTrace.Planned(plan.goal(),
                plan.nodes().stream()
                        .map(n -> new PevTrace.NodeSnapshot(n.id(), n.description()))
                        .toList()));
    }

    /**
     * Overload accepting VerifyLoopState (used by replan paths).
     *
     * @param plan the plan to project
     * @param state the verify-loop state whose phases list is appended to
     */
    private static void recordPlanned(PevComponents.Plan plan, VerifyLoopState state) {
        recordPlanned(plan, state.phases);
    }

    private void runVerifyLoop(String userInput, PevComponents.Plan plan, VerifyLoopState state) {
        if (state.terminal[0]) {
            return;
        }

        Map<String, NodeResult> stepResults = executeStep(plan, state);
        state.phases.add(new PevTrace.Executed(stepResults));
        Set<String> failedToolNodes = failedToolNodes(stepResults);
        PevKernel.VerifyResult vr = verify(userInput, state.completed);
        state.phases.add(new PevTrace.Verified(vr));

        if (vr.isPassed() && !vr.hasParseFailure()) {
            state.terminalReason[0] = PevTrace.TerminalReason.PASSED;
            state.terminal[0] = true;
            return;
        }

        RootCause cause = PevKernel.diagnoseRootCause(vr, failedToolNodes, state.completed);
        state.phases.add(new PevTrace.Diagnosed(cause));
        ReplanAction action = PevKernel.toReplanAction(cause, vr.feedback(), vr.failedNodes());
        state.phases.add(new PevTrace.Dispatched(action));
        dispatchReplanAction(userInput, plan, state, action);
    }

    private Map<String, NodeResult> executeStep(PevComponents.Plan plan, VerifyLoopState state) {
        Map<String, NodeResult> stepResults = executor.execute(plan.nodes());
        fire(AgentCallbackEvent.AFTER_TOOL_CALL, state.session, stepResults);
        state.completed.putAll(stepResults);
        return stepResults;
    }

    private PevKernel.VerifyResult verify(String userInput, Map<String, NodeResult> completed) {
        CompletableFuture<PevKernel.VerifyResult> verification = CompletableFuture
                .supplyAsync(() -> verifier.verify(userInput, completed), Runnable::run);
        try {
            PevKernel.VerifyResult result = verification.join();
            if (result == null) {
                return new PevKernel.VerifyResult(false, Set.of(), "verifier returned null", true);
            }
            return result;
        } catch (CompletionException ex) {
            Throwable failure = ex.getCause() == null ? ex : ex.getCause();
            return handleVerifierFailure(failure);
        }
    }

    private static PevKernel.VerifyResult handleVerifierFailure(Throwable failure) {
        if (failure instanceof RuntimeException runtimeFailure) {
            return new PevKernel.VerifyResult(false, Set.of(), "verifier threw: " + runtimeFailure.getMessage(), false,
                    true);
        }
        if (failure instanceof Error error) {
            throw error;
        }
        throw new IllegalStateException("Verifier violated its unchecked-exception contract", failure);
    }

    private static Set<String> failedToolNodes(Map<String, NodeResult> stepResults) {
        Set<String> failedToolNodes = new HashSet<>();
        for (Map.Entry<String, NodeResult> e : stepResults.entrySet()) {
            if (e.getValue() instanceof NodeResult.DeviceFailure) {
                failedToolNodes.add(e.getKey());
            }
        }
        return failedToolNodes;
    }

    private void dispatchReplanAction(String userInput, PevComponents.Plan plan, VerifyLoopState state,
            ReplanAction action) {
        if (state.retryCount >= config.maxRetries && !(action instanceof ReplanAction.AcceptPartial)) {
            state.terminalReason[0] = PevTrace.TerminalReason.MAX_RETRIES_EXCEEDED;
            state.terminal[0] = true;
            return;
        }
        // Dispatch over the sealed ReplanAction hierarchy. This module builds at --release 17
        // without --enable-preview, and pattern-matching switch over types is preview-only until
        // Java 21 — so an instanceof chain is the only option at this language level and the
        // compiler cannot enforce exhaustiveness here. The catch-all throw below is the defensive
        // runtime backstop; replanActionSealedVariantsSnapshot is the test-time guard (adding a
        // 4th permitted variant goes RED there, forcing this chain to grow a case). True
        // compile-time exhaustiveness (sealed pattern switch) is deferred to a Java 21 upgrade.
        if (action instanceof ReplanAction.AcceptPartial) {
            state.terminalReason[0] = PevTrace.TerminalReason.ACCEPT_PARTIAL;
            state.terminal[0] = true;
            return;
        }
        if (action instanceof ReplanAction.LocalReplan localReplan) {
            handleLocalReplan(userInput, plan, state, localReplan);
            return;
        }
        if (action instanceof ReplanAction.GlobalReplan globalReplan) {
            PevComponents.Plan newPlan = planner.plan(userInput + " [correction: " + globalReplan.feedback() + "]");
            state.completed.clear();
            recordPlanned(newPlan, state);
            runVerifyLoop(userInput, newPlan, state.nextRetry());
            return;
        }
        // Defensive: structurally unreachable for a sealed ReplanAction with exactly 3 permitted
        // variants (all handled above). Kept — not silently dropped — so a future variant that slips
        // past the snapshot guard fails loudly instead of returning silently.
        throw new IllegalArgumentException("Unsupported replan action: " + action);
    }

    private void handleLocalReplan(String userInput, PevComponents.Plan plan, VerifyLoopState state,
            ReplanAction.LocalReplan localReplan) {
        List<PevComponents.PlanNode> redo = new ArrayList<>();
        Set<String> failed = localReplan.failedNodes() == null ? Set.of() : localReplan.failedNodes();
        String feedback = localReplan.feedback();
        for (PevComponents.PlanNode n : plan.nodes()) {
            if (failed.contains(n.id())) {
                // Inject corrective feedback into the redo node's description (mirrors the
                // GlobalReplan pattern at line 226: userInput + " [correction: feedback]").
                // This ensures executor receives different input on retry, breaking the
                // "same-prompt same-output" loop. Fix for issue #35.
                String correctedDesc = (feedback == null || feedback.isBlank())
                        ? n.description()
                        : n.description() + " [correction: " + feedback + "]";
                redo.add(new PevComponents.PlanNode(n.id(), correctedDesc));
                state.completed.remove(n.id());
            }
        }
        if (!redo.isEmpty()) {
            PevComponents.Plan redoPlan = new PevComponents.Plan(plan.goal() + " (局部重做)", redo);
            recordPlanned(redoPlan, state);
            runVerifyLoop(userInput, redoPlan, state.nextRetry());
        } else {
            // Degenerate path (pre-existing edge case, now honestly observable): the verifier
            // reported failed nodes not present in the plan (verifier/executor contract mismatch),
            // so LocalReplan has nothing to redo. Mark INCONCLUSIVE — a degenerate terminal — so the
            // trace truthfully reports this state instead of null (violating the PevTrace contract).
            //
            // terminal[0]=true closes an invariant crack: the other three terminalReason values
            // (PASSED/ACCEPT_PARTIAL/MAX_RETRIES_EXCEEDED) all set terminal[0]=true; INCONCLUSIVE
            // previously did not, relying on "terminal[0] is never re-read post-dispatch" — a latent
            // assumption any future post-dispatch terminal guard would crack. The loop IS ending here
            // (this branch does not recurse into runVerifyLoop), so terminal[0]=true is semantically
            // honest. Pure observability: invoke's output is unchanged, and terminal[0] is not externally
            // observable / not bearing-testable (honest boundary — internal-consistency fix only).
            state.terminalReason[0] = PevTrace.TerminalReason.INCONCLUSIVE;
            state.terminal[0] = true;
        }
    }

    private void fire(AgentCallbackEvent event, AgentSessionApi session, Object payload) {
        AgentCallbackContext.Builder b = AgentCallbackContext.builder().agent(this)
                .session(session);
        if (payload != null) {
            b.extra(Map.of("payload", payload));
        }
        AgentCallbackContext context = b.build();
        context.setEvent(event);
        fireCallbackEvent(event, context);
    }

    /**
     * Emit the terminal trace: fan to the sink (FutureTask-isolated so a throwing sink cannot kill
     * the invoke control loop — mirrors agent-core-ext-react-rails {@code RailTelemetry.invokeIsolated}; also
     * dodges the broad-catch rule), then fire AFTER_INVOKE with the trace as an additive typed
     * {@code "trace"} key alongside {@code "payload"} (rails reading only {@code "payload"} are
     * unaffected; the typed key is the seam for future trace-consuming rails).
     *
     * @param trace the completed invoke trace
     * @param session invoke session
     * @param output assembled output (the existing "payload" value, unchanged)
     */
    private void emitTrace(PevTrace trace, AgentSessionApi session, String output) {
        FutureTask<Void> sinkTask = new FutureTask<>(() -> sink.onTrace(trace), null);
        sinkTask.run();
        try {
            sinkTask.get();
        } catch (InterruptedException | ExecutionException ignored) {
            // sink threw or was interrupted — isolated, never reaches the bearing control flow
        }
        AgentCallbackContext ctx = AgentCallbackContext.builder().agent(this)
                .session(session)
                .extra(Map.of("payload", output, "trace", trace)).build();
        ctx.setEvent(AgentCallbackEvent.AFTER_INVOKE);
        fireCallbackEvent(AgentCallbackEvent.AFTER_INVOKE, ctx);
    }

    private static String assembleOutput(Map<String, NodeResult> results) {
        if (results.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, NodeResult> e : results.entrySet()) {
            String display = (e.getValue() instanceof NodeResult.Success s)
                    ? String.valueOf(s.value())
                    : "[" + e.getValue().getClass().getSimpleName() + "]";
            sb.append(e.getKey()).append(": ").append(display).append(LINE_SEPARATOR);
        }
        return sb.toString().trim();
    }

    private static String toUserInput(Object input) {
        if (input == null) {
            return "";
        }
        if (input instanceof String s) {
            return s;
        }
        if (input instanceof Map<?, ?> m) {
            Object u = m.get("userInput");
            if (u != null) {
                return String.valueOf(u);
            }
        }
        return String.valueOf(input);
    }

    /**
     * PEV config — narrow, only the switches the control flow actually reads.
     */
    public static final class PevConfig {
        /**
         * Maximum replan retries before terminal degrade.
         */
        public final int maxRetries;

        public PevConfig(int maxRetries) {
            this.maxRetries = maxRetries;
        }

        /**
         * Create default PEV config.
         *
         * @return default config
         */
        public static PevConfig defaults() {
            return new PevConfig(2);
        }
    }

    private static final class VerifyLoopState {
        private final Map<String, NodeResult> completed;
        private final boolean[] terminal;
        private final List<PevTrace.Phase> phases;
        private final PevTrace.TerminalReason[] terminalReason;
        private final int retryCount;
        private final AgentSessionApi session;

        private VerifyLoopState(Map<String, NodeResult> completed, boolean[] terminal,
                List<PevTrace.Phase> phases, PevTrace.TerminalReason[] terminalReason, int retryCount,
                AgentSessionApi session) {
            this.completed = completed;
            this.terminal = terminal;
            this.phases = phases;
            this.terminalReason = terminalReason;
            this.retryCount = retryCount;
            this.session = session;
        }

        private VerifyLoopState nextRetry() {
            return new VerifyLoopState(completed, terminal, phases, terminalReason, retryCount + 1, session);
        }
    }
}
