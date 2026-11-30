/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.openjiuwen.gateway.config.ModelConfigRepository;
import com.openjiuwen.lead.admin.crypto.AesUtil;
import com.openjiuwen.lead.admin.knowledge.KnowledgeBaseRegistry;
import com.openjiuwen.lead.mcp.McpServiceRegistry;
import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.skill.SkillRepository;
import com.openjiuwen.mvp.model.AgentDefinition;
import io.minio.MinioClient;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 自由写作智能体的唯一性 / 不可删护栏（2026-10-09 用户定：
 * 「自由写作智能体，全局唯一，不允许创建新的自由写作，还有就是，不允许删除」）。
 *
 * <p><b>为什么必须有后端护栏</b>：前端能藏按钮、能禁按钮，但端点直接可打。而且「删除」在
 * 这个智能体上没有恢复路径 —— 创建页不提供「新建自由写作」（新建的 agent 拿不到
 * {@code freeWriting} 标志），删了只能裸 SQL 再造。
 *
 * <p>两条护栏都要求**在副作用之前**判定：{@code delete} 在注销注册表/删行之前；
 * {@code publish} 在覆盖 {@code definitionJson} 之前（否则读不到「本来是不是」）。
 */
class AgentBuilderFreeWritingGuardTest {
    private static final String FREE_JSON = """
        {"agentId":"free_report_v1","freeWriting":true,"template":{"sections":[]},
         "workflow":{"nodes":[],"phases":[{"phase":0,"type":"chapter_writing","chapters":[]}]},
         "skills":["consulting-analysis"],"commonSkills":["consulting-analysis"]}
        """;

    private static final String NORMAL_JSON = """
        {"agentId":"ivr_demo","template":{"sections":[{"name":"行业分析"}]},
         "workflow":{"nodes":[{"id":"retrieve","type":"retrieve"}],"phases":[{"phase":0,"type":"chapter_writing",
                 "chapters":["draft_x"]}]}}
        """;

    private static AgentBuilderService service(AgentDefinitionRepository repo, RegistryService registry) {
        return new AgentBuilderService(repo, mock(ModelConfigRepository.class), mock(AesUtil.class),
            mock(MinioClient.class), mock(SkillRepository.class), mock(McpServiceRegistry.class),
            mock(KnowledgeBaseRegistry.class), registry, mock(com.openjiuwen.lead.llm.LlmClient.class),
            "skills");
    }

