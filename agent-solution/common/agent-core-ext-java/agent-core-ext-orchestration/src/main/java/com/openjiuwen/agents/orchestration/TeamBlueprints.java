/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把原版 workflow_run 入参（mode + agents[]）编译成图纸。
 *
 * <p>模式对应（与原版 WorkflowEngine 的调度语义对齐）：</p>
 * <ul>
 *   <li>single：只执行第一个 Agent；</li>
 *   <li>pipeline：依次执行，每一步拿到前面所有步骤的输出；</li>
 *   <li>graph：按 dependsOn 的依赖图执行；condition（某步输出包含 / 不包含某文本）不满足时跳过，
 *       依赖都没有产出时也跳过；</li>
 *   <li>parallel：全部并行；</li>
 *   <li>council：各视角并行；crossReview 时每个视角再拿到第一轮全部结论（含自己的）精炼自己的结论。</li>
 * </ul>
 *
 * <p>Agent 的 role、systemPrompt、context、perspective 都折进成员指令文本；步骤 id 即 Agent id
 * （council 互审步为 {@code review_<id>}）。</p>
 *
 * @since 0.1.3
 */
public final class TeamBlueprints {
    /** 支持的模式。 */
    public static final List<String> MODES = List.of("pipeline", "graph", "council", "parallel", "single");

    private static final int GOAL_TASK_CHARS = 80;

    /** 成员指令里的角色行（{@link #instruction} 写入的“[角色] 角色名”）。 */
    private static final Pattern ROLE_LINE = Pattern.compile("(?m)^\\[角色] *(.+?) *$");

    private TeamBlueprints() {
    }

    /**
     * 原版内联 Agent 定义。
     *
     * @param id 工作流内唯一 id
     * @param role 角色名
     * @param task 任务指令
     * @param systemPrompt 角色设定（可空）
     * @param perspective 视角（council，可空）
     * @param dependsOn 依赖的 Agent id（graph）
     * @param condition 执行条件（graph，可为 null）
     * @param context 任务上下文（可空）
     */
    public record TeamAgent(String id, String role, String task, String systemPrompt, String perspective,
            List<String> dependsOn, StepCondition condition, String context) {
    }

