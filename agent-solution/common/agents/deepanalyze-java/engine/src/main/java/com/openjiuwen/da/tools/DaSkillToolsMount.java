/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.skills.SkillManager;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 技能体系八件的装配面——不经 {@link DaTools} 聚合入口的原因：其依赖不是
 * 环境注入物而是进程内技能注册表（取自 agent 自身的 SkillUtil），与
 * {@code DaToolEnv} 契约（§2.6 六字段）无交集。
 *
 * <p>分层：检索/列出/调用三件只依赖注册表，恒可上架；管理五件
 * （创建/更新/删除/中心检索/中心安装）依赖本地技能目录 {@code skillsRoot}，
 * 目录缺席时不上架。中心访问面缺席（SPI 未接线）时中心两件仍上架——
 * 降级语义在工具内（可区分错误指向本地检索）。</p>
 *
 * @since 0.1.3
 */
public final class DaSkillToolsMount {
    /** 宿主 sysop 通道卡 id（与 DaEngineConfiguration 的通道卡同值——桥接 set 用）。 */
    public static final String SYSOP_ID = "da_sysop";

    /** 执行通道是沙箱时，读技能目录用的本地通道 id。 */
    static final String SKILL_METADATA_SYSOP_ID = "da_skill_metadata_local";

    /** core 的技能元工具名（core develop f40c2577 起 BaseAgent.registerSkill 顺带挂上）。 */
    static final String CORE_SKILL_META_TOOL = "skill_tool";

    /** core 技能提示段加载方式的系统属性 / 环境变量（core develop f40c2577 起，缺省 true = 用 skill_tool 按需读）。 */
    static final String PROP_SKILL_ON_DEMAND_LOADING = "skill.on-demand-loading";

