/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.da.skill.DaBuiltinSkillInstaller;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 技能工具装配行为测试：skillsRoot 是否存在决定管理工具的上架范围；
 * 注册返回 false、失败或一直未完成时均应记录 WARN，等待时间有界且装配过程不向外抛出注册异常。
 */
class DaSkillToolsMountTest {
    @TempDir
    Path tempDir;

    private String onDemandLoadingBefore;

    @BeforeEach
    void snapshotSkillPromptProperty() {
        onDemandLoadingBefore = System.getProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING);
    }

    @AfterEach
    void restoreSkillPromptProperty() {
        if (onDemandLoadingBefore == null) {
            System.clearProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING);
        } else {
            System.setProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING, onDemandLoadingBefore);
        }
    }

    @Test
    void toolsWithoutSkillsRootMountsSearchTripletOnly() {
        SkillManager manager = new SkillManager("da-skill-mount-test");

        List<Tool> mounted = DaSkillToolsMount.tools(manager, null, null,
                new DaSkillToolsMount.SkillDataPlane(null, null, null));

        assertThat(mounted).hasSize(3);
        assertThat(mounted).extracting(tool -> tool.getCard().getName())
                .containsExactlyInAnyOrder("skill_search", "list_skills", "skill_invoke");
    }

    @Test
    void toolsWithSkillsRootMountsFullEight() {
        SkillManager manager = new SkillManager("da-skill-mount-test");

        List<Tool> mounted = DaSkillToolsMount.tools(manager, tempDir, null,
                new DaSkillToolsMount.SkillDataPlane(null, null, null));

        assertThat(mounted).hasSize(8);
        assertThat(mounted).extracting(tool -> tool.getCard().getName()).containsExactlyInAnyOrder(
                "skill_search", "list_skills", "skill_invoke",
                "skill_create", "skill_update", "skill_delete",
                "skill_hub_search", "skill_hub_install");
    }

    @Test
    void detachRemovesCoreSkillMetaToolOnlyFromThisAgent() {
        DeepAgent agent = HarnessFactory.createDeepAgent(
                AgentCard.builder().id("da-skill-meta-detach").name("da-skill-meta-detach").build(),
                DeepAgentConfig.builder().build(), null);
        try {
            agent.ensureInitialized();
            BaseAgent core = agent.getAgent();
            ToolCard card = ToolCard.builder().id("da-skill-meta-detach.skill_tool").name("skill_tool")
                    .description("stand-in for the core skill meta tool").build();
            ToolMount.mount(core, new LocalFunction(card, inputs -> Map.of()));
            assertThat(core.getAbilityManager().getTools()).containsKey("skill_tool");

            DaSkillToolsMount.detachCoreSkillMetaTool(core);
            DaSkillToolsMount.detachCoreSkillMetaTool(core);

            assertThat(core.getAbilityManager().getTools()).doesNotContainKey("skill_tool");
        } finally {
            agent.destroy();
        }
    }

    @Test
    void preferReadFileSkillPromptKeepsAnExplicitSetting() {
        String previous = System.getProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING);
        try {
            System.setProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING, "true");
            DaSkillToolsMount.preferReadFileSkillPrompt();
            assertThat(System.getProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING)).isEqualTo("true");

            System.clearProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING);
            DaSkillToolsMount.preferReadFileSkillPrompt();
            String expected = System.getenv(DaSkillToolsMount.ENV_SKILL_ON_DEMAND_LOADING) == null ? "false" : null;
            assertThat(System.getProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING)).isEqualTo(expected);
        } finally {
            if (previous == null) {
                System.clearProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING);
            } else {
                System.setProperty(DaSkillToolsMount.PROP_SKILL_ON_DEMAND_LOADING, previous);
            }
        }
    }

    @Test
    void attach_registrationReturnsFalse_warnsWithoutBreakingAssembly() {
        // registerSkill 返回 false 时应记录 WARN 且不中断装配；注册表不可用时整族技能工具不上架，
        // 同时通过桥接设置系统操作通道标识。断言 WARN 可确保异步注册结果未被丢弃
        ReActAgent core = mock(ReActAgent.class);
        ReActAgentConfig config = new ReActAgentConfig();
        DeepAgent agent = mockedAgentWithRegistration(core, config,
                CompletableFuture.completedFuture(false), tempDir.toString());
        ListAppender<ILoggingEvent> warnings = attachWarnAppender();
        try {
            List<Tool> mounted = DaSkillToolsMount.attach(agent, tempDir, null,
                    new DaSkillToolsMount.SkillDataPlane(null, null, null), 5L);

            assertThat(mounted).isEmpty();
            assertThat(config.getSysOperationId()).isEqualTo(DaSkillToolsMount.SYSOP_ID);
            verify(core).registerSkill(tempDir.toString());
            boolean falseWarned = false;
            for (ILoggingEvent event : warnings.list) {
                if (event.getFormattedMessage().contains("registration returned false")) {
                    falseWarned = true;
                    break;
                }
            }
            assertThat(falseWarned).as("registration returned false 须落 WARN").isTrue();
        } finally {
            detachWarnAppender(warnings);
        }
    }

    @Test
    void attach_registrationFutureFails_causeLoggedWithStackNotPropagated() {
        // 异步注册失败时应记录包含原因堆栈的 WARN，且不向装配过程抛出该异常
        ReActAgent core = mock(ReActAgent.class);
        DeepAgent agent = mockedAgentWithRegistration(core, new ReActAgentConfig(),
                CompletableFuture.failedFuture(new IllegalStateException("sys_operation is not available")),
                tempDir.toString());
        ListAppender<ILoggingEvent> warnings = attachWarnAppender();
        try {
            List<Tool> mounted = DaSkillToolsMount.attach(agent, tempDir, null,
                    new DaSkillToolsMount.SkillDataPlane(null, null, null), 5L);

            assertThat(mounted).isEmpty();
            assertThat(warnings.list).anySatisfy(event -> {
                assertThat(event.getFormattedMessage()).contains("registration failed");
                assertThat(event.getThrowableProxy()).isNotNull();
                assertThat(event.getThrowableProxy().getMessage()).isEqualTo("sys_operation is not available");
            });
        } finally {
            detachWarnAppender(warnings);
        }
    }

    @Test
    void attach_registrationNeverCompletes_waitIsBoundedThenWarns() {
        // 注册经网络网关时可能一直未完成，装配线程必须在限定时间后停止等待并记录 WARN
        ReActAgent core = mock(ReActAgent.class);
        DeepAgent agent = mockedAgentWithRegistration(core, new ReActAgentConfig(),
                new CompletableFuture<>(), tempDir.toString());
        ListAppender<ILoggingEvent> warnings = attachWarnAppender();
        long started = System.nanoTime();
        try {
            List<Tool> mounted = DaSkillToolsMount.attach(agent, tempDir, null,
                    new DaSkillToolsMount.SkillDataPlane(null, null, null), 1L);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(mounted).isEmpty();
            assertThat(elapsedMillis).isBetween(900L, 15_000L);
            boolean timeoutWarned = false;
            for (ILoggingEvent event : warnings.list) {
                if (event.getFormattedMessage().contains("timed out after 1s")) {
                    timeoutWarned = true;
                    break;
                }
            }
            assertThat(timeoutWarned).as("注册超时须落 WARN").isTrue();
        } finally {
            detachWarnAppender(warnings);
        }
    }

    @Test
    void attach_builtinSkills_realAgentCanListAndInvoke() throws Exception {
        Path skillsRoot = tempDir.resolve("skills");
        Path workDir = tempDir.resolve("work");
        DaBuiltinSkillInstaller.install(skillsRoot);
        java.nio.file.Files.createDirectories(workDir);
        SysOperationCard card = SysOperationCard.builder().id(DaSkillToolsMount.SYSOP_ID)
                .name(DaSkillToolsMount.SYSOP_ID).mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder().workDir(workDir.toString())
                        .restrictToSandbox(false).build())
                .build();
        DeepAgent agent = HarnessFactory.createDeepAgent(
                AgentCard.builder().id("da-builtins-mount").name("da-builtins-mount").build(),
                DeepAgentConfig.builder().build(), null);
        try {
            Runner.resourceMgr().addSysOperation(card, List.of(card.getId()), "da-builtins-mount-test");
            agent.ensureInitialized();
            List<Tool> mounted = DaSkillToolsMount.attach(agent, skillsRoot, null,
                    new DaSkillToolsMount.SkillDataPlane(null, null, null), 5L);
            ToolOutput listed = asToolOutput(mountedTool(mounted, "list_skills").invoke(Map.of(), Map.of()));
            assertThat(dataMap(listed).get("total")).isEqualTo(22);

            ToolOutput invoked = asToolOutput(mountedTool(mounted, "skill_invoke").invoke(Map.of(
                    "skill_name", "知识库预处理", "input", "assembly", "mode", "inline", "confirm", true),
                    Map.of()));
            assertThat(invoked.isSuccess()).isTrue();
            assertThat(dataMap(invoked).get("mode")).isEqualTo("inline");
        } finally {
            agent.destroy();
            Runner.resourceMgr().removeSysOperation(card.getId(), null, TagMatchStrategy.ALL, true);
        }
    }

    @Test
    void attachWithSandboxChannelReadsSkillsThroughLocalChannel() {
        // 技能目录在引擎本地：执行通道是沙箱时，注册期间换成本地通道（否则去沙箱里找技能文件），注册完换回
        String sandboxId = "da-skill-sandbox-" + UUID.randomUUID();
        Runner.resourceMgr().addSysOperation(
                SysOperationCard.builder().id(sandboxId).name(sandboxId)
                        .mode(OperationMode.SANDBOX)
                        .gatewayConfig(SandboxGatewayConfig.builder()
                                .gatewayUrl("http://127.0.0.1:9")
                                .launcherConfig(SandboxLauncherConfig.builder()
                                        .launcherType("pre_deploy").sandboxType("jiuwenbox")
                                        .baseUrl("http://127.0.0.1:9").build())
                                .build())
                        .build());
        ReActAgent core = mock(ReActAgent.class);
        ReActAgentConfig config = new ReActAgentConfig();
        config.setSysOperationId(sandboxId);
        String[] seenDuringRegistration = new String[1];
        DeepAgent agent = mockedAgentWithRegistration(core, config, CompletableFuture.completedFuture(true),
                tempDir.toString());
        when(core.registerSkill(tempDir.toString())).thenAnswer(invocation -> {
            seenDuringRegistration[0] = config.getSysOperationId();
            return CompletableFuture.completedFuture(true);
        });

        DaSkillToolsMount.attach(agent, tempDir, null, new DaSkillToolsMount.SkillDataPlane(null, null, null), 5L);

        assertThat(seenDuringRegistration[0]).isEqualTo(DaSkillToolsMount.SKILL_METADATA_SYSOP_ID);
        assertThat(Runner.resourceMgr()
                .getSysOperation(DaSkillToolsMount.SKILL_METADATA_SYSOP_ID).getMode())
                .isEqualTo(OperationMode.LOCAL);
        assertThat(config.getSysOperationId()).isEqualTo(sandboxId);
    }

    private static Tool mountedTool(List<Tool> tools, String name) {
        return tools.stream().filter(tool -> name.equals(tool.getCard().getName())).findFirst().orElseThrow();
    }

    private static ToolOutput asToolOutput(Object raw) {
        if (raw instanceof ToolOutput output) {
            return output;
        }
        throw new AssertionError("expected ToolOutput");
    }

    private static Map<?, ?> dataMap(ToolOutput result) {
        if (result.getData() instanceof Map<?, ?> map) {
            return map;
        }
        throw new AssertionError("expected map data");
    }

    private static DeepAgent mockedAgentWithRegistration(ReActAgent core, ReActAgentConfig config,
            CompletableFuture<Boolean> registration, String skillsRoot) {
        DeepAgent agent = mock(DeepAgent.class);
        AbilityManager abilities = mock(AbilityManager.class);
        when(agent.getAgent()).thenReturn(core);
        when(core.getConfig()).thenReturn(config);
        when(core.getAbilityManager()).thenReturn(abilities);
        when(abilities.getTools()).thenReturn(Map.of());
        when(core.registerSkill(skillsRoot)).thenReturn(registration);
        return agent;
    }

    private static ListAppender<ILoggingEvent> attachWarnAppender() {
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        mountLogger().addAppender(appender);
        return appender;
    }

    private static void detachWarnAppender(ListAppender<ILoggingEvent> appender) {
        mountLogger().detachAppender(appender);
        appender.stop();
    }

    private static Logger mountLogger() {
        if (LoggerFactory.getLogger(DaSkillToolsMount.class) instanceof Logger logback) {
            return logback;
        }
        throw new AssertionError("logback classic logger expected for DaSkillToolsMount");
    }
}
