/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.resourcemanager.ResourceMgr;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.skills.SkillUtil;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

/**
 * Host execution channels keep precedence over the fallback, and the local skill-metadata card is
 * bound only where the host exposes no channel of its own.
 *
 * @since 2026-10-23
 */
class LocalSysOpFallbackTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "solution_skill_metadata_local"})
    void projectsDeepAgentHostChannelBeforeApplyingFallback(String initialChannel) {
        DeepAgent deep = mock(DeepAgent.class);
        ReActAgent inner = mock(ReActAgent.class);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setSysOperationId(initialChannel);
        SysOperation sandbox = mock(SysOperation.class);
        DeepAgentConfig outer = new DeepAgentConfig();
        outer.setSysOperation(sandbox);
        SkillUtil metadata = mock(SkillUtil.class);
        ResourceMgr resources = mock(ResourceMgr.class);
        when(deep.getAgent()).thenReturn(inner);
        when(deep.getConfig()).thenReturn(outer);
        when(inner.getConfig()).thenReturn(config);
        when(inner.getSkillUtil()).thenReturn(metadata);
        when(sandbox.getId()).thenReturn("outer-host");
        when(sandbox.getMode()).thenReturn(OperationMode.SANDBOX);
        when(resources.getSysOperation("outer-host")).thenReturn(sandbox);
        when(resources.getSysOperation("solution_skill_metadata_local")).thenReturn(mock(SysOperation.class));
        try (var runner = mockStatic(Runner.class)) {
            runner.when(Runner::resourceMgr).thenReturn(resources);
            LocalSysOpFallback.of(false, "").prepare(deep);
        }
        assertThat(config.getSysOperationId()).isEqualTo("outer-host");
        verify(deep).ensureInitialized();
        verify(metadata, Mockito.times(2)).setSysOperationId("solution_skill_metadata_local");
    }

    @Test
    void keepsSandboxExecutionChannelAndBindsOnlySkillMetadataLocally() {
        BaseAgent agent = mock(BaseAgent.class);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setSysOperationId("host-sandbox");
        SkillUtil metadata = mock(SkillUtil.class);
        ResourceMgr resources = mock(ResourceMgr.class);
        SysOperation sandbox = mock(SysOperation.class);
        when(agent.getConfig()).thenReturn(config);
        when(agent.getSkillUtil()).thenReturn(metadata);
        when(resources.getSysOperation("host-sandbox")).thenReturn(sandbox);
        when(resources.getSysOperation("solution_skill_metadata_local")).thenReturn(mock(SysOperation.class));
        when(sandbox.getMode()).thenReturn(OperationMode.SANDBOX);
        try (var runner = mockStatic(Runner.class)) {
            runner.when(Runner::resourceMgr).thenReturn(resources);
            LocalSysOpFallback.of(true, "").bindMetadata(agent);
        }
        assertThat(config.getSysOperationId()).isEqualTo("host-sandbox");
        verify(metadata).setSysOperationId("solution_skill_metadata_local");
    }

    @Test
    void keepsAnExistingLocalHostChannel() {
        BaseAgent agent = mock(BaseAgent.class);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setSysOperationId("host-local");
        SkillUtil metadata = mock(SkillUtil.class);
        ResourceMgr resources = mock(ResourceMgr.class);
        SysOperation local = mock(SysOperation.class);
        when(agent.getConfig()).thenReturn(config);
        when(agent.getSkillUtil()).thenReturn(metadata);
        when(resources.getSysOperation("host-local")).thenReturn(local);
        when(local.getMode()).thenReturn(OperationMode.LOCAL);
        try (var runner = mockStatic(Runner.class)) {
            runner.when(Runner::resourceMgr).thenReturn(resources);
            LocalSysOpFallback.of(false, "").bindMetadata(agent);
        }
        verify(metadata).setSysOperationId("host-local");
        assertThat(config.getSysOperationId()).isEqualTo("host-local");
    }

    @Test
    void disabledFallbackRejectsMissingHostChannel() {
        BaseAgent agent = mock(BaseAgent.class);
        when(agent.getConfig()).thenReturn(new ReActAgentConfig());
        assertThatThrownBy(() -> LocalSysOpFallback.of(false, "").bindMetadata(agent))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("fallback is disabled");
    }
}
