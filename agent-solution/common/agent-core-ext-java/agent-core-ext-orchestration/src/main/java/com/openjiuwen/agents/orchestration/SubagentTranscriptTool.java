/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.openjiuwen.agents.reactrails.loopforest.observability.BranchedTrace;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * subagent_transcript 工具——获取子 Agent 执行轨迹（原版 62 工具，通道④内嵌）。
 *
 * <p>纯复用 TraceForest 查询面（R10 碰撞裁决：零新数据结构）：按 branchId 查
 * 分支详情/子分支/祖先路径。TraceForest 是编排引擎的审计底座，本工具只是
 * 模型可见的查询面包装。</p>
 *
 * <p>生产装配查 {@link RunTranscripts}：只看当前会话的运行，每次运行一个根分支；
 * 分支 id 带运行前缀（{@code r2/b-3}），不带前缀时从最近一次运行往前找。</p>
 *
 * <p>运行登记了成员活动（{@link MemberActivity}，调度器带观察者时）时：所查分支带 {@code member}——成员 id、
 * 角色、状态、收到的完整输入、随输入送达的消息、每次工具调用（参数与结果已截断）和输出开头；子分支带成员摘要，
 * 根分支带全部成员摘要。另可按委托任务 id（{@code task-N}）查 delegate_task 执行体的同一份记录。
 * 分支阶段文本（成员输出全文）每段只回传开头 {@link #PHASE_CHARS} 字，完整输出见 workflow_run 落盘的文件。</p>
 *
 * @since 0.1.3
 */
public final class SubagentTranscriptTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "subagent_transcript";

    /** 每段阶段文本回传上限（字）。 */
    public static final int PHASE_CHARS = OutputArchive.STEP_INLINE_CHARS;

    private final Supplier<List<RunTranscripts.Run>> runs;

    private final Function<String, Optional<MemberActivity>> taskLookup;

    /**
     * 构造工具（直接查一棵森林，分支 id 不带前缀）。
     *
     * @param forest 轨迹森林
     */
    public SubagentTranscriptTool(final TraceForest forest) {
        this(() -> List.of(RunTranscripts.Run.single(forest)), id -> Optional.empty());
    }

    /**
     * 构造工具（按会话查 workflow_run 的运行记录，另可按委托任务 id 查执行体记录）。
     *
     * @param transcripts 运行记录（与执行器写入面同源）
     * @param ownerKey 当前会话键（在工具线程上取）
     * @param taskLookup 委托任务 id → 执行体记录（只查当前会话；在工具线程上调用）
     */
    public SubagentTranscriptTool(final RunTranscripts transcripts, final Supplier<String> ownerKey,
            final Function<String, Optional<MemberActivity>> taskLookup) {
        this(() -> transcripts.runsOf(ownerKey.get()), taskLookup);
    }

    private SubagentTranscriptTool(final Supplier<List<RunTranscripts.Run>> runs,
            final Function<String, Optional<MemberActivity>> taskLookup) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Read the execution transcript of a sub-agent branch. Input a branch_id "
                        + "(from workflow_run steps) to get the branch trace, its children, and its path to root; "
                        + "a member branch also shows the member id, the full input it received, messages delivered "
                        + "to it, and each tool call it made (arguments and results truncated). "
                        + "Use 'roots' as branch_id to list the root branch of each workflow run in this session, "
                        + "or a task_id from delegate_task (task-N) to see that delegated sub-agent.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of(
                                "branch_id", Map.of("type", "string",
                                        "description", "Branch ID from the orchestration trace (e.g. r1/b-2), "
                                                + "'roots' to list roots, or a delegate_task task_id"),
                                "include_children", Map.of("type", "boolean",
                                        "description", "Include child branches (default true)")),
                        "required", List.of("branch_id")))
                .build());
        this.runs = runs;
        this.taskLookup = taskLookup;
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        String branchId = args.get("branch_id") instanceof String s ? s : "";
        if (branchId.isBlank()) {
            return ToolOutput.builder().success(false).error("branch_id is required").build();
        }
        boolean includeChildren = !(args.get("include_children") instanceof Boolean b) || b;
        List<RunTranscripts.Run> visible = runs.get();
        if ("roots".equals(branchId)) {
            return ToolOutput.builder().success(true).data(Map.of("roots", rootSummaries(visible))).build();
        }
        Optional<RunTranscripts.Run> owner = locate(visible, branchId);
        if (owner.isEmpty()) {
            Optional<MemberActivity> task = taskLookup.apply(branchId);
            if (task.isPresent()) {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("task_id", branchId);
                data.put("member", task.get().snapshot());
                return ToolOutput.builder().success(true).data(data).build();
            }
            return ToolOutput.builder().success(false)
                    .error("branch not found: " + branchId).build();
        }
        RunTranscripts.Run run = owner.get();
        String localId = localId(run, branchId).orElseThrow();
        TraceForest forest = run.forest();
        Map<String, Object> result = new LinkedHashMap<>();
        Map<String, Object> branch = branchSummary(run, forest.get(localId).orElseThrow());
        run.activityOf(localId).ifPresent(activity -> branch.put("member", activity.snapshot()));
        result.put("branch", branch);
        if (includeChildren) {
            List<Map<String, Object>> children = new ArrayList<>();
            for (BranchedTrace child : forest.childrenOf(localId)) {
                Map<String, Object> summary = branchSummary(run, child);
                run.activityOf(child.branchId()).ifPresent(activity -> summary.put("member", activity.summary()));
                children.add(summary);
            }
            result.put("children", children);
        }
        List<String> path = new ArrayList<>();
        for (BranchedTrace ancestor : forest.pathToRoot(localId)) {
            path.add(run.qualify(ancestor.branchId()));
        }
        result.put("path_to_root", path);
        result.put("depth", forest.depth(localId));
        return ToolOutput.builder().success(true).data(result).build();
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    private static List<Map<String, Object>> rootSummaries(final List<RunTranscripts.Run> visible) {
        List<Map<String, Object>> roots = new ArrayList<>();
        for (RunTranscripts.Run run : visible) {
            for (BranchedTrace root : run.forest().roots()) {
                Map<String, Object> summary = branchSummary(run, root);
                if (!run.workflowId().isEmpty()) {
                    summary.put("workflow_id", run.workflowId());
                }
                List<Map<String, Object>> members = new ArrayList<>();
                run.activities().forEach(activity -> members.add(activity.summary()));
                if (!members.isEmpty()) {
                    summary.put("members", members);
                }
                roots.add(summary);
            }
        }
        return roots;
    }

    private static Optional<RunTranscripts.Run> locate(final List<RunTranscripts.Run> visible,
            final String branchId) {
        for (int i = visible.size() - 1; i >= 0; i--) {
            RunTranscripts.Run run = visible.get(i);
            Optional<String> localId = localId(run, branchId);
            if (localId.isPresent() && run.forest().get(localId.get()).isPresent()) {
                return Optional.of(run);
            }
        }
        return Optional.empty();
    }

    // 带前缀的 id 只在对应运行里找；不带前缀的 id 在每次运行里找
    private static Optional<String> localId(final RunTranscripts.Run run, final String branchId) {
        int slash = branchId.indexOf('/');
        if (slash < 0) {
            return Optional.of(branchId);
        }
        return branchId.substring(0, slash).equals(run.prefix())
                ? Optional.of(branchId.substring(slash + 1)) : Optional.empty();
    }

    private static Map<String, Object> branchSummary(final RunTranscripts.Run run, final BranchedTrace trace) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("branch_id", run.qualify(trace.branchId()));
        List<?> phases = trace.trace().phases() == null ? List.of() : trace.trace().phases();
        summary.put("phases", phases.stream()
                .map(phase -> phase instanceof String text ? MemberActivity.clip(text, PHASE_CHARS) : phase).toList());
        summary.put("terminal_reason", String.valueOf(trace.trace().terminalReason()));
        return summary;
    }
}
