/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.agentbuilder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 同名旧 draft 清理测试（2026-10 清理窗，坑 9 残留治理）——发布向导每次进入第 2 步都预热落一条
 * draft，中途退出即堆积；按 agent_name 保留最新一条，被挤掉的旧条删除，published 不触碰。
 */
class AgentBuilderServiceSweepDraftsTest {
    private static AgentDefinitionEntity draft(String name, String agentId, LocalDateTime updatedAt) {
        AgentDefinitionEntity e = new AgentDefinitionEntity();
        e.setId(agentId);
        e.setAgentId(agentId);
        e.setAgentName(name);
        e.setUpdatedAt(updatedAt);
        return e;
    }

    @Test
    @DisplayName("同名 draft 只留 updatedAt 最新一条，其他状态不触碰")
    void keepsNewestPerNameDeletesSuperseded() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        AgentDefinitionEntity old = draft("投价报告", "a_old", LocalDateTime.now().minusDays(1));
        AgentDefinitionEntity newest = draft("投价报告", "a_new", LocalDateTime.now());
        AgentDefinitionEntity other = draft("EDD尽调", "b_new", LocalDateTime.now().minusHours(2));
        when(repo.findByStatus("draft")).thenReturn(List.of(old, newest, other));

        int deleted = AgentBuilderService.deleteSupersededDrafts(repo);

        assertEquals(1, deleted);
        ArgumentCaptor<AgentDefinitionEntity> captor = ArgumentCaptor.forClass(AgentDefinitionEntity.class);
        verify(repo, times(1)).delete(captor.capture());
        assertEquals("a_old", captor.getValue().getAgentId(), "只删同名被挤掉的旧条");
    }

    @Test
    @DisplayName("同名UpdatedAt为空时不误删（null 视为最旧但成对比较安全）")
    void nullUpdatedAtDoesNotDeleteNewer() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        AgentDefinitionEntity noTime = draft("投价报告", "a_notime", null);
        AgentDefinitionEntity newest = draft("投价报告", "a_new", LocalDateTime.now());
        when(repo.findByStatus("draft")).thenReturn(List.of(noTime, newest));

        AgentBuilderService.deleteSupersededDrafts(repo);

        ArgumentCaptor<AgentDefinitionEntity> captor = ArgumentCaptor.forClass(AgentDefinitionEntity.class);
        verify(repo, times(1)).delete(captor.capture());
        assertEquals("a_notime", captor.getValue().getAgentId());
    }

    @Test
    @DisplayName("repo 故障不抛出（纯卫生不阻断启动）")
    void repoFailureSwallowed() {
        AgentDefinitionRepository repo = mock(AgentDefinitionRepository.class);
        // 仓储故障以 Spring DataAccessException 表达（生产 catch 面，G.ERR.02 禁止裸 catch Exception）
        when(repo.findByStatus("draft")).thenThrow(new DataAccessResourceFailureException("db down"));
        assertEquals(0, AgentBuilderService.deleteSupersededDrafts(repo));
    }
}
