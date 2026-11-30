/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import com.openjiuwen.da.ownstore.DaAgentSchemaInitializer;
import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.ownstore.DaAgentTeamRepo;
import com.openjiuwen.da.ownstore.DaReportRepo;
import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowLogRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.da.record.DaChunkEventMapper;
import com.openjiuwen.da.record.DaExecutionRecordWriter;
import com.openjiuwen.da.record.DaRecordCounters;
import com.openjiuwen.da.record.DaRecordingObserverFactory;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.da.team.DaTeamBlueprintCompiler;
import com.openjiuwen.da.team.DaTeamExecutionService;
import com.openjiuwen.da.todos.DaOwnDataSourceBridge;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * 数据面自动装配（FEAT-069 §4.1）——第 4 个自动装配：agent 账号读写
 * 数据源在场时的写机制／todos 接线／团队通道／对账装配总入口。
 *
 * <p>数据源（deepanalyze.data.pg）是一切的前提：未启用时本装配整体
 * 空转（除 DaRecordProperties 注册外零 bean），宿主行为与未引入本特性
 * 一致（§6.4 Gating）。</p>
 *
 * @since 0.1.4
 */
@AutoConfiguration(after = DaCompatAutoConfiguration.class)
@EnableConfigurationProperties({DaRecordProperties.class, DaProvidersProperties.class})
public class DaDataPlaneAutoConfiguration {
    /** 优雅排空时限（毫秒）。 */
    static final long SHUTDOWN_DRAIN_MS = 5000L;

    /**
     * 桥标记类型（bean 存在性即注入完成——无实例语义）。
     */
    public static final class DaOwnDataSourceBridgeMarker {
    }

    /**
     * 报告通道支撑（装配点经 support 装饰 SessionOutputChannel）。
     */
    public record DaReportChannelSupport(com.openjiuwen.da.ownstore.DaReportRepo reportRepo) {
    }

