/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import com.openjiuwen.da.assembly.DaAssetException;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 提示词装配配置绑定（deepanalyze.prompt-assembly.*）。
 *
 * <p>各装配线开关独立、默认全部关闭；关闭态走 core 原生链路（逐字节红线）。</p>
 *
 * @since 0.1.1
 */
@ConfigurationProperties(prefix = "deepanalyze.prompt-assembly")
public class DaPromptAssemblyProperties {
    private final Compression compression = new Compression();
    private final SystemPrompt systemPrompt = new SystemPrompt();

    /**
     * 压缩装配线配置。
     *
     * @return 压缩线配置
     */
    public Compression getCompression() {
        return compression;
    }

    /**
     * 系统提示词装配线配置。
     *
     * @return 系统线配置
     */
    public SystemPrompt getSystemPrompt() {
        return systemPrompt;
    }

    /**
     * 压缩提示词装配线配置。
     *
     * @since 0.1.1
     */
    public static class Compression {
        private boolean isEnabled;
        private String template =
                "classpath:prompt-assets/templates/compression/default-compression-prompt.en.txt";
        private List<String> clauses = new ArrayList<>(List.of("compression-integrity"));

        /**
         * 装配线开关。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置装配线开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }

        /**
         * 模板源位置。
         *
         * @return 受控副本资源位置
         */
        public String getTemplate() {
            return template;
        }

        /**
         * 设置模板源位置。
         *
         * @param template 资源位置
         */
        public void setTemplate(String template) {
            this.template = template;
        }

        /**
         * 参与装配的条款名列表。
         *
         * @return 条款名列表
         */
        public List<String> getClauses() {
            return clauses;
        }

        /**
         * 设置条款名列表。
         *
         * @param clauses 条款名列表
         */
        public void setClauses(List<String> clauses) {
            this.clauses = clauses;
        }
    }

    /**
     * 系统提示词装配线配置。
     *
     * @since 0.1.1
     */
    public static class SystemPrompt {
        /** 反幻觉档位取值：按角色映射自动解析。 */
        public static final String TIER_AUTO = "auto";

        /** 反幻觉档位取值：不装配反幻觉条款。 */
        public static final String TIER_NONE = "none";

        private static final Set<String> VALID_TIERS = Set.of(TIER_AUTO, TIER_NONE, "basic", "standard", "strict");

        private boolean isEnabled;
        private List<String> clauses = new ArrayList<>();
        private String antiHallucinationTier = TIER_AUTO;
        private Map<String, String> tierMapping = new LinkedHashMap<>(Map.of(
                "general", "basic", "analysis", "standard", "research", "standard", "audit", "strict"));

        /**
         * 装配线开关。
         *
         * @return true 表示开启
         */
        public boolean isEnabled() {
            return isEnabled;
        }

        /**
         * 设置装配线开关。
         *
         * @param isEnabled 开关值
         */
        public void setEnabled(boolean isEnabled) {
            this.isEnabled = isEnabled;
        }

        /**
         * 参与装配的条款名列表（反幻觉条款经档位配置解析，不在此列）。
         *
         * @return 条款名列表
         */
        public List<String> getClauses() {
            return clauses;
        }

        /**
         * 设置条款名列表。
         *
         * @param clauses 条款名列表
         */
        public void setClauses(List<String> clauses) {
            this.clauses = clauses;
        }

        /**
         * 反幻觉档位：auto（按角色映射）/ basic / standard / strict / none。
         *
         * @return 档位配置值
         */
        public String getAntiHallucinationTier() {
            return antiHallucinationTier;
        }

        /**
         * 设置反幻觉档位。
         *
         * @param antiHallucinationTier 档位配置值
         */
        public void setAntiHallucinationTier(String antiHallucinationTier) {
            this.antiHallucinationTier = antiHallucinationTier;
        }

        /**
         * 角色到档位的默认映射（特性文档 §3.4：通用型→基础级、分析/研究型→标准级、核验/审计型→严格级）。
         *
         * @return 映射表
         */
        public Map<String, String> getTierMapping() {
            return tierMapping;
        }

        /**
         * 设置角色档位映射。
         *
         * @param tierMapping 映射表
         */
        public void setTierMapping(Map<String, String> tierMapping) {
            this.tierMapping = tierMapping;
        }

        /**
         * 解析指定角色应装配的反幻觉条款名。
         *
         * @param agentRole 角色（general/analysis/research/audit 等）
         * @return 条款名（anti-hallucination-&lt;tier&gt;），none 时返回空串
         */
        public String resolveAntiHallucinationClause(String agentRole) {
            String tier = antiHallucinationTier == null ? TIER_AUTO : antiHallucinationTier.trim();
            if (!VALID_TIERS.contains(tier)) {
                throw new DaAssetException("anti-hallucination-tier invalid: " + tier
                        + " (expected auto/basic/standard/strict/none)");
            }
            if (TIER_NONE.equals(tier)) {
                return "";
            }
            String resolved = TIER_AUTO.equals(tier)
                    ? tierMapping.getOrDefault(agentRole, "basic") : tier;
            return "anti-hallucination-" + resolved;
        }
    }
}
