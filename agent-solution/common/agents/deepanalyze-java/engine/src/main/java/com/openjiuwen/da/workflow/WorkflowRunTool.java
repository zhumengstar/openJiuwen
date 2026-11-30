/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.orchestration.BlueprintException;
import com.openjiuwen.agents.orchestration.BlueprintLoader;
import com.openjiuwen.agents.orchestration.BlueprintSpec;
import com.openjiuwen.agents.orchestration.BlueprintTemplates;
import com.openjiuwen.agents.orchestration.DispatchHistory;
import com.openjiuwen.agents.orchestration.DynamicTeamTemplates;
import com.openjiuwen.agents.orchestration.OutputArchive;
import com.openjiuwen.agents.orchestration.RunTranscripts;
import com.openjiuwen.agents.orchestration.TeamBlueprints;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextHolder;
import com.openjiuwen.da.toolcontext.DaToolContextRegistry;
import com.openjiuwen.da.tools.DaSessionWorkspace;
import com.openjiuwen.da.tools.ToolArgs;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * workflow_run 工具——主 Agent 在会话里把编排当工具用（1030 §二.7 三件套首件）。
 *
 * <p>两种入参：图纸 {@code blueprint}（YAML 全文）/ 模板 {@code template} + {@code question}；或原版入参
 * {@code mode} + {@code goal} + {@code agents[]}（{@link TeamBlueprints} 编译成图纸）/ {@code teamName}
 * （内置团队名，映射到随包模板）。出参：{@code status=completed} + {@code workflow_id} + {@code final_output}
 * + {@code steps[]}（含 {@code branch_id}，subagent_transcript 的查询入参来源）；各步完整输出落盘到会话目录
 * {@code workflows/<workflow_id>/}，出参只回传开头与文件路径
 * （{@link OutputArchive}）；每步另带成员摘要 {@code member_summary}（状态、收到的消息数、工具调用数、最近的工具）。
 * 坏入参 / 执行失败 = {@code error}（fail-fast，不静默降级）。</p>
 *
 * <p>运行期间的进度（运行起止、各成员的开始 / 工具调用 / 结果 / 结束）以 workflow_event 写进发起任务自己的 SSE
 * （{@link DaWorkflowEvents}），不依赖前端事先拿到 workflow_id。</p>
 *
 * @since 0.1.3
 */
public final class WorkflowRunTool extends Tool {
    /** 工具 id。 */
    public static final String TOOL_ID = "workflow_run";

    /** 实装静态模板清单（与 workflow-templates 资产对账，漂移即改）。 */
    private static final String SHIPPED_TEMPLATES = "research-pipeline, comprehensive-analysis, "
            + "comprehensive-deep-analysis, generic-parallel-retrieval, multi-perspective-council, "
            + "parallel-deep-retrieval, parallel-research, zero-hallucination";

    /** 团队名映射到的动态模板标记：按会话知识库范围生成跨库对比图纸。 */
    private static final String CROSS_KB = "@cross-kb-comparison";

    /** 原版入参 agents[] 的重复派发检测（按会话，进程内）。 */
    private static final DispatchHistory DISPATCHES = new DispatchHistory();

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DaWorkflowRunner runner;

    private final Path baseRoot;

    /**
     * 构造工具（不落盘：长输出只截断）。
     *
     * @param runner 工作流执行器
     */
    public WorkflowRunTool(final DaWorkflowRunner runner) {
        this(runner, null);
    }

