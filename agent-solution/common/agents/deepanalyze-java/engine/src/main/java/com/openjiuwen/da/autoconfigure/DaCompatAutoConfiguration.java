/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.autoconfigure;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.openjiuwen.da.compat.DaAuthProperties;
import com.openjiuwen.da.compat.DaCompatChannel;
import com.openjiuwen.da.compat.DaCompatControl;
import com.openjiuwen.da.compat.DaCompatProperties;
import com.openjiuwen.da.compat.DaDataProperties;
import com.openjiuwen.da.compat.DaHandlerTaskExecutor;
import com.openjiuwen.da.compat.DaMediaStore;
import com.openjiuwen.da.compat.DaProviderTester;
import com.openjiuwen.da.compat.DaServiceAuthFilter;
import com.openjiuwen.da.compat.DaSharedPgRepository;
import com.openjiuwen.da.compat.DaTaskEventBuffer;
import com.openjiuwen.da.compat.DaTaskExecutor;
import com.openjiuwen.da.compat.DaTaskRegistry;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;
import com.openjiuwen.service.spec.spi.AgentHandler;

import com.zaxxer.hikari.HikariDataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * DA 兼容适配层自动装配：事件缓冲、任务注册表、执行桥、任务执行器、
 * 共享 PG 数据面、媒体库访问、provider 探测器、服务间认证过滤器。
 *
 * <p>总开关 deepanalyze.compat.enabled（默认 true）；关闭时整层不装配，
 * 兼容端点（DaCompatController/DaHealthController 同条件扫描）亦不暴露。
 * 执行桥以 {@code @ConditionalOnMissingBean} 允许测试注入脚本化执行器。
 * 宽松属主模式（require-session-binding=false）在装配期输出告警日志。
 * 认证过滤器启用而密钥缺失时 fail-fast；未启用时输出告警（部署面义务见部署手册）。</p>
 *
 * @since 0.1.1
 */
