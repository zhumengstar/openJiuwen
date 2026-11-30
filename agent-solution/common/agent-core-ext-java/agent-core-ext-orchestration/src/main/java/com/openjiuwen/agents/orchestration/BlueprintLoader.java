/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 图纸装载与校验——YAML 数据 → {@link BlueprintSpec}，fail-fast。
 *
 * <p>校验规则（设计稿 §6 场景 6-10 的判据）：</p>
 * <ul>
 *   <li>顶层 blueprint 必须存在；id 非空；type 可识别；members 非空且 id 唯一、
 *       instruction 非空；</li>
 *   <li>steps：id 唯一、member 引用已声明；</li>
 *   <li>PIPELINE：steps 非空且各步无 depends_on（序即列表序）；</li>
 *   <li>DAG：steps 非空、depends_on 引用存在且<b>无环</b>（Kahn 残留即报环）；</li>
 *   <li>PARALLEL：steps 必须省略（由成员推导全员同层）；</li>
 *   <li>SINGLE：恰好一个成员且 steps 至多一步（省略时由该成员推导）；</li>
 *   <li>CROSS_VALIDATION：steps 必须省略（由 perspectives/auditor 展开）；
 *       review 仅接受布尔标量 true/false 或缺省，其余形态拒绝。</li>
 * </ul>
 *
 * @since 2026-10
 */
public final class BlueprintLoader {
    private BlueprintLoader() {
    }

    /**
     * 装载并校验图纸文本。
     *
     * <p>四种基本型直接装载；{@code cross_validation} 输入形态在此<b>编译为
     * DAG</b>（P0-2 第五图纸：视角层并行 → 可选互审层 → 审计员汇点）。</p>
     *
     * @param yaml 图纸 YAML 全文
     * @return 图纸规格（cross_validation 的编译产物 {@code type()==DAG}）
     * @throws BlueprintException 结构不合规
     */
    public static BlueprintSpec load(final String yaml) {
        Map<String, Object> root;
        try {
            root = new ObjectMapper(new YAMLFactory()).readValue(yaml,
                    new TypeReference<Map<String, Object>>() {
                    });
        } catch (IOException ex) {
            throw new BlueprintException("blueprint yaml is not parseable: " + ex.getMessage());
        }
        Object blueprint = root == null ? null : root.get("blueprint");
        if (!(blueprint instanceof Map<?, ?> bp)) {
            throw new BlueprintException("missing top-level 'blueprint' mapping");
        }
        String id = text(bp.get("id"));
        if (id.isBlank()) {
            throw new BlueprintException("blueprint.id must be non-blank");
        }
        String typeRaw = text(bp.get("type"));
        if ("cross_validation".equals(typeRaw)) {
            return compileCrossValidation(id, bp);
        }
        BlueprintType type = parseType(typeRaw);
        List<MemberSpec> members = parseMembers(bp.get("members"));
        List<StepSpec> steps = parseSteps(bp.get("steps"), members);
        validateShape(id, type, members, steps);
        return new BlueprintSpec(id, type, members, normalizeSteps(type, members, steps));
    }