    /**
     * schema 初始化器（启动期幂等 DDL＋FK 校验＋僵尸收口）。
     *
     * @param daSharedPgDataSource agent 账号读写数据源
     * @return 初始化器
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaAgentSchemaInitializer daAgentSchemaInitializer(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource) {
        DaAgentSchemaInitializer initializer = new DaAgentSchemaInitializer(daSharedPgDataSource);
        initializer.initialize();
        return initializer;
    }

    /**
     * 记录写者（分级降级双通道）。
     *
     * @param daSharedPgDataSource 数据源
     * @param recordProperties 写机制配置
     * @return 写者
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "deepanalyze.record", name = "enabled", havingValue = "true", matchIfMissing = true)
    DaExecutionRecordWriter daExecutionRecordWriter(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource,
            DaRecordProperties recordProperties) {
        return new DaExecutionRecordWriter(new DaWorkflowLogRepo(daSharedPgDataSource),
                new DaRecordCounters(), new DaExecutionRecordWriter.Limits(
                        recordProperties.getQueueCapacity(),
                        recordProperties.getProtectedQueueCapacity(),
                        recordProperties.getFlushBatchSize(),
                        recordProperties.getFlushIntervalMs()));
    }

    /**
     * 记录装饰工厂（Handler 出口包装；metadata 键经 DaRunParamMapper 常量）。
     *
     * @param daSharedPgDataSource 数据源
     * @param writer 记录写者
     * @param recordProperties 写机制配置（会话记忆开关）
     * @param skillStore 技能仓储
     * @return 工厂
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
            prefix = "deepanalyze.record", name = "enabled", havingValue = "true", matchIfMissing = true)
    DaRecordingObserverFactory daRecordingObserverFactory(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource,
            DaExecutionRecordWriter writer, DaRecordProperties recordProperties,
            DaAgentSkillStore skillStore) {
        return new DaRecordingObserverFactory(writer, new DaChunkEventMapper(),
                new DaWorkflowRepo(daSharedPgDataSource), new DaSessionMemoryRepo(daSharedPgDataSource),
                skillStore,
                recordProperties.isSessionMemoryEnabled(),
                com.openjiuwen.da.compat.DaRunParamMapper.META_TENANT_ID,
                com.openjiuwen.da.compat.DaRunParamMapper.META_TASK_ID);
    }

    /**
     * 团队执行服务。
     *
     * @param daSharedPgDataSource 数据源
     * @param writers 记录写者（记录机制关闭时缺席）
     * @param engineProperties 引擎配置（成员工厂与工作流并行度来源）
     * @return 团队执行服务
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaTeamExecutionService daTeamExecutionService(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource,
            org.springframework.beans.factory.ObjectProvider<DaExecutionRecordWriter> writers,
            com.openjiuwen.da.config.DaProperties engineProperties) {
        DaExecutionRecordWriter writer = writers.getIfAvailable();
        com.openjiuwen.da.workflow.DaWorkflowRunner runner = new com.openjiuwen.da.workflow.DaWorkflowRunner(
                com.openjiuwen.da.workflow.DaWorkflowRunner.defaultMemberFactory(engineProperties),
                engineProperties.getWorkflow().getParallelism());
        return new DaTeamExecutionService(new DaAgentTeamRepo(daSharedPgDataSource),
                new DaTeamBlueprintCompiler(), runner, writer, new DaWorkflowRepo(daSharedPgDataSource));
    }

    /**
     * 技能物化器＋启动全量对账（物化即生效的 Restart 语义——重启后首任务
     * 即按物化全集生效）。
     *
     * @param daSharedPgDataSource 数据源
     * @param skillProperties 技能配置（local-fallback-dir 经 DaEngine 消费面）
     * @param skillStore 技能仓储
     * @return 物化器
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaSkillMaterializer daSkillMaterializer(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource,
            com.openjiuwen.da.config.DaProperties skillProperties,
            DaAgentSkillStore skillStore) {
        DaSkillMaterializer materializer = new DaSkillMaterializer(
                java.nio.file.Path.of(skillProperties.getSkills().getLocalFallbackDir()
                        .isBlank() ? "skills" : skillProperties.getSkills().getLocalFallbackDir()),
                skillStore);
        materializer.reconcileAll();
        return materializer;
    }

    /**
     * 技能仓储 bean（对账与遥测共用）。
     *
     * @param daSharedPgDataSource 数据源
     * @return 仓储
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaAgentSkillStore daAgentSkillStore(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource) {
        return new DaAgentSkillStore(daSharedPgDataSource);
    }

    /**
     * 静态桥注入（todos SPI 的数据源交接——在一切可能消费它的 bean 之前）。
     *
     * @param daSharedPgDataSource 数据源
     * @return 桥标记（无实例语义）
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaOwnDataSourceBridgeMarker daOwnDataSourceBridgeMarker(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource) {
        DaOwnDataSourceBridge.inject(daSharedPgDataSource);
        return new DaOwnDataSourceBridgeMarker();
    }

    /**
     * 保留期自洁器（fixedDelay 节拍随 purge-interval-ms；record.enabled
     * 门控 agent_todos 分支）。
     *
     * @param daSharedPgDataSource 数据源
     * @param recordProperties 写机制配置
     * @return 自洁器
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    com.openjiuwen.da.record.DaRetentionPurger daRetentionPurger(
            com.zaxxer.hikari.HikariDataSource daSharedPgDataSource,
            DaRecordProperties recordProperties) {
        return new com.openjiuwen.da.record.DaRetentionPurger(
                new com.openjiuwen.da.ownstore.DaWorkflowRepo(daSharedPgDataSource),
                new com.openjiuwen.da.ownstore.DaReportRepo(daSharedPgDataSource),
                new com.openjiuwen.da.ownstore.DaSessionMemoryRepo(daSharedPgDataSource),
                daSharedPgDataSource, recordProperties.getRetentionDays(), recordProperties.isEnabled());
    }

    /**
     * 保留期自洁调度（@Scheduled 不在自动装配类内生效——经 ScheduledExecutorService
     * 自管节拍，随 JVM 关停；retention-days ≤0 关闭时不起 no-op 定时器，
     * 「是否关闭」的判据权威在 purge 内部短路，装配面只做诚实的不空转）。
     *
     * @param purger 自洁器
     * @param recordProperties 配置
     * @return 调度器句柄（DisposableBean 关停；关闭态返回空操作句柄）
     */
    @Bean
    @ConditionalOnBean(com.openjiuwen.da.record.DaRetentionPurger.class)
    DisposableBean daRetentionPurgeScheduler(com.openjiuwen.da.record.DaRetentionPurger purger,
            DaRecordProperties recordProperties) {
        if (recordProperties.getRetentionDays() <= 0) {
            return () -> {
                // 关闭态：无定时器可关（purge 内部同判据短路——单源不破）
            };
        }
        java.util.concurrent.ScheduledExecutorService scheduler =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        scheduler.scheduleWithFixedDelay(
                guardedRound("da-retention-purger", purger::purge),
                recordProperties.getPurgeIntervalMs(),
                recordProperties.getPurgeIntervalMs(), java.util.concurrent.TimeUnit.MILLISECONDS);
        return scheduler::shutdownNow;
    }