@AutoConfiguration
@ConditionalOnProperty(prefix = "deepanalyze.compat", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties({DaCompatProperties.class, DaAuthProperties.class, DaDataProperties.class})
public class DaCompatAutoConfiguration {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaCompatAutoConfiguration.class);

    /** 工具契约清单（G.MET.01：bean 方法参数收拢，tool-metadata.yaml 装载）。 */
    @Autowired
    private java.util.List<com.openjiuwen.agents.reactrails.toolkit.ToolContract> daToolContracts;

    /** wait-user-answer 等待注册表（G.MET.01：bean 方法参数收拢；ObjectProvider 惰性注入
     *  防止 @Bean daAnswerWaitRegistry() 与本字段在同一配置类形成循环依赖）。 */
    @Autowired
    private ObjectProvider<com.openjiuwen.da.compat.DaAnswerWaitRegistry> daAnswerWaitRegistry;

    /** DaInitResult 提供者（G.MET.01：bean 方法参数收拢）。 */
    @Autowired
    private ObjectProvider<com.openjiuwen.da.config.DaInitResult> daInitResultProvider;

    /**
     * 事件缓冲 Bean（守护 GC 线程随容器销毁关闭）。
     *
     * @param properties 兼容层配置
     * @return 事件缓冲
     */
    @Bean(destroyMethod = "destroy")
    DaTaskEventBuffer daTaskEventBuffer(DaCompatProperties properties) {
        if (!properties.isRequireSessionBinding()) {
            LOGGER.warn("deepanalyze.compat.require-session-binding=false: SSE replay endpoint accepts "
                    + "connections without session binding; transitional mode only, tighten to true "
                    + "once the DA backend forwards sessionId (X-Da-Session-Id)");
        }
        return new DaTaskEventBuffer(properties.getMaxEventsPerTask(), properties.getCompletedTtlMs());
    }

    /**
     * 任务注册表 Bean（取消/状态/任务列表/待答标记的载体）。
     *
     * @param properties 兼容层配置
     * @param authProperties 认证配置（未启用时告警：验收 #15 与部署面以启用为前提）
     * @return 任务注册表
     */
    @Bean
    DaTaskRegistry daTaskRegistry(DaCompatProperties properties, DaAuthProperties authProperties) {
        if (!authProperties.isEnabled()) {
            LOGGER.warn("deepanalyze.auth.enabled=false: /agent/** endpoints accept requests without "
                    + "X-Engine-Secret; enable service auth before exposing beyond trusted network segment");
        }
        return new DaTaskRegistry(properties.getCompletedTtlMs());
    }

    /**
     * 生产执行桥 Bean（复用同一 AgentHandler Bean）。
     *
     * @param handler 容器内唯一 AgentHandler
     * @param teamServices 团队执行服务
     * @return 执行桥
     */
    @Bean
    @ConditionalOnMissingBean(DaTaskExecutor.class)
    DaTaskExecutor daTaskExecutor(AgentHandler handler,
            ObjectProvider<com.openjiuwen.da.team.DaTeamExecutionService> teamServices) {
        return new DaHandlerTaskExecutor(handler,
                teamServices.getIfAvailable());
    }

    /**
     * 文件类型白名单校验器 Bean（issue #367：DA 兼容端点 mediaIds 媒体路径纳入校验）。
     *
     * @param daProperties 宿主配置（安全面文件白名单来源）
     * @return 校验器
     */
    @Bean
    DaFileWhitelistValidator daCompatFileWhitelistValidator(DaProperties daProperties) {
        return new DaFileWhitelistValidator(daProperties.getSecurity().getFileWhitelist());
    }

    /**
     * 服务间认证过滤器（deepanalyze.auth.enabled=true 时启用）。
     *
     * <p>启用而密钥缺失即 fail-fast（防"开了过滤器却放行一切"的假安全态）；
     * 未启用输出告警——验收 #15 与部署面以启用为前提。</p>
     *
     * @param properties 认证配置
     * @return 过滤器注册
     */
    @Bean
    @ConditionalOnProperty(prefix = "deepanalyze.auth", name = "enabled", havingValue = "true")
    FilterRegistrationBean<DaServiceAuthFilter> daServiceAuthFilter(DaAuthProperties properties) {
        if (properties.getEngineSecret() == null || properties.getEngineSecret().isBlank()) {
            throw new IllegalStateException(
                    "deepanalyze.auth.enabled=true but deepanalyze.auth.engine-secret is blank (fail-fast)");
        }
        LOGGER.info("da service auth filter enabled for /agent/** (X-Engine-Secret)");
        FilterRegistrationBean<DaServiceAuthFilter> registration = new FilterRegistrationBean<>(
                new DaServiceAuthFilter(properties.getEngineSecret()));
        registration.addUrlPatterns("/api/agents/*");
        return registration;
    }

    /**
     * 共享 PG 数据源（deepanalyze.data.pg.enabled=true 时启用；agent 账号读写——
     * FEAT-069 写机制与保留读面共用）。
     *
     * <p>会话级 GUC 两项一次注入（TS pool connect 钩子同源）：租户默认 '*'
     * （系统路径放行；请求级收窄见 DaSharedPgRepository.inTenant 事务内 SET LOCAL）
     * 与 statement_timeout（query-timeout-ms 单一配置面——一点覆盖全部
     * ownstore 写路径模板；正值下与读 Repo 的 Statement 级超时同值，
     * <=0 两机制同语义不限时；启动 DDL 经初始化器 SET LOCAL 解除）。</p>
     *
     * @param properties 数据面配置
     * @return 数据源
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "deepanalyze.data.pg", name = "enabled", havingValue = "true")
    HikariDataSource daSharedPgDataSource(DaDataProperties properties) {
        if (properties.getPg().getJdbcUrl() == null || properties.getPg().getJdbcUrl().isBlank()) {
            throw new IllegalStateException(
                    "deepanalyze.data.pg.enabled=true but jdbc-url is blank (fail-fast)");
        }
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(properties.getPg().getJdbcUrl());
        dataSource.setUsername(properties.getPg().getUsername());
        dataSource.setPassword(properties.getPg().getPassword());
        dataSource.setMaximumPoolSize(4);
        dataSource.setPoolName("da-shared-pg");
        int queryTimeoutMs = properties.getPg().getQueryTimeoutMs();
        if (queryTimeoutMs > 0) {
            dataSource.setConnectionInitSql("SELECT set_config('app.current_org', '*', false),"
                    + " set_config('statement_timeout', '" + queryTimeoutMs + "', false)");
        } else {
            dataSource.setConnectionInitSql("SELECT set_config('app.current_org', '*', false)");
        }
        LOGGER.info("da shared PG data plane configured url={}", properties.getPg().getJdbcUrl());
        return dataSource;
    }

    /**
     * 共享 PG Repo Bean。
     *
     * @param daSharedPgDataSource 共享 PG 数据源
     * @param properties 数据面配置
     * @return Repo
     */
    @Bean
    @ConditionalOnProperty(prefix = "deepanalyze.data.pg", name = "enabled", havingValue = "true")
    DaSharedPgRepository daSharedPgRepository(HikariDataSource daSharedPgDataSource, DaDataProperties properties) {
        return new DaSharedPgRepository(daSharedPgDataSource, properties.getPg().getQueryTimeoutMs());
    }

    /**
     * 媒体库访问 Bean（deepanalyze.data.media-dir 配了非空值时启用，见 {@link MediaDirConfigured}）。
     *
     * @param properties 数据面配置
     * @return 媒体库访问
     */
    @Bean
    @Conditional(MediaDirConfigured.class)
    DaMediaStore daMediaStore(DaDataProperties properties) {
        return new DaMediaStore(properties.getMediaDir());
    }

    /**
     * 控制器通道依赖组 Bean。
     *
     * @param buffer 事件缓冲
     * @param registry 任务注册表
     * @param taskExecutor 任务执行桥
     * @param properties 兼容层配置
     * @param objectMapper JSON 序列化
     * @return 通道依赖组
     */
    @Bean
    DaCompatChannel daCompatChannel(DaTaskEventBuffer buffer, DaTaskRegistry registry, DaTaskExecutor taskExecutor,
            DaCompatProperties properties, ObjectMapper objectMapper) {
        return new DaCompatChannel(buffer, registry, taskExecutor, properties, objectMapper,
                daToolContracts);
    }

    /**
     * 用户回答等待注册表（wait-user-answer 与 /answer 配对面，进程内单例）。
     *
     * @return 等待注册表
     */
    @Bean
    com.openjiuwen.da.compat.DaAnswerWaitRegistry daAnswerWaitRegistry() {
        return new com.openjiuwen.da.compat.DaAnswerWaitRegistry();
    }

    /**
     * 仓储依赖组聚合 bean（daCompatControl 参数收拢）。
     *
     * @param pgRepositoryProvider 共享 PG 仓储
     * @param mediaStoreProvider 媒体库
     * @param providersConfigProvider providers 宿主配置
     * @param teamServicesProvider 团队执行服务
     * @return 依赖组
     */
    @Bean
    RepositoryProviders daRepositoryProviders(
            ObjectProvider<DaSharedPgRepository> pgRepositoryProvider,
            ObjectProvider<DaMediaStore> mediaStoreProvider,
            ObjectProvider<com.openjiuwen.da.autoconfigure.DaProvidersProperties> providersConfigProvider,
            ObjectProvider<com.openjiuwen.da.team.DaTeamExecutionService> teamServicesProvider) {
        return new RepositoryProviders(pgRepositoryProvider, mediaStoreProvider,
                providersConfigProvider, teamServicesProvider);
    }

    /**
     * 控制器控制面依赖组 Bean。
     *
     * @param taskExecutorService 任务执行器
     * @param agentManagerProvider per-Task Agent 管理器
     * @param repositoryProviders 仓储依赖组（共享 PG 仓储/媒体库/providers 配置/团队服务聚合）
     * @param fileWhitelistValidator 文件类型白名单校验器
     * @param skillMaterializerProvider 技能物化器（共享 PG 未配置时缺席）
     * @return 控制面依赖组
     */
    @Bean
    DaCompatControl daCompatControl(
            @Qualifier("daCompatTaskExecutorService") ExecutorService taskExecutorService,
            ObjectProvider<AgentInstanceManager> agentManagerProvider,
            RepositoryProviders repositoryProviders,
            DaFileWhitelistValidator fileWhitelistValidator,
            ObjectProvider<com.openjiuwen.da.skill.DaSkillMaterializer> skillMaterializerProvider) {
        return new DaCompatControl(taskExecutorService, agentManagerProvider,
                repositoryProviders.pgRepositoryProvider(),
                repositoryProviders.mediaStoreProvider(), new DaProviderTester(),
                repositoryProviders.providersConfigProvider().getIfAvailable(
                        com.openjiuwen.da.autoconfigure.DaProvidersProperties::new),
                repositoryProviders.teamServicesProvider(),
                fileWhitelistValidator, daAnswerWaitRegistry.getObject(), daInitResultProvider,
                skillMaterializerProvider);
    }

    /**
     * 任务执行器（有界池：fixed 上限 + SynchronousQueue 直接交接 + AbortPolicy 饱和拒绝；
     * 任务为准入后的 fire-and-forget 执行，拒绝映射 503，评审整改）。
     *
     * @param properties 兼容层配置
     * @return 执行器
     */
    @Bean(destroyMethod = "shutdown")
    ExecutorService daCompatTaskExecutorService(DaCompatProperties properties) {
        int capacity = properties.getMaxConcurrentTasks();
        return new ThreadPoolExecutor(capacity, capacity, 60L, TimeUnit.SECONDS,
                new SynchronousQueue<>(), daemonFactory(), new ThreadPoolExecutor.AbortPolicy());
    }

    private ThreadFactory daemonFactory() {
        // 线程经默认工厂产出后在池工厂内定制，注册未捕获异常处理器
        return runnable -> {
            Thread thread = java.util.concurrent.Executors.defaultThreadFactory().newThread(runnable);
            thread.setName("da-compat-task");
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((threadRef, failure) ->
                    LOGGER.error("da compat task thread error: {}", failure.getMessage()));
            return thread;
        };
    }

    /**
     * 仓储依赖组（daCompatControl 装配收拢——参数不超过 5）。
     *
     * @param pgRepositoryProvider 共享 PG 仓储
     * @param mediaStoreProvider 媒体库
     * @param providersConfigProvider providers 宿主配置
     * @param teamServicesProvider 团队执行服务
     */
    public record RepositoryProviders(
            ObjectProvider<DaSharedPgRepository> pgRepositoryProvider,
            ObjectProvider<DaMediaStore> mediaStoreProvider,
            ObjectProvider<com.openjiuwen.da.autoconfigure.DaProvidersProperties> providersConfigProvider,
            ObjectProvider<com.openjiuwen.da.team.DaTeamExecutionService> teamServicesProvider) {
    }

    /**
     * deepanalyze.data.media-dir 配了非空值。application.yml 里这个键恒在（{@code ${DA_DATA_DIR:}}），
     * 没设 DA_DATA_DIR 时是空串；只判“键存在”的话媒体库照样装配、路径落到工作目录，附件一律报找不到，
     * /ready 的 media 还报 up。空串按未配置处理：不装配，附件按设计跳过并告警。
     */
    static final class MediaDirConfigured implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String mediaDir = context.getEnvironment().getProperty("deepanalyze.data.media-dir", "");
            return !mediaDir.isBlank();
        }
    }
}
