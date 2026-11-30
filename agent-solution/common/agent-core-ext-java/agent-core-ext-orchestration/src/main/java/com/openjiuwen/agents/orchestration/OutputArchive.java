/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 子 Agent 输出落盘与回传视图：完整输出写进会话目录，回给主 Agent 的只是开头一段和文件路径，
 * 主 Agent 的上下文不被成员的长输出撑满（原版 workflow_run 同样把每个子 Agent 的输出落盘）。
 *
 * <p>路径都相对会话目录、用正斜杠，主 Agent 可直接交给 read_file 或 push_content(filePath=...)。</p>
 *
 * @since 0.1.3
 */
public final class OutputArchive {
    /** 单步输出回传上限（字）：超出只回传开头这么多并附文件路径。 */
    public static final int STEP_INLINE_CHARS = 1500;

    /** 最终输出回传上限（字）。 */
    public static final int FINAL_INLINE_CHARS = 4000;

    private OutputArchive() {
    }

    /**
     * 回传视图：短的原样返回；长的截取开头并指向完整文件。
     *
     * @param text 完整文本
     * @param root 会话目录（null 时不落盘）
     * @param relativePath 文件相对会话目录的路径
     * @param inlineLimit 原样回传的上限（字）
     * @param isAlwaysSaved true = 不论长短都落盘；false = 超出上限才落盘
     * @return output / output_chars，落盘时另有 output_file
     */
    public static Map<String, Object> view(final String text, final Path root, final String relativePath,
            final int inlineLimit, final boolean isAlwaysSaved) {
        String full = text == null ? "" : text;
        boolean isLong = full.length() > inlineLimit;
        String saved = root != null && relativePath != null && !full.isBlank() && (isAlwaysSaved || isLong)
                ? save(root, relativePath, full).orElse(null) : null;
        Map<String, Object> view = new LinkedHashMap<>();
        if (!isLong) {
            view.put("output", full);
        } else {
            view.put("output", full.substring(0, inlineLimit) + "\n…[共 " + full.length() + " 字，"
                    + (saved == null ? "已截断" : "完整内容见 " + saved) + "]");
        }
        view.put("output_chars", full.length());
        if (saved != null) {
            view.put("output_file", saved);
        }
        return view;
    }

    /**
     * branch_id 加 run 前缀（空前缀/空 id 保持原值——前缀缺席面兼容）。
     *
     * @param branchId 引擎裸分支 id
     * @param runPrefix 运行前缀（r&lt;n&gt;，可为空）
     * @return 带前缀形态（r&lt;n&gt;/b-&lt;m&gt;）或原值
     */
    static String qualify(final String branchId, final String runPrefix) {
        if (branchId == null || branchId.isEmpty() || runPrefix == null || runPrefix.isEmpty()) {
            return branchId == null ? "" : branchId;
        }
        return runPrefix + "/" + branchId;
    }

    /**
     * workflow_run 的工具出参（三参便利形态——runPrefix 缺席，branch_id 保持
     * 裸值；生产装配走四参形态带前缀）。
     *
     * @param workflowId 运行 id
     * @param result 蓝图结果
     * @param root 会话目录（null 时不落盘，长输出只截断）
     * @return status / workflow_id / final_output / steps[]（id、member、skipped、output、output_chars、output_file、
     *         branch_id）
     */
    public static Map<String, Object> workflowData(final String workflowId, final BlueprintResult result,
            final Path root) {
        return workflowData(workflowId, result, root, "");
    }

    /**
     * workflow_run 的工具出参（四参全量形态）：各步输出落盘到
     * {@code workflows/<workflowId>/}，回传开头与路径。
     *
     * @param workflowId 运行 id
     * @param result 蓝图结果
     * @param root 会话目录（null 时不落盘，长输出只截断）
     * @param runPrefix 本次运行的留痕前缀（r&lt;n&gt;——branch_id 对外形态 r&lt;n&gt;/b-&lt;m&gt; 的来源；
     *        空串时保持裸值，旧基线兼容）
     * @return status / workflow_id / final_output / steps[]（id、member、skipped、output、output_chars、output_file、
     *         branch_id）
     */
    public static Map<String, Object> workflowData(final String workflowId, final BlueprintResult result,
            final Path root, final String runPrefix) {
        String dir = "workflows/" + safeSegment(workflowId) + "/";
        List<Map<String, Object>> steps = new ArrayList<>();
        boolean isAnySaved = false;
        for (StepOutcome outcome : result.stepOutcomes()) {
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("id", outcome.stepId());
            step.put("member", outcome.memberId());
            step.put("skipped", outcome.skipped());
            step.putAll(view(outcome.output(), root, dir + safeSegment(outcome.stepId()) + "_output.md",
                    STEP_INLINE_CHARS, true));
            // subagent_transcript 的必填入参 branch_id 由此获得来源——带 run 前缀
            // （#457：与 subagent_transcript 出参/入参同形态 r<n>/b-<m>，防同会话
            // 多次运行的同名裸分支撞号静默错答；前缀空时保持裸值，旧基线兼容）
            step.put("branch_id", qualify(outcome.branchId(), runPrefix));
            isAnySaved |= step.containsKey("output_file");
            steps.add(step);
        }
        Map<String, Object> finalView = view(result.finalOutput(), root, dir + "final_output.md",
                FINAL_INLINE_CHARS, false);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("status", "completed");
        data.put("workflow_id", workflowId);
        data.put("final_output", finalView.get("output"));
        if (finalView.containsKey("output_file")) {
            data.put("final_output_file", finalView.get("output_file"));
        }
        data.put("steps", steps);
        if (isAnySaved) {
            data.put("files", "各步骤完整输出已保存在 " + dir + "（output_file），可用 read_file 读取，"
                    + "或用 push_content(filePath=路径) 直接推送给用户");
        }
        return data;
    }

    /**
     * 文件名安全段（字母、数字、- _ . 以外替换为 _）。
     *
     * @param raw 原始文本
     * @return 安全段（空时为 "_"）
     */
    public static String safeSegment(final String raw) {
        StringBuilder safe = new StringBuilder();
        String source = raw == null ? "" : raw;
        for (int i = 0; i < source.length(); i++) {
            char current = source.charAt(i);
            safe.append(Character.isLetterOrDigit(current) || current == '-' || current == '_' ? current : '_');
        }
        return safe.length() == 0 ? "_" : safe.toString();
    }

    private static Optional<String> save(final Path root, final String relativePath, final String content) {
        Path target = root.resolve(relativePath).normalize();
        if (!target.startsWith(root.normalize())) {
            return Optional.empty();
        }
        try {
            Files.createDirectories(target.getParent());
            Files.writeString(target, content, StandardCharsets.UTF_8);
            return Optional.of(relativePath);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }
}