    /**
     * 技能物化周期对账（启动全量在 materializer bean 内已执行；周期增量
     * 按 skills-sync-interval-ms 节拍）。
     *
     * @param materializer 物化器
     * @param recordProperties 配置
     * @return 调度器句柄（DisposableBean 关停）
     */
    @Bean
    @ConditionalOnBean(DaSkillMaterializer.class)
    DisposableBean daSkillSyncScheduler(DaSkillMaterializer materializer,
            DaRecordProperties recordProperties) {
        java.util.concurrent.ScheduledExecutorService scheduler =
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        // mark 初值＝启动全量对账开始时刻（材料化器构造时锚定——bean 创建
        // 与调度器之间的毫秒窗口不再漏行）
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> mark =
                new java.util.concurrent.atomic.AtomicReference<>(materializer.startupMark());
        scheduler.scheduleWithFixedDelay(
                guardedRound("da-skill-sync", () -> {
                    // 水位仅在轮成功后推进到**轮首**时刻：轮末取值会让轮时长
                    // 静默消耗 30s 重叠窗（成功拍查询后体超 30s 时拍中更新行
                    // 被永久漏读——退化 DB 环境正是轮变慢的环境）；轮首＋
                    // 重叠窗无条件覆盖拍中更新且重读幂等
                    java.time.Instant roundStart = java.time.Instant.now();
                    java.time.Instant roundMark = mark.get();
                    materializer.reconcileSince(roundMark);
                    // 正常返回即成功（失败经异常逃逸 guardedRound——mark 不动，
                    // 下拍幂等重读）；无哨兵契约，不设负值守卫
                    mark.compareAndSet(roundMark, roundStart);
                }),
                recordProperties.getSkillsSyncIntervalMs(), recordProperties.getSkillsSyncIntervalMs(),
                java.util.concurrent.TimeUnit.MILLISECONDS);
        return scheduler::shutdownNow;
    }

    /**
     * 调度轮守卫：任务异常经 FutureTask 桥封装为 ExecutionException 后记
     * WARN——保住 scheduleWithFixedDelay 的「抛异常即停摆」契约（任意
     * Throwable 含 Error 均被捕获，后续轮次继续），捕获面不落基类。
     *
     * @param loggerName 日志名
     * @param round 调度轮任务
     * @return 守卫后的任务
     */
    private static Runnable guardedRound(final String loggerName, final Runnable round) {
        return () -> {
            java.util.concurrent.FutureTask<Void> bridge =
                    new java.util.concurrent.FutureTask<>(round, null);
            bridge.run();
            try {
                bridge.get();
            } catch (java.util.concurrent.ExecutionException ex) {
                org.slf4j.LoggerFactory.getLogger(loggerName).warn("scheduled round failed", ex);
            } catch (InterruptedException ex) {
                // 关停催排：收口退出（不恢复中断标志——不消费返回值）
            }
        };
    }

    /**
     * 记录写者的关停钩（DisposableBean——JVM 优雅关停时带 deadline 排空）。
     *
     * @param writer 记录写者
     * @return 关停钩
     */
    @Bean
    @ConditionalOnBean(DaExecutionRecordWriter.class)
    DisposableBean daRecordWriterShutdownHook(DaExecutionRecordWriter writer) {
        return () -> writer.shutdown(SHUTDOWN_DRAIN_MS);
    }

    /**
     * 报告落库通道装饰器（DaEmbeddedTools 两个 attach 调用点共用——经
     * DaEngineConfiguration/DaAgentFactory 装配时取本 bean 包装）。
     *
     * @param daSharedPgDataSource 数据源
     * @return 通道装饰说明（实际包装在装配点经 DaReportRecordingChannel 构造）
     */
    @Bean
    @ConditionalOnBean(name = "daSharedPgDataSource")
    DaReportChannelSupport daReportChannelSupport(com.zaxxer.hikari.HikariDataSource daSharedPgDataSource) {
        return new DaReportChannelSupport(new DaReportRepo(daSharedPgDataSource));
    }
}
