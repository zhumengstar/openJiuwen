/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.skills.Skill;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubErrorCategory;
import com.openjiuwen.service.spec.ext.skillhub.SkillHubException;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;
import com.openjiuwen.harness.tools.ToolOutput;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 技能中心工具族——对远程技能库的检索与安装。
 *
 * <p>检索面向远程库（技能中心）；安装把远程技能落到本地技能目录并热注册，
 * 响应同时携带远程 id 与本地名——两套身份在安装点显式交接，调用方凭本地名
 * 即可调用。</p>
 *
 * <p>访问面缺席（未接线或不可达）时两件都以可区分文案降级，指向本地检索
 * 工具；网络类失败带排查提示。</p>
 *
 * @since 0.1.3
 */
public final class DaSkillHubTools {
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(DaSkillHubTools.class);

    private static final String DEGRADE_ERROR = "Skill Hub access unavailable - skill hub not configured "
            + "on this deployment (SKILLHUB_ENDPOINT / skillhub runtime-access disabled), hub tools are degraded; "
            + "use skill_search to search local skills instead";

    private static final String NETWORK_HINT =
            " (check network connectivity; the hub may be temporarily unavailable)";

    private DaSkillHubTools() {
    }

    /**
     * 按失败类别给排查提示（类别来自 {@link SkillHubException}；未分类的按网络问题提示）。
     *
     * @param ex 访问面抛出的异常
     * @return 附在错误文案后的提示
     */
    private static String failureHint(final RuntimeException ex) {
        if (!(ex instanceof SkillHubException hubEx)) {
            return NETWORK_HINT;
        }
        return switch (hubEx.category()) {
            case AUTH_FAILED, ACCESS_DENIED ->
                    " (the hub rejected the request - check SKILLHUB_TOKEN / SKILLHUB_AUTH_TYPE)";
            case NOT_FOUND -> " (no such skill on the hub - pass the skillId returned by skill_hub_search)";
            case DOWNLOAD_FAILED, CHECKSUM_MISMATCH ->
                    " (the skill package failed to download or verify - retry later or pick another skill)";
            default -> NETWORK_HINT;
        };
    }

    private static boolean isNotFound(final RuntimeException ex) {
        return ex instanceof SkillHubException hubEx && hubEx.category() == SkillHubErrorCategory.NOT_FOUND;
    }

    /**
     * 检索远程技能库。
     */
    public static final class SkillHubSearchTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_hub_search";

        /** 结果条数缺省值。 */
        private static final int DEFAULT_LIMIT = 10;

        private final SkillHubRuntimeProvider hub;