    static final String ENV_SKILL_ON_DEMAND_LOADING = "SKILL_ON_DEMAND_LOADING";

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSkillToolsMount.class);

    private DaSkillToolsMount() {
    }

    /**
     * 技能数据面绑定（装配收拢——子 agent 执行面/仓储/物化器三参收拢为一）。
     *
     * @param subAgents skill_invoke 的子 agent 执行面（null = 只支持 inline）
     * @param skillStore agent_skills 仓储（null = 不直写）
     * @param materializer 技能物化器（null = 不登记标记）
     */
    public record SkillDataPlane(
            DaSkillTools.SubAgentRunner subAgents,
            com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
            com.openjiuwen.da.skill.DaSkillMaterializer materializer) {
    }

    /**
     * 构造技能工具清单（带数据面绑定——Hub 安装直写仓储、装载登记受管标记）。
     *
     * @param manager 技能注册表
     * @param skillsRoot 本地技能目录
     * @param hub 技能中心访问面
     * @param dataPlane 技能数据面绑定（子 agent 面/仓储/物化器）
     * @return 工具清单
     */
    public static List<Tool> tools(final SkillManager manager, final Path skillsRoot,
            final SkillHubRuntimeProvider hub, final SkillDataPlane dataPlane) {
        List<Tool> mounted = new ArrayList<>();
        mounted.add(new DaSkillTools.SkillSearchTool(manager));
        mounted.add(new DaSkillTools.ListSkillsTool(manager));
        mounted.add(new DaSkillTools.SkillInvokeTool(manager, dataPlane.subAgents()));
        if (skillsRoot != null) {
            mounted.add(new DaSkillTools.SkillCreateTool(manager, skillsRoot));
            mounted.add(new DaSkillTools.SkillUpdateTool(manager, skillsRoot));
            mounted.add(new DaSkillTools.SkillDeleteTool(manager, skillsRoot,
                    dataPlane.skillStore()));
            mounted.add(new DaSkillHubTools.SkillHubSearchTool(hub));
            mounted.add(new DaSkillHubTools.SkillHubInstallTool(hub, manager, skillsRoot,
                dataPlane.skillStore(), dataPlane.materializer()));
        }
        return List.copyOf(mounted);
    }

    /**
     * 上架技能工具（带数据面绑定——Hub 装载登记、仓储直写）。开关门禁（embedded-tools.enabled）
     * 由调用方负责。
     *
     * <p>缺席语义：core 的技能子系统按需懒建且依赖沙箱通道（sysOperationId
     * 缺席时懒建直接返回）——注册表不可得时整族不上架并留痕，不阻断宿主启动。</p>
     *
     * @param agent 目标 DeepAgent
     * @param skillsRoot 技能目录（null = 只上架检索三件）
     * @param hub 技能中心访问面（null = 中心两件降级报错）
     * @param dataPlane 技能数据面绑定（子 agent 面/仓储/物化器）
     * @param registrationTimeoutSeconds 同步等待 core 技能注册的上限（秒，#472 整改）
     * @return 实际上架的工具清单（装配日志对账用）
     */
    public static List<Tool> attach(final DeepAgent agent, final Path skillsRoot,
            final SkillHubRuntimeProvider hub, final SkillDataPlane dataPlane,
            final long registrationTimeoutSeconds) {
        BaseAgent core = agent.getAgent();
        preferReadFileSkillPrompt();
        bridgeSkillSubsystem(core, skillsRoot, registrationTimeoutSeconds);
        detachCoreSkillMetaTool(core);
        if (core.getSkillUtil() == null || core.getSkillUtil().getSkillManager() == null) {
            LOGGER.warn("skill subsystem unavailable (bridge inapplicable - core agent config "
                    + "is not the expected type) - skill tools not mounted");
            return List.of();
        }
        SkillManager manager = core.getSkillUtil().getSkillManager();
        List<Tool> mounted = tools(manager, skillsRoot, hub, dataPlane);
        for (Tool tool : mounted) {
            ToolMount.mount(core, tool);
        }
        return mounted;
    }

    /**
     * 技能子系统桥接（官方示例模式：宿主装配责任）——core 装配不代劳传播
     * sysOperationId（null 时 registerSkill 静默空转、SkillUtil 恒 null，官方
     * skillhub-runtime-demo 示例明示此为宿主责任）：set 通道卡 id 后经
     * registerSkill 触发懒建。幂等（懒建有锁与判空守卫；core 未来补传播时
     * 同值 set 无害）。刷新机制：本桥接随每次任务 agent 装配执行，注册即重扫技能目录——
     * 物化晚于某次装配完成的技能，于下一任务装配时可见（#472 验收条件 3 的时序形态）。
     *
     * @param core 目标 core agent（getConfig 需为 ReActAgentConfig）
     * @param skillsRoot 技能目录（注册触发懒建；目录可为空）
     * @param timeoutSeconds 同步等待注册完成的上限（秒）
     */
    private static void bridgeSkillSubsystem(final BaseAgent core, final Path skillsRoot,
            final long timeoutSeconds) {
        if (core.getSkillUtil() != null) {
            return;
        }
        Object config = core.getConfig();
        if (!(config instanceof com.openjiuwen.core.singleagent.agents.ReActAgentConfig reactConfig)) {
            return;
        }
        if (reactConfig.getSysOperationId() == null || reactConfig.getSysOperationId().isBlank()) {
            reactConfig.setSysOperationId(SYSOP_ID);
        }
        // 技能目录在引擎本地：执行通道是沙箱时，注册期间换成本地通道读技能文件（调用期 LocalSysOpFallback
        // 同一做法），不然去沙箱里找技能目录，注册失败；注册完换回执行通道
        String executionId = reactConfig.getSysOperationId();
        var execution = com.openjiuwen.core.runner.Runner.resourceMgr().getSysOperation(executionId);
        boolean isSandbox = execution != null && execution.getMode() == com.openjiuwen.core.sysop.OperationMode.SANDBOX;
        if (isSandbox) {
            reactConfig.setSysOperationId(localSkillMetadataChannel());
        }
        try {
            // #472 第一步：异步注册结果必须处理——此前丢弃 CompletionStage，future 内的失败
            // （sysop 通道解析、FS 扫描拒绝）全部无痕。有界等待：LOCAL sysop 扫本地目录很快，
            // SANDBOX 模式经网络网关、无界等待会挂死 per-task 装配线程；等待同时消除「注册
            // 未完成即查 SkillUtil 判空」的装配期竞态；失败落 WARN 带栈——确切原因由栈揭示后定第二步
            Boolean registered = core.registerSkill(skillsRoot.toString()).toCompletableFuture()
                    .get(timeoutSeconds, TimeUnit.SECONDS);
            if (!Boolean.TRUE.equals(registered)) {
                LOGGER.warn("skill subsystem registration returned false skillsRoot={}", skillsRoot);
            }
            // core 按目录名登记；中文名技能的物化目录是安全化的名字，改用行原名登记
            if (core.getSkillUtil() != null) {
                com.openjiuwen.da.skill.DaSkillMaterializer.adoptOriginalNames(
                        core.getSkillUtil().getSkillManager());
            }
        } catch (TimeoutException ex) {
            LOGGER.warn("skill subsystem registration timed out after {}s skillsRoot={}", timeoutSeconds,
                    skillsRoot);
        } catch (ExecutionException ex) {
            LOGGER.warn("skill subsystem registration failed skillsRoot={}", skillsRoot,
                    ex.getCause() == null ? ex : ex.getCause());
        } catch (InterruptedException ex) {
            // 中断由业务层协作处理（G.CON.10 不重置中断位）：等待被打断只留痕，装配不带技能族继续
            LOGGER.warn("skill subsystem registration interrupted skillsRoot={}", skillsRoot);
        } catch (IllegalStateException | IllegalArgumentException ex) {
            LOGGER.warn("skill subsystem bridge failed: {}", ex.getMessage());
        } finally {
            if (isSandbox) {
                reactConfig.setSysOperationId(executionId);
            }
        }
    }

    /**
     * 读技能目录用的本地通道（执行通道是沙箱时用；首次用时登记）。
     *
     * @return 本地通道 id
     */
    static synchronized String localSkillMetadataChannel() {
        var resources = com.openjiuwen.core.runner.Runner.resourceMgr();
        if (resources.getSysOperation(SKILL_METADATA_SYSOP_ID) == null) {
            resources.addSysOperation(com.openjiuwen.core.sysop.SysOperationCard.builder()
                    .id(SKILL_METADATA_SYSOP_ID).name(SKILL_METADATA_SYSOP_ID)
                    .mode(com.openjiuwen.core.sysop.OperationMode.LOCAL)
                    .workConfig(com.openjiuwen.core.sysop.config.LocalWorkConfig.builder()
                            .workDir(Path.of("").toAbsolutePath().normalize().toString()).build())
                    .build());
        }
        return SKILL_METADATA_SYSOP_ID;
    }

    /**
     * 摘掉 core 顺带挂的技能元工具 skill_tool（core develop f40c2577 起，issue 196）：BaseAgent.registerSkill
     * 成功后会给 agent 挂一个 skill_tool。它按无状态工具只在全局资源表登记第一个 agent 的实例，per-Task 下后建的
     * agent 调它查的是第一个 agent 的技能表，读不到后来登记的技能；它也不在 DA 权限名单里（缺省 ask）。DA 读技能
     * 走自己的 skill_invoke，这里只从本 agent 的工具表摘掉（旧 core 没有这个工具，摘除是空操作）。
     *
     * @param core 目标 core agent
     */
    static void detachCoreSkillMetaTool(final BaseAgent core) {
        if (core.getAbilityManager().getTools().containsKey(CORE_SKILL_META_TOOL)) {
            core.getAbilityManager().remove(CORE_SKILL_META_TOOL);
        }
    }

    /**
     * 技能提示段沿用 read_file 读 SKILL.md 的写法：core develop f40c2577 起缺省改为“用 skill_tool 元工具按需读取”，
     * 而 DA 摘掉了 skill_tool。core 在每个 agent 建技能子系统时读一次系统属性 / 环境变量，部署显式设置过就不覆盖。
     */
    static void preferReadFileSkillPrompt() {
        if (System.getProperty(PROP_SKILL_ON_DEMAND_LOADING) == null
                && System.getenv(ENV_SKILL_ON_DEMAND_LOADING) == null) {
            System.setProperty(PROP_SKILL_ON_DEMAND_LOADING, "false");
        }
    }
}
