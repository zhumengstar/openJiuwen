/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.sysop.SysOperation;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.push.DaSessionOutputChannel;
import com.openjiuwen.da.tools.env.DaToolEnv;
import com.openjiuwen.da.tools.env.ExternalServiceSpec;
import com.openjiuwen.da.tools.env.KnowledgeBaseAccess;
import com.openjiuwen.da.tools.env.SessionOutputChannel;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 内嵌工具族统一装配入口（基础件＋推送件＋技能件）——单例初始化与 per-Task
 * 工厂两处同款调用，共享逻辑集中一处防分叉。
 *
 * <p>环境绑定：workspaceRoot 取配置根（缺省回落 agent 工作目录根——真边界）；sysOperation
 * 由调用方供给（在场时文件/命令族与 PowerShell 件上架，缺席时该族整体
 * 不上架——缺席语义是族级裁剪而非无碍）；技能中心访问面由调用方经
 * {@link DaSkillHubAccess} 解析后随数据面附件传入（未传时回落 ServiceLoader），
 * 缺席时中心两件报未配置。</p>
 *
 * @since 0.1.3
 */
public final class DaEmbeddedTools {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaEmbeddedTools.class);

    private DaEmbeddedTools() {
    }

    /**
     * 生产环境绑定（§2.6 契约的宿主侧实现——KB 上下文当前无生产实现，置
     * null 由各工具族的缺席语义承载）。
     */
    private record DaEnvBinding(SysOperation sysOperation, Path workspaceRoot,
            SkillHubRuntimeProvider skillHub,
            SessionOutputChannel outputChannel) implements DaToolEnv {

        @Override
        public SkillHubRuntimeProvider skillHubAccess() {
            return skillHub;
        }

        @Override
        public KnowledgeBaseAccess knowledgeBaseContext() {
            return null;
        }

        @Override
        public Map<String, ExternalServiceSpec> externalServices() {
            return Map.of();
        }
    }

    /**
     * 按开关上架内嵌工具族（内嵌工具按工作目录与输出通道在场；技能族按注册表在场）。
     * 工具结果 JSON 化 rail 无条件注册——选区是全部 ToolOutput 生产者
     * （ask_user / 服务化工具 / workflow 各自开关挂载），不随本族开关降级。
     *
     * @param properties DA 宿主配置（开关/兜底目录/工作区基础根/推送族参数单源）
     * @param agent 目标 DeepAgent（初始化已完成）
     * @param sysOperation 沙箱执行通道（可 null——缺席时执行类工具族整体不上架）
     */
    public static void attachIfEnabled(final DaProperties properties,
            final DeepAgent agent, final SysOperation sysOperation) {
        attachIfEnabled(properties, agent, sysOperation, channel -> channel);
    }

    /**
     * 按开关上架内嵌工具族（带输出通道装饰缝——报告落库等通道级装饰经
     * 此包装 DaSessionOutputChannel，两装配路径同点生效）。
     *
     * @param properties DA 宿主配置
     * @param agent 目标 DeepAgent
     * @param sysOperation 沙箱执行通道（可 null）
     * @param channelDecorator 输出通道装饰器（恒等则无装饰）
     */
    public static void attachIfEnabled(final DaProperties properties,
            final DeepAgent agent, final SysOperation sysOperation,
            final java.util.function.UnaryOperator<SessionOutputChannel> channelDecorator) {
        attachIfEnabled(properties, agent, sysOperation, channelDecorator, null);
    }

    /**
     * 按开关上架内嵌工具族（带技能仓储——Hub 安装直写 agent_skills）。
     *
     * @param properties DA 宿主配置
     * @param agent 目标 DeepAgent
     * @param sysOperation 沙箱执行通道
     * @param channelDecorator 输出通道装饰器
     * @param skillStore agent_skills 仓储（FEAT-069；null = 不直写）
     */
    public static void attachIfEnabled(final DaProperties properties,
            final DeepAgent agent, final SysOperation sysOperation,
            final java.util.function.UnaryOperator<SessionOutputChannel> channelDecorator,
            final com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore) {
        attachIfEnabled(properties, agent, sysOperation,
                new DataPlaneAttachments(channelDecorator, skillStore, null));
    }

    /**
     * 按开关上架内嵌工具族（带数据面附件——Hub 装载登记受管标记、报告
     * 落库经通道装饰）。
     *
     * @param properties DA 宿主配置
     * @param agent 目标 DeepAgent
     * @param sysOperation 沙箱执行通道
     * @param attachments 数据面附件（通道装饰器/技能仓储/物化器）
     */
    public static void attachIfEnabled(final DaProperties properties,
            final DeepAgent agent, final SysOperation sysOperation,
            final DataPlaneAttachments attachments) {
        agent.getAgent().registerRail(new DaToolResultJsonRail())
                .toCompletableFuture().join();
        if (!properties.getEmbeddedTools().isEnabled()) {
            return;
        }
        String skillsFallbackDir = properties.getSkills().getLocalFallbackDir();
        boolean powershellEnabled = properties.getEmbeddedTools().isPowershellEnabled();
        SkillHubRuntimeProvider hub = attachments.skillHub() != null
                ? attachments.skillHub() : DaSkillHubAccess.resolve(null);
        Path baseRoot = resolveBaseRoot(agent, properties);
        SessionOutputChannel channel = attachments.channelDecorator().apply(
                new DaSessionOutputChannel(baseRoot,
                        properties.getPush().getDownloadUrlTemplate(),
                        properties.getPush().getMaxFileBytes(), sysOperation));
        DaToolEnv env = new DaEnvBinding(sysOperation, baseRoot, hub, channel);
        List<Tool> fileTools = DaTools.all(env);
        java.util.function.Consumer<Tool> mounter = tool -> ToolMount.mount(agent.getAgent(), tool);
        for (Tool tool : fileTools) {
            ToolMount.mount(agent.getAgent(), tool);
            if (tool instanceof DaToolCreateTool.ToolCreateTool creator) {
                // tool_create 建出的动态工具：建时立即挂到本 agent，后续任务的 agent 装配时补挂
                creator.bindMounter(mounter);
                DaToolCreateTool.mountRegistered(sysOperation, baseRoot, mounter);
            }
        }
        // Spring Boot yml → DaProperties → System Property → DaSessionWorkspace
        // （静态工具类读不到 Spring Bean，经 System Property 桥接为单源投影）
        System.setProperty("deepanalyze.workspace.session-segment-enabled",
                String.valueOf(properties.getWorkspace().isSessionSegmentEnabled()));
        Path skillsRoot = resolveSkillsRoot(skillsFallbackDir, agent);
        List<Tool> skillTools = DaSkillToolsMount.attach(agent, skillsRoot, hub,
                new DaSkillToolsMount.SkillDataPlane(
                        com.openjiuwen.da.workflow.DaWorkflowRunner.skillRunner(properties, baseRoot),
                        attachments.skillStore(), attachments.materializer()),
                properties.getSkills().getRegistrationTimeoutSeconds());
        if (powershellEnabled && sysOperation != null) {
            ToolMount.mount(agent.getAgent(), new DaBuiltinTools.PowerShellCommandTool(sysOperation,
                    baseRoot.toString()));
        }
        LOGGER.info("embedded tools mounted file={} skill={} skillsRoot={} workspaceBase={}",
                fileTools.size(), skillTools.size(), skillsRoot, baseRoot);
    }

    /**
     * 工作区基础根：配置了 workspace.root 用配置，否则用 agent 工作区根（会话目录建在其下）。
     *
     * @param agent DeepAgent
     * @param properties DA 宿主配置
     * @return 绝对规范化路径
     */
    public static Path resolveBaseRoot(final DeepAgent agent,
            final DaProperties properties) {
        String configured = properties == null ? "" : properties.getWorkspace().getRoot();
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured).toAbsolutePath().normalize();
        }
        // 与引擎本地文件通道的缺省工作目录一致（进程当前目录）：相对空路径会让写文件工具判定为未锚定
        return agent.getWorkspace().root().toAbsolutePath().normalize();
    }

    private static Path resolveSkillsRoot(final String fallbackDir, final DeepAgent agent) {
        if (fallbackDir != null && !fallbackDir.isBlank()) {
            return Path.of(fallbackDir).toAbsolutePath().normalize();
        }
        return agent.getWorkspace().root().resolve("skills");
    }

    /**
     * 数据面附件（FEAT-069 装配收拢——参数不超过 5）。
     *
     * @param channelDecorator 输出通道装饰器
     * @param skillStore agent_skills 仓储
     * @param materializer 技能物化器（可 null）
     * @param skillHub 技能中心访问面（可 null——回落 ServiceLoader，仍缺席则中心两件报未配置）
     */
    public record DataPlaneAttachments(
            java.util.function.UnaryOperator<SessionOutputChannel> channelDecorator,
            com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
            com.openjiuwen.da.skill.DaSkillMaterializer materializer,
            SkillHubRuntimeProvider skillHub) {
        /**
         * 不带技能中心访问面的附件（访问面回落 ServiceLoader）。
         *
         * @param channelDecorator 输出通道装饰器
         * @param skillStore agent_skills 仓储
         * @param materializer 技能物化器（可 null）
         */
        public DataPlaneAttachments(java.util.function.UnaryOperator<SessionOutputChannel> channelDecorator,
                com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
                com.openjiuwen.da.skill.DaSkillMaterializer materializer) {
            this(channelDecorator, skillStore, materializer, null);
        }
    }
}
