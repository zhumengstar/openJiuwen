/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import com.openjiuwen.da.autoconfigure.DaDataPlaneAutoConfiguration.DaReportChannelSupport;
import com.openjiuwen.da.autoconfigure.DaRecordProperties;
import com.openjiuwen.da.config.DaInitResult;
import com.openjiuwen.da.factory.DaAgentFactory;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.record.DaExecutionRecordWriter;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Lazy;

/**
 * DaAgentFactory 自动装配：注册 AgentFactory Bean 以启用 DFX-002 per-Task Agent 模式。
 *
 * <p>激活条件（EDP 先例）：AgentFactory 类在 classpath（ext 含并发支持）、
 * DaInitResult Bean 可用、无其他 AgentFactory Bean。
 * ext 的 ConcurrencyAutoConfiguration 以 @ConditionalOnBean(AgentFactory) 命中后生效 per-Task 支撑；
 * 条件不满足时静默回退单例模式。</p>
 *
 * @since 0.1.1
 */
@AutoConfiguration
@ConditionalOnClass(name = "com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentFactory")
public class DaAgentFactoryAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaAgentFactoryAutoConfiguration.class);

    /**
     * 工厂装配输入组聚合 bean（daAgentFactory 参数收拢）。
     *
     * @param daProperties DA 宿主配置
     * @param daTaskBoard 委托任务板
     * @return 装配输入组
     */
    @Bean
    FactoryInputs daFactoryInputs(com.openjiuwen.da.config.DaProperties daProperties,
            com.openjiuwen.da.workflow.DaTaskBoard daTaskBoard) {
        return new FactoryInputs(daProperties, daTaskBoard);
    }

    /**
     * 数据面依赖组聚合 bean（daAgentFactory 参数收拢）。
     *
     * @param reportSupport 报告通道支撑
     * @param recordWriters 记录写者
     * @param recordProps 记录配置
     * @param skillStores 技能仓储
     * @param materializers 技能物化器
     * @return 依赖组
     */
    @Bean
    DataPlaneProviders daDataPlaneProviders(
            ObjectProvider<DaReportChannelSupport> reportSupport,
            ObjectProvider<DaExecutionRecordWriter> recordWriters,
            ObjectProvider<DaRecordProperties> recordProps,
            ObjectProvider<DaAgentSkillStore> skillStores,
            ObjectProvider<DaSkillMaterializer> materializers) {
        return new DataPlaneProviders(reportSupport, recordWriters, recordProps,
                skillStores, materializers);
    }

    /**
     * 注册 per-Task Agent 工厂。
     *
     * @param initResult 单例初始化产物（@Lazy 打破与 Handler Bean 的循环依赖）
     * @param isLoopGuardEnabled 循环收敛护栏开关（DaLoopGuardRail 挂载门控）
     * @param inputs 工厂装配输入组（宿主配置＋委托任务板）
     * @param dataPlane 数据面依赖组（FEAT-069）
     * @return AgentFactory Bean
     */
    @Bean
    @ConditionalOnMissingBean(AgentFactory.class)
    @ConditionalOnBean(DaInitResult.class)
    AgentFactory daAgentFactory(@Lazy DaInitResult initResult,
            @Value("${deepanalyze.loop-guard.enabled:true}") boolean isLoopGuardEnabled,
            FactoryInputs inputs,
            DataPlaneProviders dataPlane) {
        LOGGER.info("DFX-002: registering DaAgentFactory for per-Task Agent mode agentId={}",
                initResult.getAgentCard().getId());
        retireTemplateRails(initResult);
        com.openjiuwen.da.workflow.DaWorkflowRunner workflowRunner = new com.openjiuwen.da.workflow.DaWorkflowRunner(
                com.openjiuwen.da.workflow.DaWorkflowRunner.defaultMemberFactory(inputs.daProperties()),
                inputs.daProperties().getWorkflow().getParallelism(),
                inputs.daProperties().getWorkflow().getRunTimeoutSeconds());
        java.util.function.Function<String, String> delegate =
                com.openjiuwen.da.workflow.DaWorkflowRunner.delegateExecutor(inputs.daProperties());
        return new DaAgentFactory(initResult, isLoopGuardEnabled,
                inputs.daProperties().getWorkflow().isEnabled(), workflowRunner, inputs.daTaskBoard(), delegate,
                inputs.daProperties(),
                com.openjiuwen.da.record.DaReportChannelDecorator.of(
                        reportSupportReportRepo(dataPlane.reportSupport()).orElse(null),
                        dataPlane.recordWriters().getIfAvailable(),
                        dataPlane.recordProps().getIfAvailable(
                                com.openjiuwen.da.autoconfigure.DaRecordProperties::new).isReportsEnabled()),
                dataPlane.skillStores().getIfAvailable(), dataPlane.materializers());
    }

    private java.util.Optional<com.openjiuwen.da.ownstore.DaReportRepo> reportSupportReportRepo(
            ObjectProvider<DaReportChannelSupport> provider) {
        return java.util.Optional.ofNullable(provider.getIfAvailable())
                .map(DaReportChannelSupport::reportRepo);
    }

    /**
     * per-Task 模式下注销单例模板 agent 的全部 rail。
     *
     * <p>单例在该模式下只作模板与 Handler 宿主、从不执行；core 0.1.17 起回调按
     * {@code agentId_事件} 在 Runner 全局框架里触发，单例与 per-Task 实例同 id，单例上的 rail
     * （循环护栏、工具上下文、权限中断等）会在每个任务里再触发一遍。</p>
     *
     * @param initResult 单例初始化产物
     */
    private static void retireTemplateRails(DaInitResult initResult) {
        com.openjiuwen.core.singleagent.BaseAgent template = initResult.getDeepAgent().getAgent();
        template.getAgentCallbackManager().unregisterAllRails(template).toCompletableFuture().join();
        LOGGER.info("DFX-002: template agent rails unregistered (per-Task instances own their rails)");
    }

    /**
     * 数据面依赖组（daAgentFactory 装配收拢——参数不超过 5）。
     *
     * @param reportSupport 报告通道支撑
     * @param recordWriters 记录写者
     * @param recordProps 记录配置
     * @param skillStores 技能仓储
     * @param materializers 技能物化器
     */
    public record DataPlaneProviders(
            ObjectProvider<DaReportChannelSupport> reportSupport,
            ObjectProvider<DaExecutionRecordWriter> recordWriters,
            ObjectProvider<DaRecordProperties> recordProps,
            ObjectProvider<DaAgentSkillStore> skillStores,
            ObjectProvider<DaSkillMaterializer> materializers) {
    }

    /**
     * 工厂装配输入组（daAgentFactory 参数收拢）。
     *
     * @param daProperties DA 宿主配置（workflow、嵌入工具等开关）
     * @param daTaskBoard 委托任务板 Bean
     */
    public record FactoryInputs(
            com.openjiuwen.da.config.DaProperties daProperties,
            com.openjiuwen.da.workflow.DaTaskBoard daTaskBoard) {
    }
}
