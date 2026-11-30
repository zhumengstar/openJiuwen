/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import java.util.List;

/**
 * 子 Agent 提示词资产元数据（prompt.meta.yaml 绑定，kebab-case 键名）。
 *
 * @since 0.1.1
 */
public class SubagentMeta {
    private String assetVersion;
    private String injectionTarget;
    private String enableFlag;
    private String baseCoreTemplateVersion;
    private String antiHallucinationTier;
    private List<String> sharedSegments = List.of();
    private String strength;
    private List<ToolReference> toolReferences = List.of();
    private List<String> presenceMarkers = List.of();
    private String dualEcologyReviewed;

    /**
     * 工具引用声明（缺失处置：prune=装配面裁剪 / exempt=豁免）。
     *
     * @since 0.1.1
     */
    public static class ToolReference {
        private String tool;
        private String onMissing;

        /**
         * 工具名。
         *
         * @return 工具名
         */
        public String getTool() {
            return tool;
        }

        /**
         * 设置工具名。
         *
         * @param tool 工具名
         */
        public void setTool(String tool) {
            this.tool = tool;
        }

        /**
         * 缺失处置。
         *
         * @return prune / exempt
         */
        public String getOnMissing() {
            return onMissing;
        }

        /**
         * 设置缺失处置。
         *
         * @param onMissing prune / exempt
         */
        public void setOnMissing(String onMissing) {
            this.onMissing = onMissing;
        }
    }

    /**
     * 资产版本标识。
     *
     * @return 版本
     */
    public String getAssetVersion() {
        return assetVersion;
    }

    /**
     * 设置资产版本。
     *
     * @param assetVersion 版本
     */
    public void setAssetVersion(String assetVersion) {
        this.assetVersion = assetVersion;
    }

    /**
     * 注入位置声明。
     *
     * @return 注入位置
     */
    public String getInjectionTarget() {
        return injectionTarget;
    }

    /**
     * 设置注入位置。
     *
     * @param injectionTarget 注入位置
     */
    public void setInjectionTarget(String injectionTarget) {
        this.injectionTarget = injectionTarget;
    }

    /**
     * 启用开关键。
     *
     * @return 开关键
     */
    public String getEnableFlag() {
        return enableFlag;
    }

    /**
     * 设置启用开关键。
     *
     * @param enableFlag 开关键
     */
    public void setEnableFlag(String enableFlag) {
        this.enableFlag = enableFlag;
    }

    /**
     * core 模板版本声明（子 Agent 资产恒 not-applicable）。
     *
     * @return 版本声明
     */
    public String getBaseCoreTemplateVersion() {
        return baseCoreTemplateVersion;
    }

    /**
     * 设置 core 模板版本声明。
     *
     * @param baseCoreTemplateVersion 版本声明
     */
    public void setBaseCoreTemplateVersion(String baseCoreTemplateVersion) {
        this.baseCoreTemplateVersion = baseCoreTemplateVersion;
    }

    /**
     * 反幻觉档位（basic/standard/strict）。
     *
     * @return 档位
     */
    public String getAntiHallucinationTier() {
        return antiHallucinationTier;
    }

    /**
     * 设置反幻觉档位。
     *
     * @param antiHallucinationTier 档位
     */
    public void setAntiHallucinationTier(String antiHallucinationTier) {
        this.antiHallucinationTier = antiHallucinationTier;
    }

    /**
     * 共享段落组装秩序（声明即固定）。
     *
     * @return 段落名有序列表
     */
    public List<String> getSharedSegments() {
        return sharedSegments;
    }

    /**
     * 设置共享段落秩序。
     *
     * @param sharedSegments 段落名有序列表
     */
    public void setSharedSegments(List<String> sharedSegments) {
        this.sharedSegments = sharedSegments;
    }

    /**
     * 指令强度。
     *
     * @return hard / advisory
     */
    public String getStrength() {
        return strength;
    }

    /**
     * 设置指令强度。
     *
     * @param strength hard / advisory
     */
    public void setStrength(String strength) {
        this.strength = strength;
    }

    /**
     * 工具引用声明清单。
     *
     * @return 引用清单
     */
    public List<ToolReference> getToolReferences() {
        return toolReferences;
    }

    /**
     * 设置工具引用声明。
     *
     * @param toolReferences 引用清单
     */
    public void setToolReferences(List<ToolReference> toolReferences) {
        this.toolReferences = toolReferences;
    }

    /**
     * 在场性判定关键词清单。
     *
     * @return 关键词清单
     */
    public List<String> getPresenceMarkers() {
        return presenceMarkers;
    }

    /**
     * 设置在场性关键词。
     *
     * @param presenceMarkers 关键词清单
     */
    public void setPresenceMarkers(List<String> presenceMarkers) {
        this.presenceMarkers = presenceMarkers;
    }

    /**
     * 双生态表述校验结论。
     *
     * @return 结论
     */
    public String getDualEcologyReviewed() {
        return dualEcologyReviewed;
    }

    /**
     * 设置双生态校验结论。
     *
     * @param dualEcologyReviewed 结论
     */
    public void setDualEcologyReviewed(String dualEcologyReviewed) {
        this.dualEcologyReviewed = dualEcologyReviewed;
    }
}
