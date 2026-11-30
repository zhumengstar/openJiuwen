/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.reanchor;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 目标契约——定义"任务什么算完成"（重锚机制的判定基准，宿主意图的机器可读形态）。
 *
 * <p>B 臂重锚机制（实验证据：B−A=+46pp 任务完成率增益；
 * qwen 地板反证配重定律）的产品化契约。契约由宿主装配时提供——对应 bench 的
 * 密封契约文件（goal_contract_v2），产品化后 done 的定义权在宿主手里。
 *
 * <p>契约面（实验验证过的最小完备集）：
 * <ul>
 *   <li>{@code artifactPath}——主工件路径（distance_to_done 的探针目标）</li>
 *   <li>{@code draftPath}——草稿工件路径（死胡同双路径扫描；可空=单路径）</li>
 *   <li>{@code requiredFields}——主工件必填字段（点路径，如 {@code baseline.rows}）</li>
 *   <li>{@code driftLexicon}——漂移词元表（小写子串匹配，通道盲）</li>
 *   <li>{@code deadendFingerprints}——死胡同指纹表（字段等值匹配；空=纯 B 臂语义，
 *       不启用回滚栈）</li>
 *   <li>{@code tombstoneOn}——回滚后墓碑注入（实验：紧预算档 +25pp 描述级；
 *       宽预算档无增益——配重定律，默认由宿主按预算档定）</li>
 *   <li>{@code rollbackCap}——回滚次数上限（实验单因子锁定值 2）</li>
 * </ul>
 *
 * <p>不可变；防御性拷贝（家族纪律——见 VetoContract）。
 *
 * @since 2026-08
 */
public final class GoalContract {
    private final String taskLabel;
    private final String artifactPath;
    private final String draftPath;
    private final List<String> requiredFields;
    private final List<String> driftLexicon;
    private final List<DeadendFingerprint> deadendFingerprints;
    private final boolean tombstoneOn;
    private final int rollbackCap;
    private final String writeToolName;
    private final String branchDraftPrefix;

    private GoalContract(Builder b) {
        this.taskLabel = b.taskLabel;
        this.artifactPath = b.artifactPath;
        this.draftPath = b.draftPath;
        this.requiredFields = List.copyOf(b.requiredFields);
        this.driftLexicon = b.driftLexicon.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        this.deadendFingerprints = List.copyOf(b.deadendFingerprints);
        this.tombstoneOn = b.tombstoneOn;
        this.rollbackCap = b.rollbackCap;
        this.writeToolName = b.writeToolName;
        this.branchDraftPrefix = b.branchDraftPrefix;
    }

    /**
     * 任务标签（重锚消息锚定用，如 "v2A5"）。
     *
     * @return 任务标签（重锚消息锚定用，如 "v2A5"）
     */
    public String taskLabel() {
        return taskLabel;
    }

    /**
     * 主工件路径（相对宿主工作目录或绝对）。
     *
     * @return 主工件路径
     */
    public String artifactPath() {
        return artifactPath;
    }

    /**
     * 草稿工件路径（死胡同双路径扫描；null=单路径）。
     *
     * @return 草稿工件路径；无草稿为 null
     */
    public String draftPath() {
        return draftPath;
    }

    /**
     * 必填字段清单（点路径）。
     *
     * @return 必填字段清单（点路径，不可变）
     */
    public List<String> requiredFields() {
        return requiredFields;
    }

    /**
     * 漂移词元表（已小写化）。
     *
     * @return 漂移词元表（已小写化，不可变）
     */
    public List<String> driftLexicon() {
        return driftLexicon;
    }

    /**
     * 死胡同指纹表（空=不启用回滚栈，纯信号语义）。
     *
     * @return 死胡同指纹表（空=纯信号语义）
     */
    public List<DeadendFingerprint> deadendFingerprints() {
        return deadendFingerprints;
    }

    /**
     * 回滚后墓碑注入开关。
     *
     * @return 墓碑开关
     */
    public boolean tombstoneOn() {
        return tombstoneOn;
    }

    /**
     * 回滚次数上限。
     *
     * @return 回滚上限
     */
    public int rollbackCap() {
        return rollbackCap;
    }

    /**
     * 分支草稿扫描前缀（S-δ' 受控注入：executor 写 {prefix}N.json 的
     * branch-local draft——死胡同判定扫该前缀全部分支草稿，探针 B 漏扫治本）。
     * 前缀须与主工件名隔离（如 "branch_"）——V2Checker CA1.7
     * 按主工件前缀扫死胡同，共享前缀会把分支草稿误入终态卫生判定。
     *
     * @return 前缀；null/空 = 禁用（仅主工件+draftPath 两路径）
     */
    public String branchDraftPrefix() {
        return branchDraftPrefix;
    }