    /**
     * 解析模型给出的 agents 数组。
     *
     * @param raw agents 入参（Map 列表）
     * @return Agent 定义
     * @throws BlueprintException 不是非空数组、缺 task、id 重复或条件写法不对
     */
    public static List<TeamAgent> parseAgents(final Object raw) {
        if (!(raw instanceof List<?> entries) || entries.isEmpty()) {
            throw new BlueprintException("agents must be a non-empty array");
        }
        List<TeamAgent> agents = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            if (!(entries.get(i) instanceof Map<?, ?> entry)) {
                throw new BlueprintException("agents[" + i + "] must be an object");
            }
            String id = text(entry.get("id"));
            id = id.isBlank() ? "agent-" + (i + 1) : id;
            if (!seen.add(id)) {
                throw new BlueprintException("duplicate agent id=" + id);
            }
            String task = text(entry.get("task"));
            if (task.isBlank()) {
                throw new BlueprintException("agent id=" + id + " task must be non-blank");
            }
            String role = text(entry.get("role"));
            agents.add(new TeamAgent(id, role.isBlank() ? id : role, task, text(entry.get("systemPrompt")),
                    text(entry.get("perspective")), List.copyOf(strings(entry.get("dependsOn"))),
                    condition(id, entry.get("condition")).orElse(null), text(entry.get("context"))));
        }
        return agents;
    }

    /**
     * 编译为图纸。
     *
     * @param mode 模式（见 {@link #MODES}）
     * @param agents Agent 定义（非空）
     * @param isCrossReview council 模式是否加互审轮
     * @return 图纸规格
     * @throws BlueprintException 未知模式、依赖引用不存在或成环
     */
    public static BlueprintSpec compile(final String mode, final List<TeamAgent> agents, final boolean isCrossReview) {
        if (mode == null || !MODES.contains(mode)) {
            throw new BlueprintException("unknown mode=" + mode + " (" + String.join("|", MODES) + ")");
        }
        if (agents == null || agents.isEmpty()) {
            throw new BlueprintException("agents must be non-empty");
        }
        List<MemberSpec> members = new ArrayList<>();
        for (TeamAgent agent : agents) {
            members.add(new MemberSpec(agent.id(), instruction(agent)));
        }
        String id = "team-" + mode;
        return switch (mode) {
            case "single" -> new BlueprintSpec(id, BlueprintType.SINGLE, List.of(members.get(0)),
                    List.of(new StepSpec(agents.get(0).id(), agents.get(0).id(), List.of(), null)));
            case "parallel" -> new BlueprintSpec(id, BlueprintType.PARALLEL, members, independentSteps(agents));
            case "pipeline" -> new BlueprintSpec(id, BlueprintType.DAG, members, chainedSteps(agents));
            case "graph" -> new BlueprintSpec(id, BlueprintType.DAG, members, graphSteps(agents));
            default -> council(id, agents, members, isCrossReview);
        };
    }

    /**
     * 模型没给 goal 时由各 Agent 的“角色: 任务”拼出（与原版一致）。
     *
     * @param agents Agent 定义
     * @return 目标文本
     */
    public static String deriveGoal(final List<TeamAgent> agents) {
        List<String> parts = new ArrayList<>();
        for (TeamAgent agent : agents == null ? List.<TeamAgent>of() : agents) {
            String task = agent.task();
            String head = task.length() > GOAL_TASK_CHARS ? task.substring(0, GOAL_TASK_CHARS) : task;
            parts.add(agent.role() + ": " + head);
        }
        return parts.isEmpty() ? "Multi-agent workflow" : String.join("; ", parts);
    }

    /**
     * 成员的角色名：取成员指令里的“[角色] 角色名”行（原版入参编译出的成员都有），没有时为空串。
     *
     * @param instruction 成员指令
     * @return 角色名
     */
    public static String roleOf(final String instruction) {
        Matcher matcher = ROLE_LINE.matcher(instruction == null ? "" : instruction);
        return matcher.find() ? matcher.group(1) : "";
    }

    static String instruction(final TeamAgent agent) {
        StringBuilder text = new StringBuilder();
        if (!agent.context().isBlank()) {
            text.append("[任务上下文]\n").append(agent.context()).append("\n\n---\n\n");
        }
        text.append("[角色] ").append(agent.role()).append('\n');
        if (!agent.systemPrompt().isBlank()) {
            text.append("[角色设定]\n").append(agent.systemPrompt()).append('\n');
        }
        text.append(agent.task());
        if (!agent.perspective().isBlank()) {
            text.append("\n\n[视角] ").append(agent.perspective());
        }
        return text.toString();
    }

    private static List<StepSpec> independentSteps(final List<TeamAgent> agents) {
        List<StepSpec> steps = new ArrayList<>();
        for (TeamAgent agent : agents) {
            steps.add(new StepSpec(agent.id(), agent.id(), List.of(), null));
        }
        return steps;
    }

    // 每一步依赖前面全部步骤：上游产物投影因此带上此前所有输出（原版 pipeline 的累积上下文）
    private static List<StepSpec> chainedSteps(final List<TeamAgent> agents) {
        List<StepSpec> steps = new ArrayList<>();
        List<String> before = new ArrayList<>();
        for (TeamAgent agent : agents) {
            steps.add(new StepSpec(agent.id(), agent.id(), before, null));
            before.add(agent.id());
        }
        return steps;
    }

    private static List<StepSpec> graphSteps(final List<TeamAgent> agents) {
        Set<String> ids = new LinkedHashSet<>();
        agents.forEach(agent -> ids.add(agent.id()));
        List<StepSpec> steps = new ArrayList<>();
        Map<String, List<String>> edges = new HashMap<>();
        for (TeamAgent agent : agents) {
            List<String> deps = new ArrayList<>(agent.dependsOn());
            if (agent.condition() != null && !deps.contains(agent.condition().step())) {
                deps.add(agent.condition().step());
            }
            for (String dep : deps) {
                if (!ids.contains(dep)) {
                    throw new BlueprintException("Invalid dependsOn: agent \"" + agent.id()
                            + "\" references non-existent agent \"" + dep + "\". Valid IDs: " + String.join(", ", ids));
                }
            }
            edges.put(agent.id(), deps);
            steps.add(new StepSpec(agent.id(), agent.id(), deps,
                    deps.isEmpty() ? null : SkipPolicy.DEPS_INCONCLUSIVE, agent.condition()));
        }
        assertAcyclic(edges);
        return steps;
    }

    private static BlueprintSpec council(final String id, final List<TeamAgent> agents,
            final List<MemberSpec> members, final boolean isCrossReview) {
        List<StepSpec> steps = new ArrayList<>(independentSteps(agents));
        if (!isCrossReview) {
            return new BlueprintSpec(id, BlueprintType.PARALLEL, members, steps);
        }
        List<String> firstRound = agents.stream().map(TeamAgent::id).toList();
        List<MemberSpec> all = new ArrayList<>(members);
        for (TeamAgent agent : agents) {
            String reviewId = "review_" + agent.id();
            if (firstRound.contains(reviewId)) {
                throw new BlueprintException("agent id " + reviewId + " collides with the cross-review step id");
            }
            String angle = agent.perspective().isBlank() ? agent.role() : agent.perspective();
            all.add(new MemberSpec(reviewId, "[角色] " + agent.role() + "\n## 交叉审查任务\n你在第一轮以「" + angle
                    + "」视角做了分析。下面的上游输出是第一轮全部成员（含你自己）的分析。请吸纳其他成员发现而你遗漏的"
                    + "重要信息；结论有冲突时基于证据说明立场，对方更有道理就调整；保持你的视角，不要照搬他人结论。"
                    + "最终输出一份独立完整、经过交叉验证的精炼分析。"));
            steps.add(new StepSpec(reviewId, reviewId, firstRound, SkipPolicy.DEPS_INCONCLUSIVE));
        }
        return new BlueprintSpec(id, BlueprintType.DAG, all, steps);
    }

    private static void assertAcyclic(final Map<String, List<String>> edges) {
        Map<String, Integer> inDegree = new LinkedHashMap<>();
        edges.forEach((node, deps) -> inDegree.put(node, deps.size()));
        Deque<String> ready = new ArrayDeque<>();
        inDegree.forEach((node, degree) -> {
            if (degree == 0) {
                ready.add(node);
            }
        });
        int visited = 0;
        while (!ready.isEmpty()) {
            String done = ready.poll();
            visited++;
            for (Map.Entry<String, List<String>> entry : edges.entrySet()) {
                if (entry.getValue().contains(done) && inDegree.merge(entry.getKey(), -1, Integer::sum) == 0) {
                    ready.add(entry.getKey());
                }
            }
        }
        if (visited < edges.size()) {
            throw new BlueprintException("agents dependsOn contains a cycle");
        }
    }

    private static Optional<StepCondition> condition(final String agentId, final Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Optional.empty();
        }
        String type = text(map.get("type"));
        String node = text(map.get("node"));
        if (node.isBlank() || !("output_contains".equals(type) || "output_not_contains".equals(type))) {
            throw new BlueprintException("agent id=" + agentId
                    + " condition needs node and type output_contains|output_not_contains");
        }
        return Optional.of(new StepCondition(node, text(map.get("text")), "output_contains".equals(type)));
    }

    private static List<String> strings(final Object raw) {
        List<String> values = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String value = text(item);
                if (!value.isBlank()) {
                    values.add(value);
                }
            }
        }
        return values;
    }

    private static String text(final Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }
}