    /**
     * 交叉验证图纸编译——"图纸的图纸"（宏展开为 DAG，调度器零专用分支）。
     *
     * <p>展开形态：</p>
     * <ul>
     *   <li>视角层：每视角一步 {@code p_<id>}（无依赖，层内并行）；</li>
     *   <li>互审层（{@code review: true}）：每视角一步 {@code r_<id>}，
     *       成员 {@code review_<id>}（宿主可绑定同款或新 agent），依赖<b>其他</b>
     *       视角的 {@code p_} 步——只看别人的结论，挑错不重写自己；</li>
     *   <li>审计层：{@code audit} 一步（成员即 auditor 声明），依赖全部
     *       {@code p_}（及全部 {@code r_}，若有互审）——subGoal 自动携带
     *       全体结论投影（{@link BlueprintScheduler} 的 depends_on 语义）。</li>
     * </ul>
     *
     * @param id 图纸 id
     * @param bp 原始 blueprint 映射
     * @return 编译产物（{@code type()==DAG}）
     */
    private static BlueprintSpec compileCrossValidation(final String id, final Map<?, ?> bp) {
        if (bp.containsKey("steps")) {
            // 转测评审(#32 D1):cross_validation 的 steps 由 perspectives/auditor 展开,
            // 作者声明 steps 属写错——与 parallel「声明即拒绝」同哲学,装载期拒绝
            throw new BlueprintException("blueprint id=" + id
                    + " cross_validation must not declare 'steps' (steps are derived from perspectives/auditor)");
        }
        List<MemberSpec> perspectives = parseMembers(bp.get("perspectives"));
        if (perspectives.size() < 2) {
            throw new BlueprintException("blueprint id=" + id
                    + " cross_validation requires at least 2 perspectives");
        }
        boolean review = parseReviewFlag(id, bp.get("review"));
        if (!(bp.get("auditor") instanceof Map<?, ?> auditorRaw)) {
            throw new BlueprintException("blueprint id=" + id + " cross_validation requires an auditor mapping");
        }
        MemberSpec auditor = parseSingleMember(auditorRaw, "auditor");
        List<MemberSpec> members = new ArrayList<>(perspectives);
        List<StepSpec> steps = new ArrayList<>();
        List<String> perspectiveStepIds = new ArrayList<>();
        for (MemberSpec perspective : perspectives) {
            String stepId = "p_" + perspective.id();
            perspectiveStepIds.add(stepId);
            steps.add(new StepSpec(stepId, perspective.id(), List.of(), null));
        }
        List<String> reviewStepIds = buildReviewLayer(review, perspectives, members, perspectiveStepIds, steps);
        List<String> auditDeps = new ArrayList<>(perspectiveStepIds);
        auditDeps.addAll(reviewStepIds);
        steps.add(new StepSpec("audit", auditor.id(), auditDeps, null));
        members.add(auditor);
        Map<String, Boolean> seenMemberIds = new HashMap<>();
        for (MemberSpec member : members) {
            if (seenMemberIds.put(member.id(), Boolean.TRUE) != null) {
                throw new BlueprintException("blueprint id=" + id + " cross_validation duplicate member id="
                        + member.id() + " (perspectives/auditor/review_* must not collide)");
            }
        }
        validateShape(id, BlueprintType.DAG, members, steps);
        return new BlueprintSpec(id, BlueprintType.DAG, members, steps);
    }

    /**
     * 构建互审层成员与步骤。
     *
     * @param review 是否启用互审
     * @param perspectives 视角列表
     * @param members 成员列表（追加互审成员）
     * @param perspectiveStepIds 视角步骤 id 列表
     * @param steps 步骤列表（追加互审步骤）
     * @return 互审步骤 id 列表（未启用互审返回空列表）
     */
    private static List<String> buildReviewLayer(final boolean review, final List<MemberSpec> perspectives,
            final List<MemberSpec> members, final List<String> perspectiveStepIds, final List<StepSpec> steps) {
        List<String> reviewStepIds = new ArrayList<>();
        if (!review) {
            return reviewStepIds;
        }
        ReviewBuildContext ctx = new ReviewBuildContext(members, perspectiveStepIds, steps, reviewStepIds);
        for (MemberSpec perspective : perspectives) {
            addReviewMember(perspective, perspectives, ctx);
        }
        return reviewStepIds;
    }

    private static void addReviewMember(final MemberSpec perspective,
            final List<MemberSpec> perspectives, final ReviewBuildContext ctx) {
        String reviewMemberId = "review_" + perspective.id();
        ctx.members().add(new MemberSpec(reviewMemberId,
                "互审轮：你原视角是「" + perspective.instruction() + "」。"
                        + "以下是其他视角的结论，请只针对它们挑错与补漏，不要重写自己的结论。"));
        List<String> others = collectOtherStepIds(perspective, perspectives, ctx.perspectiveStepIds());
        String reviewStepId = "r_" + perspective.id();
        ctx.reviewStepIds().add(reviewStepId);
        ctx.steps().add(new StepSpec(reviewStepId, reviewMemberId, others, null));
    }

    private static List<String> collectOtherStepIds(final MemberSpec perspective,
            final List<MemberSpec> perspectives, final List<String> perspectiveStepIds) {
        List<String> others = new ArrayList<>();
        for (int i = 0; i < perspectives.size(); i++) {
            if (!perspectives.get(i).id().equals(perspective.id())) {
                others.add(perspectiveStepIds.get(i));
            }
        }
        return others;
    }

    /** 互审层构建上下文（参数对象）。 */
    private record ReviewBuildContext(List<MemberSpec> members, List<String> perspectiveStepIds,
            List<StepSpec> steps, List<String> reviewStepIds) {
    }

    private static MemberSpec parseSingleMember(final Map<?, ?> raw, final String what) {
        String memberId = text(raw.get("id"));
        if (memberId.isBlank()) {
            throw new BlueprintException(what + " id must be non-blank");
        }
        String instruction = text(raw.get("instruction"));
        if (instruction.isBlank()) {
            throw new BlueprintException(what + " id=" + memberId + " instruction must be non-blank");
        }
        return new MemberSpec(memberId, instruction);
    }