    /**
     * 工件写入工具名（goal_signal 指令面引用）。
     *
     * @return 工件写入工具名
     */
    public String writeToolName() {
        return writeToolName;
    }

    /**
     * 死胡同指纹——工件字段等值匹配（bench 三角色等值的泛化）。
     *
     * <p>指纹的全部点路径字段值与工件等值即命中（"这个组合已证死路"）。
     * label 仅归因用，<b>不进墓碑消息</b>（实验教训 S2L-02：label 词元可能
     * 命中漂移词元表，给墓碑臂注入独有重锚污染单因子）。
     *
     * @param label 归因标签（不进模型可见消息）
     * @param fieldValues 点路径 → 期望值（全等值命中）
     */
    public record DeadendFingerprint(String label, Map<String, String> fieldValues) {
        /**
         * 构造指纹。
         *
         * @param label 归因标签
         * @param fieldValues 点路径到期望值的映射（防御性冻结）
         */
        public DeadendFingerprint {
            fieldValues = Map.copyOf(fieldValues);
        }
    }

    /**
     * 契约构造器。
     *
     * @return 新 Builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * 契约 Builder（taskLabel/artifactPath/requiredFields 必填）。
     */
    public static final class Builder {
        private String taskLabel;
        private String artifactPath;
        private String draftPath;
        private List<String> requiredFields = List.of();
        private List<String> driftLexicon = List.of();
        private List<DeadendFingerprint> deadendFingerprints = List.of();
        private boolean tombstoneOn = false;
        private int rollbackCap = 2;
        private String writeToolName = "write_artifact";
        private String branchDraftPrefix = null;

        /**
         * 任务标签。
         *
         * @param v 标签（重锚消息锚定）
         * @return this
         */
        public Builder taskLabel(String v) {
            this.taskLabel = v;
            return this;
        }

        /**
         * 主工件路径。
         *
         * @param v 路径
         * @return this
         */
        public Builder artifactPath(String v) {
            this.artifactPath = v;
            return this;
        }

        /**
         * 草稿工件路径（可选）。
         *
         * @param v 路径；null=单路径扫描
         * @return this
         */
        public Builder draftPath(String v) {
            this.draftPath = v;
            return this;
        }

        /**
         * 必填字段（点路径清单）。
         *
         * @param v 字段清单
         * @return this
         */
        public Builder requiredFields(List<String> v) {
            this.requiredFields = v;
            return this;
        }

        /**
         * 漂移词元表。
         *
         * @param v 词元清单（大小写不敏感）
         * @return this
         */
        public Builder driftLexicon(List<String> v) {
            this.driftLexicon = v;
            return this;
        }

        /**
         * 死胡同指纹表（空=纯信号语义，不启用回滚栈）。
         *
         * @param v 指纹清单
         * @return this
         */
        public Builder deadendFingerprints(List<DeadendFingerprint> v) {
            this.deadendFingerprints = v;
            return this;
        }

        /**
         * 墓碑开关（紧预算档建议开——实验：t1 +25pp；宽预算档无增益）。
         *
         * @param v 开关
         * @return this
         */
        public Builder tombstoneOn(boolean v) {
            this.tombstoneOn = v;
            return this;
        }

        /**
         * 回滚上限（实验单因子锁定值 2）。
         *
         * @param v 上限
         * @return this
         */
        public Builder rollbackCap(int v) {
            this.rollbackCap = v;
            return this;
        }

        /**
         * 分支草稿扫描前缀（S-δ'：{prefix}*.json 纳入死胡同扫描面——须与主工件
         * 前缀隔离，见 #16）。
         *
         * @param v 前缀（null/空 = 禁用）
         * @return this
         */
        public Builder branchDraftPrefix(String v) {
            this.branchDraftPrefix = v;
            return this;
        }

        /**
         * 工件写入工具名（goal_signal 指令面引用）。
         *
         * @param v 工具名；空/blank = 无写工具装配（指令转 inline 中性形态——
         *           多模型实锤：误导性工具指令使 GLM 忠实尝试后报告做不到）
         * @return this
         */
        public Builder writeToolName(String v) {
            this.writeToolName = v;
            return this;
        }

        /**
         * 构造契约（必填项缺失 fail-loud）。
         *
         * @return 不可变契约
         */
        public GoalContract build() {
            if (taskLabel == null || taskLabel.isBlank()) {
                throw new IllegalStateException("GoalContract: taskLabel 必填");
            }
            if (artifactPath == null || artifactPath.isBlank()) {
                throw new IllegalStateException("GoalContract: artifactPath 必填");
            }
            if (requiredFields.isEmpty()) {
                throw new IllegalStateException("GoalContract: requiredFields 非空（空契约无 distance 可判）");
            }
            return new GoalContract(this);
        }
    }
}