    private static AgentDefinitionEntity entity(String id, String json) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setId(id);
        e.setAgentId(id);
        e.setAgentName("自由写作");
        e.setDefinitionJson(json);
        return e;
    }

    // ── isFreeWritingJson（纯函数直测锚）──

    @Test
    void detectsFreeWritingFlag() {
        assertTrue(AgentBuilderService.isFreeWritingJson(FREE_JSON));
        assertFalse(AgentBuilderService.isFreeWritingJson(NORMAL_JSON));
        assertFalse(AgentBuilderService.isFreeWritingJson(null), "null 不拦（容错口径同 delete 的 agentId 解析）");
        assertFalse(AgentBuilderService.isFreeWritingJson("  "));
        assertFalse(AgentBuilderService.isFreeWritingJson("{不是 json"), "解析失败不拦，保持既有行为");
        // freeWriting:false 与缺字段等价（Boolean 包装 + NON_NULL，存量 def 没有这个键）
        assertFalse(AgentBuilderService.isFreeWritingJson("{\"agentId\":\"x\",\"freeWriting\":false}"));
        assertFalse(AgentBuilderService.isFreeWritingJson("{\"agentId\":\"x\"}"));
    }

    // ── delete：自由写作不可删 ──

    @Test
    void delete_freeWriting_rejectedWithZeroSideEffects() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        RegistryService registry = mock(RegistryService.class);
        when(repo.findById("free-report-v1")).thenReturn(Optional.of(entity("free-report-v1", FREE_JSON)));

        AgentBuilderService svc = service(repo, registry);
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> svc.delete("free-report-v1"));
        assertTrue(ex.getMessage().contains("不可删除"), ex.getMessage());

        verify(registry, never()).deregister(anyString());
        verify(repo, never()).delete(org.mockito.ArgumentMatchers.any(AgentDefinitionEntity.class));
    }

    @Test
    void delete_existingAgent_deletesAsUsual() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        RegistryService registry = mock(RegistryService.class);
        AgentDefinitionEntity e = entity("ivr_demo", NORMAL_JSON);
        when(repo.findById("ivr_demo")).thenReturn(Optional.of(e));

        service(repo, registry).delete("ivr_demo");

        verify(registry).deregister("ivr_demo");
        verify(repo).delete(e);
    }

    // ── build：创建入口，堵住 publish 护栏的旁路 ──

    @Test
    void buildFromDefinition_freeWriting_rejectsNewCreation() {
        // ⚠ 这条是 publish 护栏的**旁路**：build 会把前端传的 definitionJson 存进一个**新 entity**，
        // 新 entity 自己就带 freeWriting=true → publish 的 wasFree 判据读到自己 → 会放行。
        // 可达路径：自由写作标记为模板 → 「自定义模板」选它 → 预热 build 落新 entity → 发布。
        AgentBuilderService svc = service(mock(AgentDefinitionRepository.class), mock(RegistryService.class));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> svc.buildFromDefinition(FREE_JSON, "sop", "report"));
        assertTrue(ex.getMessage().contains("不能新建"), ex.getMessage());
    }

    @Test
    void buildFromDefinition_existingDefinition_buildsAsUsual() {
        // 编辑已有自由写作走「继续编排」复用原 entity id，不经过本方法——故本护栏不误伤编辑。
        AgentBuilderService svc = service(mock(AgentDefinitionRepository.class), mock(RegistryService.class));
        AgentDefinition def = svc.buildFromDefinition(NORMAL_JSON, "sop", "report");
        assertEquals("ivr_demo", def.getAgentId(), "存量定义不受影响");
    }

    // ── publish：双向护栏 ──

    @Test
    void publish_normalAgentToFreeWriting_rejected() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        when(repo.findById("ivr_demo")).thenReturn(Optional.of(entity("ivr_demo", NORMAL_JSON)));

        AgentBuilderService svc = service(repo, mock(RegistryService.class));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> svc.publish("ivr_demo", null, FREE_JSON));
        assertTrue(ex.getMessage().contains("全局唯一"), ex.getMessage());
        verify(repo, never()).save(org.mockito.ArgumentMatchers.any(AgentDefinitionEntity.class));
    }

    @Test
    void publish_freeWritingToNormalAgent_rejected() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        when(repo.findById("free-report-v1")).thenReturn(Optional.of(entity("free-report-v1", FREE_JSON)));

        AgentBuilderService svc = service(repo, mock(RegistryService.class));
        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> svc.publish("free-report-v1", null, NORMAL_JSON));
        assertTrue(ex.getMessage().contains("不允许改成普通智能体"), ex.getMessage());
    }

    @Test
    void publish_freeWritingStaysFreeWriting_allowed() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        RegistryService registry = mock(RegistryService.class);
        AgentDefinitionEntity e = entity("free-report-v1", FREE_JSON);
        when(repo.findById("free-report-v1")).thenReturn(Optional.of(e));
        when(repo.save(org.mockito.ArgumentMatchers.any(AgentDefinitionEntity.class))).thenAnswer(i -> i.getArgument(
                0));

        service(repo, registry).publish("free-report-v1", "自由写作", FREE_JSON);

        verify(registry).register(org.mockito.ArgumentMatchers.any(RegistryService.AgentEntry.class));
        assertEquals("published", e.getStatus());
    }

    @Test
    void publishBlankDefKeepsStoredValue() {
        // definitionJson 为空 = 不改 def，只重新发布。此时 willBeFree 取库里的值 → 不该被拦。
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        RegistryService registry = mock(RegistryService.class);
        AgentDefinitionEntity e = entity("free-report-v1", FREE_JSON);
        when(repo.findById("free-report-v1")).thenReturn(Optional.of(e));
        when(repo.save(org.mockito.ArgumentMatchers.any(AgentDefinitionEntity.class))).thenAnswer(i -> i.getArgument(
                0));

        service(repo, registry).publish("free-report-v1", null, null);

        verify(registry).register(org.mockito.ArgumentMatchers.any(RegistryService.AgentEntry.class));
    }

    // ── 模型复核提示词：自由写作例外（2026-10-11）──

    private static AgentBuilderService serviceWithLlm(AgentDefinitionRepository repo,
                                                     com.openjiuwen.lead.llm.LlmClient llm) {
        return new AgentBuilderService(repo, mock(ModelConfigRepository.class), mock(AesUtil.class),
            mock(MinioClient.class), mock(SkillRepository.class), mock(McpServiceRegistry.class),
            mock(KnowledgeBaseRegistry.class), mock(RegistryService.class), llm, "skills");
    }

    /**
     * 捕获喂给复核模型的 system+user 文本（回空 issues，不产生建议）。 
     *
     * @param out 输出。
     * @return 返回处理结果。
     */
    private static com.openjiuwen.lead.llm.LlmClient capturingLlm(
            java.util.concurrent.atomic.AtomicReference<String> out) {
        com.openjiuwen.lead.llm.LlmClient llm = mock(com.openjiuwen.lead.llm.LlmClient.class);
        when(llm.chat(anyString(), anyString(), org.mockito.ArgumentMatchers.anyDouble()))
            .thenAnswer(inv -> {
                out.set(inv.getArgument(0) + "\n" + inv.getArgument(1));
                return java.util.Optional.of("{\"issues\":[]}");
            });
        return llm;
    }

    /**
     * 自由写作**故意没有静态 workflow/phases**（DAG 运行时由 confirm_outline 现生成）——复核提示词
     * 必须显式告诉模型「缺 chapter_writing 阶段/成稿章节为空 是设计使然，不是缺陷」，否则模型会
     * 误报「缺少写作阶段，可能导致无法成稿/导出」。
     */
    @Test
    void reviewForPublish_freeWriting_promptCarriesFreeWritingException() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        when(repo.findAll()).thenReturn(java.util.List.of());
        java.util.concurrent.atomic.AtomicReference<String> prompt = new java.util.concurrent.atomic.AtomicReference<>(
                );

        serviceWithLlm(repo, capturingLlm(prompt)).reviewForPublish("自由写作", FREE_JSON);

        String p = prompt.get();
        assertTrue(p != null && p.contains("「自由写作」类型"), "提示词须点明这是自由写作: " + p);
        assertTrue(p.contains("故意没有静态 workflow"), "须明示无静态阶段是设计使然: " + p);
        assertTrue(p.contains("请勿作为问题提出"), "须明令不要据此报缺: " + p);
    }

    /**
     * 存量智能体（非自由写作）不注入该例外——防它把普通智能体缺阶段也放过。 
     */
    @Test
    void reviewForPublish_existingAgent_noFreeWritingExceptionInjected() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        when(repo.findAll()).thenReturn(java.util.List.of());
        java.util.concurrent.atomic.AtomicReference<String> prompt = new java.util.concurrent.atomic.AtomicReference<>(
                );

        serviceWithLlm(repo, capturingLlm(prompt)).reviewForPublish("普通智能体", NORMAL_JSON);

        assertFalse(prompt.get().contains("故意没有静态 workflow"), prompt.get());
    }
}