    private static List<StepSpec> normalizeSteps(final BlueprintType type, final List<MemberSpec> members,
            final List<StepSpec> steps) {
        if (type == BlueprintType.PARALLEL) {
            List<StepSpec> derived = new ArrayList<>();
            for (MemberSpec member : members) {
                derived.add(new StepSpec(member.id(), member.id(), List.of(), null));
            }
            return derived;
        }
        if (steps.isEmpty() && members.size() == 1) {
            MemberSpec only = members.get(0);
            return List.of(new StepSpec(only.id(), only.id(), List.of(), null));
        }
        if (type == BlueprintType.PIPELINE) {
            // 隐式串联物化为 depends_on 链（s[i] 依赖 s[i-1]）——上游产物投影与
            // DEPS_INCONCLUSIVE 跳过链都消费 depends_on，隐式序必须落成显式边
            List<StepSpec> chained = new ArrayList<>();
            for (int i = 0; i < steps.size(); i++) {
                StepSpec step = steps.get(i);
                chained.add(i == 0 ? step
                        : new StepSpec(step.id(), step.member(), List.of(steps.get(i - 1).id()), step.skipIf()));
            }
            return chained;
        }
        return steps;
    }

    private static BlueprintType parseType(final String raw) {
        if (raw.isBlank()) {
            throw new BlueprintException("blueprint.type must be one of pipeline|dag|parallel|single");
        }
        return switch (raw) {
            case "pipeline" -> BlueprintType.PIPELINE;
            case "dag" -> BlueprintType.DAG;
            case "parallel" -> BlueprintType.PARALLEL;
            case "single" -> BlueprintType.SINGLE;
            default -> throw new BlueprintException("unknown blueprint.type=" + raw
                    + " (pipeline|dag|parallel|single|cross_validation)");
        };
    }

