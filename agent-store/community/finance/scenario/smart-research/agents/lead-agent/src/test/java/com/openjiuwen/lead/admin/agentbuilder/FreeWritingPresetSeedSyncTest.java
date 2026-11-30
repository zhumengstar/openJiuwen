/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.mvp.model.AgentDefinition;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 自由写作预置种子文件一致性锁（防「两份拷贝漂移」）：
 * <ul>
 *   <li>{@code agents/lead-agent/seed/free-report-agent-def.json} 必须与
 *       {@code tools/deploy/delivery-lite/seed/free-report-agent-def.json}（delivery-lite 交付包内置种子）JSON 等值；</li>
 *   <li>{@code agents/lead-agent/seed/skills/} 下种子技能包（consulting-analysis / consulting-quality）
 *       必须与 {@code tools/deploy/seed/skills/zips/} 同名件（deploy-docker.sh 首装种子源）字节一致；</li>
 *   <li>种子 def 复核 §F 装配硬门①②③（phases 非空 / traceability 含 web_link / skills 非空、
 *       commonSkills ⊇ skills 且绑定通用质检 consulting-quality——#35 纯协调层技能不进 skills），
 *       并守住「动态源」约定——mcp/kb 必须为空数组（86a090893
 *       「系统有啥用啥，def 不写死」），防止把灰度现役 def（带 127.0.0.1 URL / 环境知识库）拷进种子。</li>
 * </ul>
 * 路径基于模块 basedir（surefire 工作目录）相对定位，monorepo 全量检出下恒有效。
 */
class FreeWritingPresetSeedSyncTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path BASE = Path.of(System.getProperty("user.dir"));

    private static final Path SEED_DEF = BASE.resolve("seed/free-report-agent-def.json");
    private static final Path DEPLOY_DEF =
            BASE.resolve("../../tools/deploy/delivery-lite/seed/free-report-agent-def.json");

    /** 种子技能包清单（def skills/commonSkills 声明的全部技能——新增种子技能须两处同步入列） */
    private static final List<String> SEED_SKILL_ZIPS = List.of("consulting-analysis.zip", "consulting-quality.zip");

    @Test
    void seedDefEqualsDeploySeedJson() throws Exception {
        assertTrue(Files.exists(SEED_DEF), "缺种子文件: " + SEED_DEF);
        assertTrue(Files.exists(DEPLOY_DEF), "缺 deploy 种子源: " + DEPLOY_DEF);
        JsonNode seed = MAPPER.readTree(Files.readString(SEED_DEF));
        JsonNode deploy = MAPPER.readTree(Files.readString(DEPLOY_DEF));
        assertEquals(deploy, seed, "seed def 与 tools/deploy/delivery-lite/seed/ 漂移——改 def 请两处同步（本测试即防忘）");
    }

    @Test
    void seedZipBytesMatchDeploySeedSource() throws Exception {
        for (String name : SEED_SKILL_ZIPS) {
            Path seedZip = BASE.resolve("seed/skills").resolve(name);
            Path deployZip = BASE.resolve("../../tools/deploy/seed/skills/zips").resolve(name);
            assertTrue(Files.exists(seedZip), "缺种子 zip: " + seedZip);
            assertTrue(Files.exists(deployZip), "缺 deploy 种子源: " + deployZip);
            assertArrayEquals(Files.readAllBytes(deployZip), Files.readAllBytes(seedZip),
                name + " 在 seed 与 tools/deploy/seed/skills/zips/ 漂移——技能包更新须两处同步");
        }
    }

    @Test
    void seedDefMeetsAssemblyHardGatesAndDynamicSourceConvention() throws Exception {
        String json = Files.readString(SEED_DEF);
        AgentDefinition def = AgentDefinition.fromJson(json);

        // 身份：自由写作本体
        assertEquals("free_report_v1", def.getAgentId());
        assertTrue(def.isFreeWriting(), "种子 def 丢失 freeWriting 标志");

        JsonNode root = MAPPER.readTree(json);
        // §F① workflow.phases 非空（LeadDeepAgentRunner 无豁免抛异常；空=直跑整图，自由写作工具面不注册）
        JsonNode phases = root.path("workflow").path("phases");
        assertTrue(phases.isArray() && !phases.isEmpty(), "种子 def workflow.phases 为空");

        // §F② traceability 必含 web_link（否则前端摘掉溯源页签+角标渲染失效，静默）
        List<String> trace = new ArrayList<>();
        root.path("capabilities").path("traceability").forEach(n -> trace.add(n.asText()));
        assertTrue(trace.contains("web_link"), "种子 def traceability 缺 web_link");

        // §F③ skills 非空、commonSkills ⊇ skills 且可含纯协调层技能（#35 后语义，AgentBuilderService
        // 运行时 allowed=skills∪commonSkills=下载白名单；common 集=common/ 子目录分流给 DeepAgent 协调层
        // SkillUseRail，平铺集给 SkillLoader 转章节模板——consulting-quality 纯协调层质检技能只进
        // commonSkills，进 skills 会被误转章节模板）
        List<String> skills = new ArrayList<>();
        root.path("skills").forEach(n -> skills.add(n.asText()));
        List<String> common = new ArrayList<>();
        root.path("commonSkills").forEach(n -> common.add(n.asText()));
        assertFalse(skills.isEmpty(), "种子 def skills 为空");
        assertTrue(common.containsAll(skills), "commonSkills 须覆盖全部章节 skill（缺项=协调层拿不到该技能）");
        assertTrue(common.contains("consulting-quality"), "通用质检 skill 须绑定 commonSkills（#35 协调层质检）");
        assertFalse(skills.contains("consulting-quality"), "consulting-quality 纯协调层技能不得进 skills（防 SkillLoader 误转章节模板）");
        assertTrue(skills.contains("consulting-analysis"), "依赖技能须为 consulting-analysis");

        // 动态源约定：mcp/kb 不写死环境（灰度现役 def 的 127.0.0.1 URL / 环境知识库禁止入种子）
        assertTrue(root.path("mcp").isArray() && root.path("mcp").isEmpty(),
            "种子 def mcp 须为空数组（运行时按注册中心动态解析）");
        assertTrue(root.path("kb").isArray() && root.path("kb").isEmpty(),
            "种子 def kb 须为空数组（环境各自勾选知识库）");
    }
}
