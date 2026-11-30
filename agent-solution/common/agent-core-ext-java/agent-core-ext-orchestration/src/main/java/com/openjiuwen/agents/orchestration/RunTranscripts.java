/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Blueprint run records partitioned by owner (a session, a tenant, ...).
 *
 * <p>Each run gets its own {@link TraceForest} because {@link BlueprintScheduler} puts every step under the first
 * root of its forest. Runs are numbered per owner ({@code r1, r2, ...}) and branch ids shown to callers carry that
 * prefix ({@code r2/b-3}), so equal branch ids of different runs never collide. Each owner keeps its most recent
 * {@link #MAX_RUNS_PER_OWNER} runs (in memory).</p>
 *
 * <p>A run also keeps one {@link MemberActivity} per step (input, delivered messages, tool calls, outcome) when its
 * scheduler is observed through {@link Run#observer}; transcripts look them up by branch id.</p>
 *
 * @since 0.1.3
 */
public final class RunTranscripts {
    /** Runs kept per owner. */
    public static final int MAX_RUNS_PER_OWNER = 50;

    private final Map<String, List<Run>> runsByOwner = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> seqByOwner = new ConcurrentHashMap<>();

    /**
     * Registers a new run.
     *
     * @param owner owner key
     * @param workflowId run id
     * @param question root input
     * @return the run record (with its own trace forest)
     */
    public Run begin(final String owner, final String workflowId, final String question) {
        long seq = seqByOwner.computeIfAbsent(owner, key -> new AtomicLong()).incrementAndGet();
        Run run = new Run("r" + seq, workflowId, question == null ? "" : question, new TraceForest());
        List<Run> runs = runsByOwner.computeIfAbsent(owner, key -> new CopyOnWriteArrayList<>());
        runs.add(run);
        while (runs.size() > MAX_RUNS_PER_OWNER) {
            runs.remove(0);
        }
        return run;
    }

    /**
     * Runs of one owner in registration order.
     *
     * @param owner owner key
     * @return read-only snapshot
     */
    public List<Run> runsOf(final String owner) {
        return List.copyOf(runsByOwner.getOrDefault(owner, List.of()));
    }

    /**
     * Finds a run of one owner by id.
     *
     * @param owner owner key
     * @param workflowId run id
     * @return the run; empty when unknown or owned by someone else
     */
    public Optional<Run> find(final String owner, final String workflowId) {
        return runsOf(owner).stream().filter(run -> run.workflowId().equals(workflowId)).findFirst();
    }

    /**
     * Record of one run.
     */
    public static final class Run {
        private final String prefix;
        private final String workflowId;
        private final String question;
        private final TraceForest forest;
        private final List<MemberActivity> activities = new CopyOnWriteArrayList<>();
        private final Map<String, MemberActivity> activityByBranch = new ConcurrentHashMap<>();
        private volatile String status = "running";
        private volatile int steps;

        Run(final String prefix, final String workflowId, final String question, final TraceForest forest) {
            this.prefix = Objects.requireNonNull(prefix, "prefix");
            this.workflowId = workflowId;
            this.question = question;
            this.forest = Objects.requireNonNull(forest, "forest");
        }

        /**
         * View over a single forest whose branch ids carry no prefix.
         *
         * @param forest trace forest
         * @return run record
         */
        public static Run single(final TraceForest forest) {
            return new Run("", "", "", forest);
        }

        /**
         * Records the final state.
         *
         * @param finalStatus completed / failed
         * @param stepCount completed steps
         */
        public void finish(final String finalStatus, final int stepCount) {
            this.steps = stepCount;
            this.status = finalStatus;
        }

        /**
         * Run prefix (per-owner sequence such as r2; empty for a single-forest view).
         *
         * @return prefix
         */
        public String prefix() {
            return prefix;
        }

        /**
         * Run id.
         *
         * @return workflow id
         */
        public String workflowId() {
            return workflowId;
        }

        /**
         * Root input.
         *
         * @return question
         */
        public String question() {
            return question;
        }

        /**
         * Trace forest of this run.
         *
         * @return forest
         */
        public TraceForest forest() {
            return forest;
        }

        /**
         * Run status.
         *
         * @return running / completed / failed
         */
        public String status() {
            return status;
        }

        /**
         * Completed steps.
         *
         * @return step count
         */
        public int steps() {
            return steps;
        }

        /**
         * Step observer that records every member run of this run into this record (one activity per step, bound to
         * the step's branch once it is registered; skipped steps get a skipped activity).
         *
         * @param spec blueprint of this run (role labels come from member instructions)
         * @param listener progress listener of the activities (null: none)
         * @return observer for {@link BlueprintScheduler}
         */
        public StepObserver observer(final BlueprintSpec spec, final MemberActivity.Listener listener) {
            return new Observer(this, spec, listener);
        }

        /**
         * Member runs of this run in start order.
         *
         * @return read-only snapshot
         */
        public List<MemberActivity> activities() {
            return List.copyOf(activities);
        }

        /**
         * Member run bound to a branch.
         *
         * @param branchId branch id inside the forest (without the run prefix)
         * @return the member run; empty for the root or an unobserved run
         */
        public Optional<MemberActivity> activityOf(final String branchId) {
            return Optional.ofNullable(branchId == null ? null : activityByBranch.get(branchId));
        }

        /**
         * Branch id as shown to callers (with the run prefix).
         *
         * @param branchId branch id inside the forest
         * @return prefixed branch id
         */
        public String qualify(final String branchId) {
            return OutputArchive.qualify(branchId, prefix);
        }
    }

    /** Records the steps of one run into its {@link Run}. */
    private static final class Observer implements StepObserver {
        private final Run run;
        private final BlueprintSpec spec;
        private final MemberActivity.Listener listener;
        private final Map<String, MemberActivity> byStep = new ConcurrentHashMap<>();

        Observer(final Run run, final BlueprintSpec spec, final MemberActivity.Listener listener) {
            this.run = run;
            this.spec = spec;
            this.listener = listener;
        }

        @Override
        public MemberActivity open(final StepSpec step) {
            return byStep.computeIfAbsent(step.id(), id -> newActivity(id, step.member()));
        }

        @Override
        public void closed(final StepOutcome outcome) {
            MemberActivity activity = byStep.computeIfAbsent(outcome.stepId(),
                    id -> newActivity(id, outcome.memberId()));
            if (outcome.skipped()) {
                activity.skip("step skipped: its condition was not met");
            }
            if (outcome.branchId() != null) {
                run.activityByBranch.put(outcome.branchId(), activity);
            }
        }

        @Override
        public void failed(final StepSpec step, final String message) {
            MemberActivity activity = byStep.get(step.id());
            if (activity != null) {
                activity.fail(message);
            }
        }

        private MemberActivity newActivity(final String stepId, final String memberId) {
            String role = spec.members().stream().filter(member -> member.id().equals(memberId)).findFirst()
                    .map(member -> TeamBlueprints.roleOf(member.instruction())).orElse("");
            MemberActivity activity = new MemberActivity(stepId, memberId, role, listener);
            run.activities.add(activity);
            return activity;
        }
    }
}
