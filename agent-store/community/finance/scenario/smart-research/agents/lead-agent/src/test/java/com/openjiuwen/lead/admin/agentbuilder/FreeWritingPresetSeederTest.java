/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import com.openjiuwen.lead.orchestrator.RegistryService;
import com.openjiuwen.lead.skill.SkillController;
import com.openjiuwen.lead.skill.SkillEntity;
import com.openjiuwen.lead.skill.SkillRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link FreeWritingPresetSeeder} 行为测试：只补缺不覆盖 / 技能失败不发布入口 / 全就绪零动作。
 * 全 mock 无 Spring（惯例同 {@link AgentBuilderFreeWritingGuardTest}）。
 */
class FreeWritingPresetSeederTest {
    /** 与仓内 seed/free-report-agent-def.json 同构（动态源形态：mcp/kb 空、phases 非空占位）。 */
    private static final String FREE_DEF_JSON = """
        {
          "agentId": "free_report_v1",
          "agentName": "自由写作",
          "freeWriting": true,
          "template": {"sections": []},
          "workflow": {"nodes": [], "phases": [{"phase": 0, "type": "chapter_writing", "parallel": false, "chapters":
                  []}]},
          "skills": ["consulting-analysis"],
          "commonSkills": ["consulting-analysis"],
          "mcp": [],
          "kb": [],
          "capabilities": {"retrieval": ["rag", "mcp-websearch"], "traceability": ["web_link", "kb_cid"]},
          "tools": [],
          "sopDescription": "测试用"
        }
        """;

    private static final byte[] ZIP_BYTES = new byte[]{1, 2, 3, 4, 5};

    @TempDir
    Path tmp;
    private SkillController skillController;
    private SkillRepository skillRepo;
    private AgentDefinitionRepository defRepo;
    private AgentBuilderService builderService;
    private RegistryService registryService;
    private FreeWritingPresetSeeder seeder;

