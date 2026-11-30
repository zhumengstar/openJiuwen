/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.BranchStatus;
import com.openjiuwen.agents.reactrails.loopforest.observability.LoopForestTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 确定性蓝图调度器——"按图纸施工"的执行引擎（1030 P0-1）。
 *
 * <p><b>与模型驱动 fork 的分野</b>：ForkOrchestrator 服务"宿主模型决定何时分叉"
 * （自由协作）；本调度器服务"人事先写好施工图，引擎照图严格执行"（确定性编排）。
 * 两者并存，场景自己选（1030 原文）。</p>
 *
 * <p><b>留痕（复用 TraceForest，登记方式的诚实说明）</b>：每步一个分支（星形挂根下，
 * phaseIndex = 拓扑层序）。v0.1 不经 ForkOrchestrator.forking() 包装——它在 worker
 * 线程内事后登记，并行层内登记序不确定；本调度器在层 join 后<b>按声明序</b>登记，
 * 保证 parity golden 可重放。跳过步骤同样留痕：分支建 + 标
 * {@link BranchStatus#PRUNED}（reason=blueprint-skip:步骤id）——"计划过但未执行"
 * 对审计可见；v0.2 若需要一等 SKIPPED 态，向 react-rails 提案。</p>
 *
 * <p><b>输入投影</b>：成员收 (userInput, subGoal)；subGoal = 成员 instruction +
 * 上游产物拼接（pipeline：上一步；dag：depends_on 各步；parallel/single：无）。</p>
 *
 * @since 2026-10
 */
public final class BlueprintScheduler implements AutoCloseable {
    private final TraceForest forest;
    private final ExecutorService pool;
    private final java.util.function.Function<String, List<String>> messageDrain;
    private final StepObserver observer;

    /**
     * 构造调度器。
     *
     * @param forest 轨迹森林（宿主持有；本调度器不调 beginRun——生命周期归宿主）
     * @param parallelism 并行层的最大并发
     */
    public BlueprintScheduler(final TraceForest forest, final int parallelism) {
        this(forest, parallelism, null);
    }

    /**
     * 构造调度器（带消息消费面）。
     *
     * @param forest 轨迹森林
     * @param parallelism 并行层最大并发
     * @param messageDrain 成员消息消费函数（memberId→待读消息列表；null=无消息区）
     */
    public BlueprintScheduler(final TraceForest forest, final int parallelism,
            final java.util.function.Function<String, List<String>> messageDrain) {
        this(forest, parallelism, messageDrain, null);
    }

    /**
     * 构造调度器（带消息消费面与步骤观察者）。
     *
     * <p>观察者为每个将要执行的步骤给出成员活动记录（{@link MemberActivity}）：调度器在成员执行前后记开始与
     * 结果（成员收到的完整输入、随输入送达的消息），成员执行体是 {@link ActivityAwareExecutor} 时再由它记工具调用；
     * 步骤落定（含跳过）、分支登记后回调 {@link StepObserver#closed}。</p>
     *
     * @param forest 轨迹森林
     * @param parallelism 并行层最大并发
     * @param messageDrain 成员消息消费函数（memberId→待读消息列表；null=无消息区）
     * @param observer 步骤观察者（null=不观察）
     */
    public BlueprintScheduler(final TraceForest forest, final int parallelism,
            final java.util.function.Function<String, List<String>> messageDrain, final StepObserver observer) {
        this.forest = Objects.requireNonNull(forest, "forest");
        if (parallelism < 1) {
            throw new IllegalArgumentException("parallelism must be >= 1, got " + parallelism);
        }
        this.pool = new ThreadPoolExecutor(parallelism, parallelism,
                0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        this.messageDrain = messageDrain;
        this.observer = observer;
    }

    /**
     * 照图执行。
     *
     * @param spec 图纸规格（经 {@link BlueprintLoader} 校验）
     * @param bindings 成员绑定（memberId → 执行体；必须覆盖全部成员）
     * @param userInput 原始用户输入
     * @return 蓝图结果（步骤结果 + 末个实际执行步的产物）
     * @throws BlueprintException 绑定缺口或执行中断
     */
    public BlueprintResult execute(final BlueprintSpec spec, final Map<String, SubAgentExecutor> bindings,
            final String userInput) {
        Objects.requireNonNull(spec, "spec");
        Objects.requireNonNull(bindings, "bindings");
        validateBindings(spec, bindings);
        String rootId = ensureRoot(userInput);
        LinkedHashMap<String, StepOutcome> outcomes = new LinkedHashMap<>();
        String finalOutput = null;
        List<List<StepSpec>> layers = layering(spec);
        for (int layerIndex = 0; layerIndex < layers.size(); layerIndex++) {
            finalOutput = runLayer(new RunContext(spec, bindings, userInput, rootId, layerIndex,
                    layers.get(layerIndex), outcomes), finalOutput);
        }
        return new BlueprintResult(spec.id(), outcomes, finalOutput);
    }

    private static void validateBindings(final BlueprintSpec spec,
            final Map<String, SubAgentExecutor> bindings) {
        for (MemberSpec member : spec.members()) {
            if (!bindings.containsKey(member.id())) {
                throw new BlueprintException("missing binding for member=" + member.id());
            }
        }
    }

    /** 单层执行的完整上下文（参数对象）。 */
    record RunContext(BlueprintSpec spec, Map<String, SubAgentExecutor> bindings,
            String userInput, String rootId, int layerIndex, List<StepSpec> layer,
            LinkedHashMap<String, StepOutcome> outcomes) {
    }

    private String runLayer(final RunContext ctx, final String finalOutputSoFar) {
        List<StepSpec> toExecute = partitionSkipAndExecute(
                ctx.spec(), ctx.rootId(), ctx.layerIndex(), ctx.layer(), ctx.outcomes());
        Map<String, Future<String>> futures = submitSteps(
                ctx.spec(), ctx.bindings(), ctx.userInput(), toExecute, ctx.outcomes());
        return collectResults(toExecute,
                new LayerContext(ctx.spec(), ctx.rootId(), ctx.layerIndex(), null, futures, ctx.outcomes()),
                finalOutputSoFar);
    }

    private List<StepSpec> partitionSkipAndExecute(final BlueprintSpec spec, final String rootId,
            final int layerIndex, final List<StepSpec> layer,
            final LinkedHashMap<String, StepOutcome> outcomes) {
        List<StepSpec> toExecute = new ArrayList<>();
        for (StepSpec step : layer) {
            if (shouldSkip(step, outcomes)) {
                StepOutcome skipped = registerSkipped(spec, rootId, layerIndex, step);
                outcomes.put(step.id(), skipped);
                notifyClosed(skipped);
            } else {
                toExecute.add(step);
            }
        }
        return toExecute;
    }

    private Map<String, Future<String>> submitSteps(final BlueprintSpec spec,
            final Map<String, SubAgentExecutor> bindings, final String userInput,
            final List<StepSpec> toExecute, final LinkedHashMap<String, StepOutcome> outcomes) {
        Map<String, Future<String>> futures = new LinkedHashMap<>();
        for (StepSpec step : toExecute) {
            final String baseGoal = subGoalFor(spec, step, outcomes, userInput);
            final MemberActivity activity = observer == null ? null : observer.open(step);
            final SubAgentExecutor member = bindings.get(step.member());
            // 成员的步骤真正开始执行时才取走消息：排队等线程、最终没轮到执行的步骤不取，消息留在收件箱
            futures.put(step.id(), pool.submit(() -> {
                List<String> messages = drainFor(step.member());
                return runStep(member, userInput, appendMessages(baseGoal, messages), messages, activity);
            }));
        }
        return futures;
    }

    private List<String> drainFor(final String memberId) {
        List<String> drained = messageDrain == null ? null : messageDrain.apply(memberId);
        return drained == null ? List.of() : List.copyOf(drained);
    }

    // 观察时记成员的开始与结果（完整输入 = subGoal + [user input]，与成员实际收到的一致）
    private static String runStep(final SubAgentExecutor member, final String userInput, final String subGoal,
            final List<String> messages, final MemberActivity activity) {
        if (activity == null) {
            return member.execute(userInput, subGoal);
        }
        return activity.record(ReActAgentMember.memberInput(userInput, subGoal), messages,
                () -> member instanceof ActivityAwareExecutor aware
                        ? aware.execute(userInput, subGoal, activity) : member.execute(userInput, subGoal));
    }

    private void notifyClosed(final StepOutcome outcome) {
        if (observer != null) {
            observer.closed(outcome);
        }
    }

    /** 单层执行上下文（参数对象——收敛单层执行的全部入参）。 */
    record LayerContext(BlueprintSpec spec, String rootId, int layerIndex,
            List<StepSpec> layer, Map<String, Future<String>> futures,
            LinkedHashMap<String, StepOutcome> outcomes) {
    }

    // 层内有多个步骤产出时拼成一份（“## 步骤 id”分节，按声明序；council / parallel 不能只取最后一个成员的输出）；
    // 只有一个时就是它；都为空沿用上一层的产物。
    private String collectResults(final List<StepSpec> toExecute, final LayerContext ctx,
            final String finalOutputSoFar) {
        List<String> parts = new ArrayList<>();
        String single = null;
        for (StepSpec step : toExecute) {
            String output = collectOneResult(ctx, step, null);
            if (output != null) {
                single = output;
                parts.add("## " + step.id() + "\n\n" + output);
            }
        }
        if (parts.isEmpty()) {
            return finalOutputSoFar;
        }
        return parts.size() == 1 ? single : String.join("\n\n", parts);
    }

    private String collectOneResult(final LayerContext ctx, final StepSpec step,
            final String currentOutput) {
        String output = awaitStepResult(ctx.spec(), step, ctx.futures());
        String safe = output == null ? "" : output;
        LoopForestTrace.TerminalReason reason = safe.isBlank()
                ? LoopForestTrace.TerminalReason.INCONCLUSIVE : LoopForestTrace.TerminalReason.PASSED;
        String branchId = forest.addFork(ctx.rootId(), ctx.layerIndex(),
                new LoopForestTrace(List.of(safe), reason, 0)).branchId();
        forest.markBranch(branchId, BranchStatus.ACTIVE, null);
        StepOutcome outcome = new StepOutcome(step.id(), step.member(), false, safe, branchId);
        ctx.outcomes().put(step.id(), outcome);
        notifyClosed(outcome);
        return !safe.isBlank() ? safe : currentOutput;
    }

    private String awaitStepResult(final BlueprintSpec spec, final StepSpec step,
            final Map<String, Future<String>> futures) {
        try {
            return futures.get(step.id()).get();
        } catch (InterruptedException ex) {
            // 中断语义：标志随 InterruptedException 上抛，本层不重设（re-interrupt
            // 属门禁禁止项）；包装为 BlueprintException 继续向上传播。
            throw new BlueprintException("blueprint id=" + spec.id() + " step id=" + step.id()
                    + " interrupted: " + ex.getMessage());
        } catch (java.util.concurrent.ExecutionException ex) {
            if (observer != null) {
                observer.failed(step, String.valueOf(ex.getCause().getMessage()));
            }
            throw new BlueprintException("blueprint id=" + spec.id() + " step id=" + step.id()
                    + " failed: " + ex.getCause().getMessage());
        }
    }

    private StepOutcome registerSkipped(final BlueprintSpec spec, final String rootId, final int layerIndex,
            final StepSpec step) {
        String branchId = forest.addFork(rootId, layerIndex,
                new LoopForestTrace(List.of("blueprint-skip"), LoopForestTrace.TerminalReason.INCONCLUSIVE, 0))
                .branchId();
        forest.markBranch(branchId, BranchStatus.PRUNED, "blueprint-skip:" + step.id());
        return new StepOutcome(step.id(), step.member(), true, "", branchId);
    }

    private static boolean shouldSkip(final StepSpec step, final Map<String, StepOutcome> outcomes) {
        if (step.when() != null) {
            StepOutcome checked = outcomes.get(step.when().step());
            String output = checked == null ? "" : checked.outputText().orElse("");
            if (!step.when().isSatisfiedBy(output)) {
                return true;
            }
        }
        if (step.skipIf() != SkipPolicy.DEPS_INCONCLUSIVE) {
            return false;
        }
        return allDepsInconclusive(step, outcomes);
    }

    private static boolean allDepsInconclusive(final StepSpec step,
            final Map<String, StepOutcome> outcomes) {
        boolean anyDep = false;
        for (String dep : step.dependsOn()) {
            StepOutcome upstream = outcomes.get(dep);
            if (upstream == null) {
                continue;
            }
            anyDep = true;
            if (upstream.outputText().isPresent()) {
                return false;
            }
        }
        return anyDep;
    }

    private static String subGoalFor(final BlueprintSpec spec, final StepSpec step,
            final Map<String, StepOutcome> outcomes, final String userInput) {
        MemberSpec member = memberOf(spec, step.member());
        StringBuilder goal = new StringBuilder(member.instruction());
        appendUpstreamOutputs(step, outcomes, goal);
        return goal.toString();
    }

    private static void appendUpstreamOutputs(final StepSpec step,
            final Map<String, StepOutcome> outcomes, final StringBuilder goal) {
        List<String> upstreamOutputs = new ArrayList<>();
        for (String dep : step.dependsOn()) {
            StepOutcome upstream = outcomes.get(dep);
            if (upstream != null) {
                upstream.outputText().ifPresent(upstreamOutputs::add);
            }
        }
        if (!upstreamOutputs.isEmpty()) {
            goal.append("\n\n[upstream outputs]\n").append(String.join("\n---\n", upstreamOutputs));
        }
    }

    /**
     * 消息消费面：subGoal 投影时自动拼入成员待读消息（send_message 的 drain 消费者）。
     *
     * <p>S-1 审计修法：SendMessageTool.drain() 的消费者在此接线——消息写入后
     * 下一次投影时自动携带（取走即清），与上游产物投影同族语义。</p>
     *
     * @param goal 已拼好的 subGoal（instruction + upstream）
     * @param memberMessages 成员待读消息列表（可为 null=无消息区）
     * @return 拼入消息后的完整 subGoal
     */
    static String appendMessages(final String goal, final List<String> memberMessages) {
        if (memberMessages == null || memberMessages.isEmpty()) {
            return goal;
        }
        return goal + "\n\n[pending messages]\n" + String.join("\n---\n", memberMessages);
    }

    private static MemberSpec memberOf(final BlueprintSpec spec, final String memberId) {
        for (MemberSpec member : spec.members()) {
            if (member.id().equals(memberId)) {
                return member;
            }
        }
        throw new BlueprintException("member not found: " + memberId);
    }

    /**
     * 分层：PIPELINE 每步一层（序即列表序）；DAG Kahn 拓扑分层（层内并行）；
     * PARALLEL/SINGLE 单层。
     *
     * @param spec 图纸规格
     * @return 层列表（每层内保持声明序）
     */
    static List<List<StepSpec>> layering(final BlueprintSpec spec) {
        List<StepSpec> steps = spec.steps();
        if (spec.type() == BlueprintType.PIPELINE) {
            return steps.stream().map(List::of).toList();
        }
        if (spec.type() == BlueprintType.DAG) {
            return layerDag(spec, steps);
        }
        return List.of(steps);
    }

    private static List<List<StepSpec>> layerDag(final BlueprintSpec spec, final List<StepSpec> steps) {
        Map<String, Integer> remaining = initInDegrees(steps);
        List<List<StepSpec>> layers = new ArrayList<>();
        List<String> scheduled = new ArrayList<>();
        while (remaining.size() > scheduled.size()) {
            List<StepSpec> ready = collectReadySteps(steps, scheduled, remaining);
            if (ready.isEmpty()) {
                throw new BlueprintException("blueprint id=" + spec.id() + " layering stalled (cycle?)");
            }
            scheduled.addAll(ready.stream().map(StepSpec::id).toList());
            layers.add(ready);
            updateInDegrees(steps, scheduled, remaining);
        }
        return layers;
    }

    private static Map<String, Integer> initInDegrees(final List<StepSpec> steps) {
        Map<String, Integer> remaining = new LinkedHashMap<>();
        steps.forEach(step -> remaining.put(step.id(), step.dependsOn().size()));
        return remaining;
    }

    private static List<StepSpec> collectReadySteps(final List<StepSpec> steps,
            final List<String> scheduled, final Map<String, Integer> remaining) {
        List<StepSpec> ready = new ArrayList<>();
        for (StepSpec step : steps) {
            if (!scheduled.contains(step.id()) && remaining.get(step.id()) == 0) {
                ready.add(step);
            }
        }
        return ready;
    }

    private static void updateInDegrees(final List<StepSpec> steps,
            final List<String> scheduled, final Map<String, Integer> remaining) {
        for (StepSpec step : steps) {
            if (!scheduled.contains(step.id())) {
                long left = step.dependsOn().stream().filter(d -> !scheduled.contains(d)).count();
                remaining.put(step.id(), (int) left);
            }
        }
    }

    private String ensureRoot(final String userInput) {
        if (!forest.roots().isEmpty()) {
            return forest.roots().get(0).branchId();
        }
        String rootId = forest.addRoot(new LoopForestTrace(List.of(userInput == null ? "" : userInput),
                LoopForestTrace.TerminalReason.PASSED, 0)).branchId();
        forest.markBranch(rootId, BranchStatus.ACTIVE, null);
        return rootId;
    }

    @Override
    public void close() {
        pool.shutdown();
    }
}