    /**
     * 构造工具。
     *
     * @param runner 工作流执行器
     * @param baseRoot 工作区基础根（各步输出落到其下的会话目录；null 不落盘）
     */
    public WorkflowRunTool(final DaWorkflowRunner runner, final Path baseRoot) {
        super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                .description("Run a multi-agent workflow. Either give mode + goal + agents (inline agents: id, role, "
                        + "task; optional dependsOn/condition for graph, perspective for council, context, "
                        + "systemPrompt) or a saved teamName, or give a blueprint YAML / template name plus the "
                        + "question. Modes: pipeline (sequential, each step sees all earlier outputs), graph "
                        + "(dependency graph), council (parallel perspectives, crossReview adds a review round), "
                        + "parallel, single. Returns per-step outputs; long outputs are saved under "
                        + "workflows/<workflow_id>/ in the session and returned as a preview plus output_file. "
                        + "final_output is the output of the last round that ran (all of its steps, one section per "
                        + "step for council/parallel); write the synthesis yourself. If both agents and teamName are "
                        + "given, agents wins.")
                .inputParams(Map.of("type", "object",
                        "properties", Map.ofEntries(
                                Map.entry("mode", Map.of("type", "string", "enum", TeamBlueprints.MODES)),
                                Map.entry("goal", Map.of("type", "string",
                                        "description", "High-level goal of the workflow (the user's question)")),
                                Map.entry("agents", Map.of("type", "array", "items", Map.of("type", "object"),
                                        "description", "Inline agents: {id, role, task, systemPrompt?, perspective?, "
                                                + "dependsOn?, condition?{type: output_contains|output_not_contains, "
                                                + "node, text}, context?}")),
                                Map.entry("teamName", Map.of("type", "string", "description",
                                        "Saved team name (研究管道, 多视角分析, 并行研究, 全面分析, 并行深度检索, "
                                                + "跨库对比分析, 全面深度分析, 通用并行检索, 零幻觉分析)")),
                                Map.entry("crossReview", Map.of("type", "boolean",
                                        "description", "Council mode: add a cross-review round")),
                                Map.entry("blueprint",
                                        Map.of("type", "string", "description", "Blueprint YAML text")),
                                Map.entry("template", Map.of("type", "string",
                                        "description", "Template name (ships: " + SHIPPED_TEMPLATES + ") "
                                                + "— resolved from workflow-templates when blueprint is empty; "
                                                + "blueprint takes precedence when both are given")),
                                Map.entry("question", Map.of("type", "string",
                                        "description", "The question to run (blueprint / template form)")))))
                .properties(Map.of("resilience", Map.of("timeout_s", runner.getRunTimeoutSeconds())))
                .build());
        this.runner = runner;
        this.baseRoot = baseRoot;
    }

    /**
     * 一次运行请求。
     *
     * @param spec 图纸
     * @param question 根输入
     * @param dispatched 原版入参 agents[] 的各子任务描述（已记入重复派发检测；其余入参为空表）
     */
    private record Request(BlueprintSpec spec, String question, List<String> dispatched) {
        Request(final BlueprintSpec spec, final String question) {
            this(spec, question, List.of());
        }
    }

    @Override
    public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
        Request request;
        try {
            request = isTeamRequest(args) ? teamRequest(args) : blueprintRequest(args);
        } catch (IllegalArgumentException ex) {
            return ToolArgs.fail(ex.getMessage());
        } catch (BlueprintException ex) {
            return ToolArgs.fail("workflow_run failed: " + ex.getMessage());
        }
        // 执行失败或被取消的派发不算进重复派发检测（否则成员模型调用失败后原样重试会被拦）
        boolean isCompleted = false;
        try {
            Optional<DaWorkflowRunOutcome> finished = DaToolContextRegistry
                    .awaitUnlessCancelled(() -> runner.run(request.spec(), request.question()));
            if (finished.isEmpty()) {
                return ToolArgs.fail("workflow_run cancelled by user; running members stop before their next model "
                        + "call");
            }
            DaWorkflowRunOutcome outcome = finished.orElseThrow();
            Path root = baseRoot == null ? null : DaSessionWorkspace.effectiveRoot(baseRoot);
            Map<String, Object> data = OutputArchive.workflowData(outcome.workflowId(), outcome.result(), root,
                    outcome.runPrefix());
            attachMembers(data, outcome.workflowId(), outcome.runPrefix());
            isCompleted = true;
            return ToolOutput.builder().success(true).data(data).build();
        } catch (BlueprintException | IllegalArgumentException | IllegalStateException ex) {
            return ToolOutput.builder().success(false).error("workflow_run failed: " + ex.getMessage()).build();
        } finally {
            if (!isCompleted && !request.dispatched().isEmpty()) {
                DISPATCHES.forget(DaOrchestrationScope.currentKey(), request.dispatched());
            }
        }
    }

    @Override
    public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
        return List.of(invoke(args, kwargs)).iterator();
    }

    // 每步附成员摘要（状态、收到的消息数、工具调用数、最近的工具）：送达与否、成员做了什么不必再从输出里猜。
    // 出参的 branch_id 带本次运行的前缀（r<n>/b-<m>，上游 #457），成员记录按不带前缀的分支号登记，查之前去掉前缀
    private void attachMembers(final Map<String, Object> data, final String workflowId, final String runPrefix) {
        Optional<RunTranscripts.Run> run = runner.getTranscripts().find(DaOrchestrationScope.currentKey(), workflowId);
        if (run.isEmpty() || !(data.get("steps") instanceof List<?> steps)) {
            return;
        }
        for (Object step : steps) {
            if (step instanceof Map<?, ?> view && view.get("branch_id") instanceof String branchId) {
                String prefix = runPrefix == null || runPrefix.isEmpty() ? "" : runPrefix + "/";
                String localId = !prefix.isEmpty() && branchId.startsWith(prefix) ? branchId.substring(prefix.length())
                        : branchId;
                run.get().activityOf(localId).ifPresent(activity -> putMember(view, activity.summary()));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void putMember(final Map<?, ?> step, final Map<String, Object> member) {
        ((Map<String, Object>) step).put("member_summary", member);
    }

    private static boolean isTeamRequest(final Map<String, Object> args) {
        return ToolArgs.str(args.get("blueprint")).isBlank() && ToolArgs.str(args.get("template")).isBlank()
                && (args.get("agents") != null || !ToolArgs.str(args.get("teamName")).isBlank()
                        || !ToolArgs.str(args.get("mode")).isBlank());
    }

    private static Request blueprintRequest(final Map<String, Object> args) {
        String blueprint = ToolArgs.str(args.get("blueprint"));
        String template = ToolArgs.str(args.get("template"));
        String question = ToolArgs.str(args.get("question"));
        if (question.isBlank()) {
            throw new IllegalArgumentException("question is required");
        }
        if (blueprint.isBlank() && !template.isBlank()) {
            blueprint = loadTemplate(template)
                    .orElseThrow(() -> new IllegalArgumentException("unknown template: " + template));
        }
        if (blueprint.isBlank()) {
            throw new IllegalArgumentException("blueprint or template is required");
        }
        return new Request(BlueprintLoader.load(blueprint), question);
    }

    // 原版入参：teamName（内置团队名 → 随包模板 / 跨库对比按知识库范围生成）或 mode + agents[]；两者都给时以 agents 为准
    private static Request teamRequest(final Map<String, Object> args) {
        String teamName = args.get("agents") == null ? ToolArgs.str(args.get("teamName")) : "";
        String goal = ToolArgs.str(args.get("goal")).isBlank() ? ToolArgs.str(args.get("question"))
                : ToolArgs.str(args.get("goal"));
        if (!teamName.isBlank()) {
            String id = BlueprintTemplates.resolve(WorkflowRunTool.class, teamName).orElseThrow(() ->
                    new IllegalArgumentException("Team not found: \"" + teamName + "\". Available teams: "
                            + String.join(", ", BlueprintTemplates.teamNames(WorkflowRunTool.class).keySet())));
            String question = goal.isBlank() ? teamName : goal;
            if (CROSS_KB.equals(id)) {
                List<String> kbIds = DaToolContextHolder.get().map(DaToolContext::kbScope).orElse(List.of());
                return new Request(DynamicTeamTemplates.crossKbComparison(kbIds), question);
            }
            return new Request(BlueprintLoader.load(loadTemplate(id).orElseThrow(() ->
                    new IllegalArgumentException("unknown template: " + id))), question);
        }
        if (args.get("agents") == null) {
            throw new IllegalArgumentException("Either 'teamName' or 'agents' must be provided to workflow_run.");
        }
        List<TeamBlueprints.TeamAgent> agents = TeamBlueprints.parseAgents(agentsArg(args.get("agents")));
        String mode = ToolArgs.str(args.get("mode")).isBlank() ? "parallel" : ToolArgs.str(args.get("mode"));
        BlueprintSpec spec = TeamBlueprints.compile(mode, agents, Boolean.TRUE.equals(args.get("crossReview")));
        List<String> tasks = agents.stream().map(TeamBlueprints.TeamAgent::task).toList();
        Optional<String> duplicate = DISPATCHES.checkAndRecord(DaOrchestrationScope.currentKey(), tasks);
        if (duplicate.isPresent()) {
            throw new IllegalArgumentException(duplicate.orElseThrow());
        }
        return new Request(spec, goal.isBlank() ? TeamBlueprints.deriveGoal(agents) : goal, tasks);
    }

    // 模型偶尔把 agents 数组序列化成 JSON 字符串传入：是数组文本就解析后再用
    static Object agentsArg(final Object raw) {
        if (!(raw instanceof String text) || !text.strip().startsWith("[")) {
            return raw;
        }
        try {
            return MAPPER.readValue(text, List.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("agents must be a JSON array of objects; the string given is not "
                    + "valid JSON: " + ex.getOriginalMessage(), ex);
        }
    }

    /**
     * 按名解析模板——classpath {@code workflow-templates/<name>.yaml}；也接受内置团队名（{@link BlueprintTemplates}）。
     *
     * @param name 模板名或团队名
     * @return 图纸 YAML 全文；非法名或不存在返回 {@link Optional#empty()}
     */
    static Optional<String> loadTemplate(final String name) {
        return BlueprintTemplates.load(WorkflowRunTool.class, name);
    }
}