    @BeforeEach
    void setUp() {
        skillController = mock(SkillController.class);
        skillRepo = mock(SkillRepository.class);
        defRepo = mock(AgentDefinitionRepository.class);
        builderService = mock(AgentBuilderService.class);
        registryService = mock(RegistryService.class);
        seeder = new FreeWritingPresetSeeder(skillController, skillRepo, defRepo, builderService, registryService);
        // save 原样回传（真实 JPA 语义）
        when(defRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private Path writeSeedFiles() throws Exception {
        Path defFile = tmp.resolve("free-report-agent-def.json");
        Files.writeString(defFile, FREE_DEF_JSON, StandardCharsets.UTF_8);
        Path zip = tmp.resolve("consulting-analysis.zip");
        Files.write(zip, ZIP_BYTES);
        return defFile;
    }

    private AgentDefinitionEntity entity(String status, String definitionJson) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setId("existing-row");
        e.setAgentId("free_report_v1");
        e.setAgentName("自由写作");
        e.setReportType("free-report");
        e.setDefinitionJson(definitionJson);
        e.setStatus(status);
        e.setVersion(1);
        return e;
    }

    @Test
    void seedFilesMissing_noAction() throws Exception {
        seeder.seed(tmp.resolve("no-def.json"), tmp.resolve("no-skill.zip"));
        verifyNoInteractions(skillController, skillRepo, defRepo, builderService, registryService);
    }

    @Test
    void allMissing_skillUploadedViaSamePipeline_defInsertedAndPublished() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.empty());
        when(defRepo.findByAgentId("free_report_v1")).thenReturn(Optional.empty());
        when(registryService.getAllReplicas("free_report_v1")).thenReturn(List.of());

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        // ① 技能：走 doUpload 同管线，publish=true（新技能即发布），agentIds 不绑定
        verify(skillController).doUpload(org.mockito.ArgumentMatchers.argThat(r ->
                java.util.Arrays.equals(r.zipBytes(), ZIP_BYTES) && r.isPublish()));
        // ② def：固定行 id、draft 起步、内容=种子原文
        ArgumentCaptor<AgentDefinitionEntity> cap = ArgumentCaptor.forClass(AgentDefinitionEntity.class);
        verify(defRepo).save(cap.capture());
        AgentDefinitionEntity saved = cap.getValue();
        assertEquals("free-report-v1", saved.getId());
        assertEquals("free_report_v1", saved.getAgentId());
        assertEquals("自由写作", saved.getAgentName());
        assertEquals("free-report", saved.getReportType());
        assertEquals("draft", saved.getStatus());
        assertEquals("seed", saved.getCreatedBy());
        assertEquals(FREE_DEF_JSON, saved.getDefinitionJson());
        // ③ 发布：走设计内唯一注册链路，不覆盖 def 内容
        verify(builderService).publish("free-report-v1", null, null);
    }

    @Test
    void skillUploadFails_defNotInsertedNotPublished() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.empty());
        when(defRepo.findByAgentId("free_report_v1")).thenReturn(Optional.empty());
        org.mockito.Mockito.doThrow(new io.minio.errors.MinioException("minio down"))
            .when(skillController).doUpload(any());

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        verify(defRepo, never()).save(any());
        verify(builderService, never()).publish(anyString(), any(), any());
    }

    @Test
    void skillExists_onlyBackfillDefAndPublish() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.of(new SkillEntity()));
        when(defRepo.findByAgentId("free_report_v1")).thenReturn(Optional.empty());
        when(registryService.getAllReplicas("free_report_v1")).thenReturn(List.of());

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        verify(skillController, never()).doUpload(any());
        verify(defRepo).save(any());
        verify(builderService).publish("free-report-v1", null, null);
    }

    @Test
    void allReady_zeroWrites() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.of(new SkillEntity()));
        when(defRepo.findByAgentId("free_report_v1"))
            .thenReturn(Optional.of(entity("published", FREE_DEF_JSON)));
        when(registryService.getAllReplicas("free_report_v1"))
            .thenReturn(List.of(new RegistryService.AgentEntry()));

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        verify(skillController, never()).doUpload(any());
        verify(defRepo, never()).save(any());
        verify(builderService, never()).publish(anyString(), any(), any());
    }

    @Test
    void defExistsButDraftUnregistered_onlyPublish() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.of(new SkillEntity()));
        when(defRepo.findByAgentId("free_report_v1"))
            .thenReturn(Optional.of(entity("draft", FREE_DEF_JSON)));
        when(registryService.getAllReplicas("free_report_v1")).thenReturn(List.of());

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        verify(defRepo, never()).save(any());
        verify(builderService).publish("existing-row", null, null);
    }

    @Test
    void defOccupiedByNonFreeWriting_yieldsToEnvironmentData() throws Exception {
        Path defFile = writeSeedFiles();
        when(skillRepo.findById("consulting-analysis")).thenReturn(Optional.of(new SkillEntity()));
        // 普通报告 def（无 freeWriting 标志）
        when(defRepo.findByAgentId("free_report_v1")).thenReturn(Optional.of(entity(
            "published", "{\"agentId\":\"free_report_v1\",\"template\":{\"sections\":[]}}")));

        seeder.seed(defFile, tmp.resolve("consulting-analysis.zip"));

        verify(defRepo, never()).save(any());
        verify(builderService, never()).publish(anyString(), any(), any());
    }

    @Test
    void seedDefMissingFreeWritingFlag_defensiveSkip() throws Exception {
        Path defFile = tmp.resolve("free-report-agent-def.json");
        Files.writeString(defFile, """
            {"agentId": "free_report_v1", "template": {"sections": []}}
            """, StandardCharsets.UTF_8);
        Path zip = tmp.resolve("consulting-analysis.zip");
        Files.write(zip, ZIP_BYTES);

        seeder.seed(defFile, zip);

        verifyNoInteractions(skillRepo, defRepo, builderService, registryService);
    }

    @Test
    void seedDefAgentIdDrift_defensiveSkip() throws Exception {
        Path defFile = tmp.resolve("free-report-agent-def.json");
        Files.writeString(defFile, FREE_DEF_JSON.replace("free_report_v1", "other_agent"),
            StandardCharsets.UTF_8);
        Path zip = tmp.resolve("consulting-analysis.zip");
        Files.write(zip, ZIP_BYTES);

        seeder.seed(defFile, zip);

        verifyNoInteractions(skillRepo, defRepo, builderService, registryService);
        assertTrue(true); // 到此即防御路径生效
    }
}