        /**
         * 构造工具。
         *
         * @param hub 技能中心访问面（可为 null——缺席时降级报错）
         */
        public SkillHubSearchTool(final SkillHubRuntimeProvider hub) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Search the remote skill hub for published skills. "
                            + "Returns skill id, name and summary per hit; install with "
                            + "skill_hub_install using the skill id.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "query", Map.of("type", "string",
                                            "description", "Search keywords (skill name or capability)"),
                                    "limit", Map.of("type", "integer",
                                            "description", "Max results to return (default 10)")),
                            "required", List.of("query")))
                    .build());
            this.hub = hub;
        }

        /**
         * 执行检索：按关键词查远程库，条数上限缺省 10。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=total/skills/hint）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String query = ToolArgs.str(args.get("query"));
            if (query.isBlank()) {
                return ToolOutput.builder().success(false).error("query is required").build();
            }
            if (hub == null) {
                return ToolOutput.builder().success(false).error(DEGRADE_ERROR).build();
            }
            int limit = args.get("limit") instanceof Number n && n.intValue() > 0
                    ? n.intValue() : DEFAULT_LIMIT;
            try {
                List<Map<String, Object>> skills = hub.search(query).stream()
                        .limit(limit)
                        .map(skill -> Map.<String, Object>of(
                                "skillId", skill.assetId(),
                                "name", skill.name(),
                                "version", skill.latestVersion(),
                                "summary", skill.description()))
                        .toList();
                return ToolOutput.builder().success(true)
                        .data(Map.of("total", skills.size(), "skills", skills,
                                "hint", skills.isEmpty()
                                        ? "No skills found. Try different keywords."
                                        : "Use skill_hub_install with the skill id."))
                        .build();
            } catch (IllegalStateException | IllegalArgumentException ex) {
                LOGGER.warn("skill_hub_search failed query={} cause={}: {}", query, ex.getClass().getSimpleName(),
                        ex.getMessage());
                return ToolOutput.builder().success(false)
                        .error("Skill Hub search failed: " + ex.getMessage() + failureHint(ex))
                        .build();
            }
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    /**
     * 安装远程技能到本地。
     */
    public static final class SkillHubInstallTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "skill_hub_install";

        private final SkillHubRuntimeProvider hub;

        private final SkillManager manager;

        private final java.nio.file.Path skillsRoot;

        private final com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore;

        private final com.openjiuwen.da.skill.DaSkillMaterializer materializer;

        /**
         * 构造工具。
         *
         * @param hub 技能中心访问面（可为 null——缺席时降级报错）
         * @param manager 本地技能注册表（安装后热注册）
         * @param skillsRoot 本地技能目录（安装落盘锚——资产落此，可经 skill_delete 删盘）
         * @param skillStore agent_skills 仓储（FEAT-069 Hub 安装直写；可 null）
         * @param materializer 技能物化器（Hub 装载登记受管标记；可 null）
         */
        public SkillHubInstallTool(final SkillHubRuntimeProvider hub, final SkillManager manager,
                final java.nio.file.Path skillsRoot,
                com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
                com.openjiuwen.da.skill.DaSkillMaterializer materializer) {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Download and install a skill from the remote skill hub into the local "
                            + "skill directory, then hot-register it. Installing over an existing local "
                            + "skill is rejected - delete it first. The response carries both the remote "
                            + "skill id and the local skill name - invoke the skill by its local name.")
                    .inputParams(Map.of("type", "object",
                            "properties", Map.of(
                                    "skillId", Map.of("type", "string",
                                            "description", "Skill id from skill_hub_search results (alias: slug); "
                                                    + "a skill name is accepted when exactly one hub skill has it")),
                            "required", List.of("skillId")))
                    .build());
            this.hub = hub;
            this.skillStore = skillStore;
            this.materializer = materializer;
            this.manager = manager;
            this.skillsRoot = skillsRoot;
        }

        /**
         * 执行安装：下载 → 落本地技能目录（资产单一物理锚）→ 冲突检查 → 热注册。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return ToolOutput 信封（data=skillId/localName/path/registered）
         */
        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            String skillId = ToolArgs.str(args.get("skillId"));
            if (skillId.isBlank()) {
                skillId = ToolArgs.str(args.get("slug"));
            }
            if (skillId.isBlank()) {
                return ToolOutput.builder().success(false).error("skillId is required").build();
            }
            if (hub == null) {
                return ToolOutput.builder().success(false).error(DEGRADE_ERROR).build();
            }
            Landing landing = fetch(skillId);
            if (landing.failure() != null) {
                return landing.failure();
            }
            Path landed = landing.path();
            if (landed == null || landed.toString().isBlank()) {
                return ToolOutput.builder().success(false)
                        .error("Skill Hub install failed: empty landing path for " + skillId).build();
            }
            String dirName = landed.getFileName().toString();
            if (!dirName.matches("[a-zA-Z0-9._-]+") || ".".equals(dirName) || "..".equals(dirName)) {
                return ToolOutput.builder().success(false)
                        .error("invalid skill directory name from hub: " + dirName).build();
            }
            return landAndRegister(landing, skillId, dirName);
        }

        /**
         * 下载一个技能。技能中心按资产 id 下载，模型常把技能名当 id 传（检索结果里两者都有）：
         * id 查不到时按名检索，恰好一个同名技能就改用它的 id 再下；同名多个时报出候选 id 让模型选。
         *
         * @param skillId 调用方给的技能 id（或技能名）
         * @return 下载结果（失败时 failure 非 null）
         */
        private Landing fetch(final String skillId) {
            try {
                return new Landing(skillId, hub.download(skillId), null);
            } catch (IllegalStateException | IllegalArgumentException ex) {
                if (!isNotFound(ex)) {
                    return Landing.failed(installFailure(ex));
                }
                List<String> sameName = idsByName(skillId);
                if (sameName.size() > 1) {
                    return Landing.failed(ToolArgs.fail("several hub skills are named " + skillId + " " + sameName
                            + " - call skill_hub_install again with one of these skillIds"));
                }
                if (sameName.isEmpty()) {
                    return Landing.failed(installFailure(ex));
                }
                try {
                    return new Landing(sameName.get(0), hub.download(sameName.get(0)), null);
                } catch (IllegalStateException | IllegalArgumentException retry) {
                    return Landing.failed(installFailure(retry));
                }
            }
        }

        private List<String> idsByName(final String name) {
            try {
                return hub.search(name).stream()
                        .filter(hit -> name.equalsIgnoreCase(hit.name()) && !name.equals(hit.assetId()))
                        .map(com.openjiuwen.service.spec.ext.skillhub.dto.SkillHubSearchResult::assetId)
                        .distinct()
                        .toList();
            } catch (IllegalStateException | IllegalArgumentException ex) {
                return List.of();
            }
        }

        private static ToolOutput installFailure(final RuntimeException ex) {
            // 原因落日志（异常类型 + 访问面给的原因；访问面的原因不含令牌和预签名查询串）
            LOGGER.warn("skill_hub_install failed cause={}: {}", ex.getClass().getSimpleName(), ex.getMessage());
            return ToolArgs.fail("Skill Hub install failed: " + ex.getMessage() + failureHint(ex));
        }

        private ToolOutput landAndRegister(final Landing landing, final String requestedId, final String dirName) {
            String skillId = landing.skillId();
            Path landed = landing.path();
            Path target = skillsRoot.resolve(dirName).normalize();
            if (!target.startsWith(skillsRoot.toAbsolutePath().normalize())) {
                return ToolOutput.builder().success(false)
                        .error("path outside the skills root is not allowed").build();
            }
            if (manager.getAll().stream().anyMatch(skill -> matchesDirectory(skill, target))
                    || java.nio.file.Files.exists(target)) {
                return ToolOutput.builder().success(false)
                        .error("local skill already installed at " + target
                                + " - delete it with skill_delete first if reinstall is intended").build();
            }
            try {
                copyTree(landed, target);
                manager.register(target);
            } catch (java.io.IOException | RuntimeException ex) {
                return ToolOutput.builder().success(false)
                        .error("install failed for " + skillId + ": " + ex.getMessage()).build();
            }
            java.util.Optional<Skill> registered = manager.getAll().stream()
                    .filter(skill -> matchesDirectory(skill, target))
                    .findFirst();
            String localName = registered.map(Skill::getName).orElse(target.getFileName().toString());
            upsertHubInstallRow(localName, registered.map(Skill::getDescription).orElse(""));
            if (materializer != null) {
                materializer.registerHubInstall(target, localName);
            }
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("skillId", skillId);
            if (!skillId.equals(requestedId)) {
                data.put("resolvedFromName", requestedId);
            }
            data.put("localName", localName);
            data.put("path", target.toString());
            data.put("registered", true);
            return ToolOutput.builder().success(true).data(data).build();
        }

        private void upsertHubInstallRow(final String localName, final String description) {
            // FEAT-069 §3.5：Hub 运行期安装直写 agent_skills（source=hub，
            // (name,source) 冲突覆盖）；缺席（数据面未启用）静默跳过——
            // 物化目录已落盘，物化即生效不受影响。描述取 SKILL.md 头部（前端技能列表展示用）
            if (skillStore == null) {
                return;
            }
            try {
                skillStore.upsertOnHubInstall(localName, description == null ? "" : description, "",
                        com.openjiuwen.da.toolcontext.DaTenantResolver.currentTenant());
            } catch (org.springframework.dao.DataAccessException ex) {
                org.slf4j.LoggerFactory.getLogger(SkillHubInstallTool.class)
                        .warn("agent_skills upsert on hub install failed: {}", ex.getMessage());
            }
        }

        /**
         * 流式分发（单发委托 invoke）。
         *
         * @param args 位置参数
         * @param kwargs 关键字参数
         * @return 单元素迭代器
         */
        @Override
        public java.util.Iterator<Object> stream(final Map<String, Object> args,
                final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }

        private static boolean matchesDirectory(final Skill skill, final Path dir) {
            Path directory = skill.getDirectory();
            return directory != null && directory.normalize().equals(dir.normalize());
        }

        /**
         * 下载结果：实际下载用的 id、落地目录；失败时只带 failure。
         *
         * @param skillId 实际下载用的技能 id
         * @param path 下载并校验后的目录
         * @param failure 失败信封（成功时 null）
         */
        private record Landing(String skillId, Path path, ToolOutput failure) {
            static Landing failed(final ToolOutput failure) {
                return new Landing(null, null, failure);
            }
        }

        private static void copyTree(final Path source, final Path target) throws java.io.IOException {
            try (var paths = java.nio.file.Files.walk(source)) {
                for (Path entry : paths.toList()) {
                    Path dest = target.resolve(source.relativize(entry).toString());
                    java.nio.file.Files.createDirectories(dest.getParent());
                    java.nio.file.Files.copy(entry, dest);
                }
            }
        }
    }
}
