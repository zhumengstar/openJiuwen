/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.nio.file.Path;

/**
 * Host execution channels take precedence; local skill metadata has a separate channel.
 *
 * @since 2026-10-23
 */
public final class LocalSysOpFallback {
    private static final String LOCAL_ID = "solution_skill_metadata_local";
    private static final LocalSysOpFallback DEFAULT = new LocalSysOpFallback(true, "");

    private final boolean enabled;
    private final String workDir;

    private LocalSysOpFallback(boolean enabled, String workDir) {
        this.enabled = enabled;
        this.workDir = workDir == null || workDir.isBlank() ? System.getProperty("user.dir") : workDir;
    }

    /**
     * Creates a configured fallback instance.
     *
     * @param enabled whether the local skill-metadata card may be bound
     * @param workDir working directory reported on the card; blank falls back to the process directory
     * @return configured fallback component
     */
    public static LocalSysOpFallback of(boolean enabled, String workDir) {
        return new LocalSysOpFallback(enabled, workDir);
    }

    public static LocalSysOpFallback defaults() {
        return DEFAULT;
    }

    /**
     * Projects the host execution channel and binds local skill metadata for the agent that will
     * actually run.
     *
     * @param actualAgent DeepAgent wrapper or the plain Core agent it delegates to
     */
    public void prepare(Object actualAgent) {
        if (actualAgent instanceof DeepAgent deep) {
            projectHostChannel(deep);
            bindMetadata(deep.getAgent());
            deep.ensureInitialized();
            projectHostChannel(deep);
            bindMetadata(deep.getAgent());
            return;
        }
        if (actualAgent instanceof BaseAgent core) {
            bindMetadata(core);
        }
    }

    private static void projectHostChannel(DeepAgent deep) {
        BaseAgent inner = deep.getAgent();
        SysOperation host = deep.getConfig() == null ? null : deep.getConfig().getSysOperation();
        if (inner == null || host == null || !(inner.getConfig() instanceof ReActAgentConfig config)) {
            return;
        }
        String executionId = config.getSysOperationId();
        if (executionId == null || executionId.isBlank() || LOCAL_ID.equals(executionId)) {
            String hostId = host.getId();
            if (hostId == null || hostId.isBlank()) {
                throw new IllegalStateException("Host sysop channel has no ID");
            }
            config.setSysOperationId(hostId);
        }
    }

    /**
     * Binds the local skill-metadata operation card onto a ReActAgent configuration when the host
     * exposes no channel.
     *
     * @param agent Core agent whose configuration receives the fallback card
     */
    public void bindMetadata(BaseAgent agent) {
        if (agent == null || !(agent.getConfig() instanceof ReActAgentConfig config)) {
            return;
        }
        String executionId = config.getSysOperationId();
        if (executionId == null || executionId.isBlank()) {
            if (!enabled) {
                throw new IllegalStateException("No host sysop channel and skill LOCAL fallback is disabled");
            }
            ensureLocal();
            executionId = LOCAL_ID;
            config.setSysOperationId(executionId);
        }
        SysOperation execution = Runner.resourceMgr().getSysOperation(executionId);
        if (execution == null) {
            throw new IllegalStateException("Configured host sysop channel is not registered");
        }
        agent.lazyInitSkill();
        if (agent.getSkillUtil() == null) {
            throw new IllegalStateException("Core skill subsystem did not initialize");
        }
        if (execution.getMode() == OperationMode.SANDBOX) {
            ensureLocal();
            agent.getSkillUtil().setSysOperationId(LOCAL_ID);
        } else {
            agent.getSkillUtil().setSysOperationId(executionId);
        }
    }

    private synchronized void ensureLocal() {
        if (Runner.resourceMgr().getSysOperation(LOCAL_ID) != null) {
            return;
        }
        var result = Runner.resourceMgr()
                .addSysOperation(
                SysOperationCard.builder().id(LOCAL_ID).name(LOCAL_ID).mode(OperationMode.LOCAL)
                .workConfig(
                LocalWorkConfig.builder().workDir(Path.of(workDir).toAbsolutePath().normalize().toString()).build())
                .build());
        if (result == null || result.isError() || Runner.resourceMgr().getSysOperation(LOCAL_ID) == null) {
            throw new IllegalStateException("Could not register LOCAL skill metadata channel");
        }
    }
}
