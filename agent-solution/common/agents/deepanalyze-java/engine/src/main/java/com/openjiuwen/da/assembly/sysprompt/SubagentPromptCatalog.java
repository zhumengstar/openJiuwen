/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.sysprompt;

import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.asset.AssetYaml;
import com.openjiuwen.da.assembly.asset.ResourceText;

import org.springframework.core.io.ResourceLoader;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 子 Agent 提示词目录（FEAT-054 §3.5）：角色文本 + 共享段落按元数据声明的秩序拼装成品。
 *
 * <p>四条不变量：① 共享段落与主 Agent 同源一致——段落文本来自 segments/ 单份资产
 * （反幻觉条款来自 clauses/anti-hallucination-&lt;tier&gt;/），不按子 Agent 复制；
 * ② 共享段落在成品中只出现一次（相同文本去重）；③ 动态日期注入——成品中的
 * {@value DaSystemPromptAssembler#CURRENT_DATE_PLACEHOLDER} 由装配注入当日日期；
 * ④ 在场性判定——成品必须包含元数据声明的全部 presence-markers，缺一即失败。</p>
 *
 * <p>消费通道：工具团队 delegate_task / workflow_run 交付后由其按角色取用；
 * 本目录只承诺资产齐备与拼装正确。</p>
 *
 * @since 0.1.1
 */
public class SubagentPromptCatalog {
    /** 角色文本中的共享段落插槽。 */
    public static final String SHARED_SEGMENTS_SLOT = "{{shared_segments}}";

    private static final String SUBAGENT_INJECTION_TARGET = "subagent.system-prompt";
    private static final String NOT_APPLICABLE = "not-applicable";
    private static final Set<String> VALID_TIERS = Set.of("basic", "standard", "strict");
    private static final List<String> ROLES = List.of("explore", "compile", "verify", "coordinator");

    private final ResourceLoader resourceLoader;
    private final String assetsRoot;

    /**
     * 构造目录（默认资产根 classpath:prompt-assets）。
     *
     * @param resourceLoader 资源加载器
     */
    public SubagentPromptCatalog(ResourceLoader resourceLoader) {
        this(resourceLoader, "classpath:prompt-assets");
    }

    /**
     * 构造目录（显式资产根，供测试）。
     *
     * @param resourceLoader 资源加载器
     * @param assetsRoot 资产根位置
     */
    public SubagentPromptCatalog(ResourceLoader resourceLoader, String assetsRoot) {
        this.resourceLoader = resourceLoader;
        this.assetsRoot = assetsRoot;
    }

    /**
     * 已入列的子 Agent 角色。
     *
     * @return 角色列表
     */
    public List<String> roles() {
        return ROLES;
    }

    /**
     * 拼装指定角色的子 Agent 系统提示词成品。
     *
     * @param role 角色（explore/compile/verify/coordinator）
     * @param currentDate 注入日期
     * @return 成品提示词
     */
    public String assemble(String role, LocalDate currentDate) {
        if (!ROLES.contains(role)) {
            throw new DaAssetException("unknown subagent role: " + role);
        }
        String roleDir = assetsRoot + "/subagents/" + role;
        String roleText = ResourceText.read(resourceLoader, roleDir + "/prompt.zh.md");
        SubagentMeta meta = AssetYaml.parse(
                ResourceText.read(resourceLoader, roleDir + "/prompt.meta.yaml"), SubagentMeta.class, role);
        validateMeta(role, meta);
        String assembled = compose(roleText, resolveSegments(meta));
        assembled = assembled.replace(DaSystemPromptAssembler.CURRENT_DATE_PLACEHOLDER,
                currentDate.format(DateTimeFormatter.ISO_LOCAL_DATE));
        verifyPresenceMarkers(role, meta, assembled);
        return assembled + '\n';
    }

    private void validateMeta(String role, SubagentMeta meta) {
        requireNonBlank(role, "asset-version", meta.getAssetVersion());
        requireNonBlank(role, "enable-flag", meta.getEnableFlag());
        requireNonBlank(role, "anti-hallucination-tier", meta.getAntiHallucinationTier());
        if (!SUBAGENT_INJECTION_TARGET.equals(meta.getInjectionTarget())) {
            throw new DaAssetException("subagent injection-target mismatch role=" + role
                    + " declared=" + meta.getInjectionTarget());
        }
        if (!NOT_APPLICABLE.equals(meta.getBaseCoreTemplateVersion())) {
            throw new DaAssetException("subagent base-core-template-version must be not-applicable role=" + role);
        }
        if (!VALID_TIERS.contains(meta.getAntiHallucinationTier())) {
            throw new DaAssetException("anti-hallucination-tier invalid role=" + role
                    + " tier=" + meta.getAntiHallucinationTier());
        }
        if (meta.getSharedSegments().isEmpty()) {
            throw new DaAssetException("shared-segments empty role=" + role);
        }
        if (meta.getPresenceMarkers().isEmpty()) {
            throw new DaAssetException("presence-markers empty role=" + role);
        }
    }

    private List<String> resolveSegments(SubagentMeta meta) {
        List<String> segments = new ArrayList<>();
        for (String segment : meta.getSharedSegments()) {
            segments.add(readSegment(segment, meta.getAntiHallucinationTier()));
        }
        return segments;
    }

    private String readSegment(String segment, String tier) {
        if ("anti-hallucination".equals(segment)) {
            return ResourceText.read(resourceLoader,
                    assetsRoot + "/clauses/anti-hallucination-" + tier + "/clause.zh.md");
        }
        return ResourceText.read(resourceLoader, assetsRoot + "/segments/" + segment + ".zh.md");
    }

    private String compose(String roleText, List<String> segments) {
        if (!roleText.contains(SHARED_SEGMENTS_SLOT)) {
            throw new DaAssetException("shared segments slot missing in subagent role text");
        }
        Set<String> distinct = new LinkedHashSet<>();
        for (String segment : segments) {
            String trimmed = segment.trim();
            if (!trimmed.isEmpty()) {
                distinct.add(trimmed);
            }
        }
        String joined = String.join("\n\n", distinct);
        return roleText.trim().replace(SHARED_SEGMENTS_SLOT, joined);
    }

    private void verifyPresenceMarkers(String role, SubagentMeta meta, String assembled) {
        for (String marker : meta.getPresenceMarkers()) {
            if (!assembled.contains(marker)) {
                throw new DaAssetException("presence marker missing role=" + role + " marker=" + marker);
            }
        }
    }

    private void requireNonBlank(String role, String field, String value) {
        if (value == null || value.isBlank()) {
            throw new DaAssetException("subagent metadata field missing role=" + role + " field=" + field);
        }
    }
}