    private static List<MemberSpec> parseMembers(final Object raw) {
        if (!(raw instanceof List<?> entries) || entries.isEmpty()) {
            throw new BlueprintException("blueprint.members must be a non-empty array");
        }
        List<MemberSpec> members = new ArrayList<>();
        Map<String, Boolean> seen = new HashMap<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> m)) {
                throw new BlueprintException("member entry must be a mapping");
            }
            String id = text(m.get("id"));
            if (id.isBlank()) {
                throw new BlueprintException("member id must be non-blank");
            }
            if (seen.put(id, Boolean.TRUE) != null) {
                throw new BlueprintException("duplicate member id=" + id);
            }
            String instruction = text(m.get("instruction"));
            if (instruction.isBlank()) {
                throw new BlueprintException("member id=" + id + " instruction must be non-blank");
            }
            members.add(new MemberSpec(id, instruction));
        }
        return members;
    }

    private static List<StepSpec> parseSteps(final Object raw, final List<MemberSpec> members) {
        List<StepSpec> steps = new ArrayList<>();
        if (raw == null) {
            return steps;
        }
        if (!(raw instanceof List<?> entries)) {
            throw new BlueprintException("blueprint.steps must be an array when present");
        }
        Map<String, Boolean> memberIds = new HashMap<>();
        for (MemberSpec member : members) {
            memberIds.put(member.id(), Boolean.TRUE);
        }
        Map<String, Boolean> stepIds = new HashMap<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> s)) {
                throw new BlueprintException("step entry must be a mapping");
            }
            String id = text(s.get("id"));
            if (id.isBlank()) {
                throw new BlueprintException("step id must be non-blank");
            }
            if (stepIds.put(id, Boolean.TRUE) != null) {
                throw new BlueprintException("duplicate step id=" + id);
            }
            String member = text(s.get("member"));
            if (member.isBlank()) {
                throw new BlueprintException("step id=" + id + " member must be non-blank");
            }
            if (!memberIds.containsKey(member)) {
                throw new BlueprintException("step id=" + id + " references undeclared member=" + member);
            }
            List<String> dependsOn = new ArrayList<>();
            if (s.get("depends_on") instanceof List<?> deps) {
                for (Object dep : deps) {
                    dependsOn.add(text(dep));
                }
            }
            SkipPolicy skipIf = null;
            String skipRaw = text(s.get("skip_if"));
            if (!skipRaw.isBlank()) {
                skipIf = switch (skipRaw) {
                    case "NEVER" -> SkipPolicy.NEVER;
                    case "DEPS_INCONCLUSIVE" -> SkipPolicy.DEPS_INCONCLUSIVE;
                    default -> throw new BlueprintException(
                            "step id=" + id + " unknown skip_if=" + skipRaw + " (NEVER|DEPS_INCONCLUSIVE)");
                };
            }
            steps.add(new StepSpec(id, member, dependsOn, skipIf));
        }
        return steps;
    }

    private static void validateShape(final String id, final BlueprintType type, final List<MemberSpec> members,
            final List<StepSpec> steps) {
        switch (type) {
            case PIPELINE -> validatePipeline(id, steps);
            case DAG -> validateDag(id, steps);
            case PARALLEL -> validateParallel(id, steps);
            case SINGLE -> validateSingle(id, members, steps);
        }
    }

    private static void validatePipeline(final String id, final List<StepSpec> steps) {
        if (steps.isEmpty()) {
            throw new BlueprintException("blueprint id=" + id + " pipeline requires non-empty steps");
        }
        for (StepSpec step : steps) {
            if (!step.dependsOn().isEmpty()) {
                throw new BlueprintException("blueprint id=" + id + " pipeline step id=" + step.id()
                        + " must not declare depends_on (order is the list order)");
            }
        }
    }

    private static void validateDag(final String id, final List<StepSpec> steps) {
        if (steps.isEmpty()) {
            throw new BlueprintException("blueprint id=" + id + " dag requires non-empty steps");
        }
        Map<String, List<String>> edges = new LinkedHashMap<>();
        for (StepSpec step : steps) {
            edges.put(step.id(), step.dependsOn());
        }
        validateDagEdges(id, steps, edges);
        assertAcyclic(id, edges);
    }

    private static void validateDagEdges(final String id, final List<StepSpec> steps,
            final Map<String, List<String>> edges) {
        for (StepSpec step : steps) {
            for (String dep : step.dependsOn()) {
                validateDagEdge(id, step, dep, edges);
            }
        }
    }

    private static void validateDagEdge(final String id, final StepSpec step, final String dep,
            final Map<String, List<String>> edges) {
        if (!edges.containsKey(dep)) {
            throw new BlueprintException("blueprint id=" + id + " step id=" + step.id()
                    + " depends_on unknown step=" + dep);
        }
        if (dep.equals(step.id())) {
            throw new BlueprintException("blueprint id=" + id + " step id=" + step.id()
                    + " depends on itself");
        }
    }

    private static void validateParallel(final String id, final List<StepSpec> steps) {
        if (!steps.isEmpty()) {
            throw new BlueprintException("blueprint id=" + id
                    + " parallel must omit steps (derived from members)");
        }
    }

    private static void validateSingle(final String id, final List<MemberSpec> members,
            final List<StepSpec> steps) {
        if (members.size() != 1) {
            throw new BlueprintException("blueprint id=" + id + " single requires exactly one member");
        }
        if (steps.size() > 1) {
            throw new BlueprintException("blueprint id=" + id + " single allows at most one step");
        }
        if (!steps.isEmpty() && !steps.get(0).dependsOn().isEmpty()) {
            throw new BlueprintException("blueprint id=" + id + " step id=" + steps.get(0).id()
                    + " single step must not declare depends_on");
        }
    }

    private static void assertAcyclic(final String id, final Map<String, List<String>> edges) {
        Map<String, Integer> indegree = new LinkedHashMap<>();
        edges.forEach((step, deps) -> indegree.put(step, deps.size()));
        Deque<String> ready = new ArrayDeque<>();
        indegree.forEach((step, deg) -> {
            if (deg == 0) {
                ready.add(step);
            }
        });
        int visited = 0;
        Map<String, List<String>> dependents = new LinkedHashMap<>();
        edges.forEach((step, deps) -> {
            for (String dep : deps) {
                dependents.computeIfAbsent(dep, k -> new ArrayList<>()).add(step);
            }
        });
        while (!ready.isEmpty()) {
            String current = ready.poll();
            visited++;
            for (String next : dependents.getOrDefault(current, List.of())) {
                int remain = indegree.merge(next, -1, Integer::sum);
                if (remain == 0) {
                    ready.add(next);
                }
            }
        }
        if (visited != edges.size()) {
            throw new BlueprintException("blueprint id=" + id + " dag has a dependency cycle (visited " + visited
                    + " of " + edges.size() + " steps)");
        }
    }

    private static String text(final Object raw) {
        return raw == null ? "" : String.valueOf(raw).strip();
    }

    // 转测评审(#32 V3):review 键与 skip_if 同哲学——仅 true/false/缺省合法,
    // 映射/列表/其他标量等写错形态装载期 fail-fast,不静默降级为不启用
    private static boolean parseReviewFlag(final String id, final Object raw) {
        if (raw == null) {
            return false;
        }
        if (raw instanceof Boolean flag) {
            return flag;
        }
        String value = text(raw);
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return Boolean.parseBoolean(value);
        }
        throw new BlueprintException("blueprint id=" + id
                + " cross_validation review must be a boolean scalar (true/false)");
    }
}
