/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * SSE 泵送专用执行器（计划 Phase 3：AgentStreamExecutorConfig）。
 *
 * <p>DeepAgentRuntime.chat 的 subscribeOn 调度器与 SseStreamPump 的帧发送都跑在该池上：
 * core 4 / max 16 / queueCapacity 0（SynchronousQueue——排队意味着用户等不到首字，
 * 不如立即拒绝）/ AbortPolicy。打满时 reactor 把拒绝经 onError 同步送达
 * （ReactorRejectedExecutionException，探针实证不从 subscribe() 抛出），
 * SessionController 在返回 emitter 前识别并转 503 {"detail":"服务繁忙"}。</p>
 *
 * <p>本配置取代 agent 模块 AgentRuntimeConfig 里的 boundedElastic 默认装配
 * （Phase 3a 留下的 TODO(3b)，原 @ConditionalOnMissingBean 默认 bean 已删除——
 * 普通 @Configuration 间的条件评估顺序不可靠，直接移除更稳）。</p>
 *
 * @since 0.1.0
 */
@Configuration
public class AgentStreamExecutorConfig {
    /**
     * agentStreamExecutor.
     *
     * @return result
     */
    @Bean("agentStreamExecutor")
    public ThreadPoolTaskExecutor agentStreamExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);

        // queueCapacity=0 → SynchronousQueue：无排队缓冲，16 路并发打满即拒绝
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("agent-sse-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());

        // 优雅停机：等在飞的 SSE 泵送最多 10s
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }

    /**
     * agentStreamScheduler.
     *
     * @param agentStreamExecutor agentStreamExecutor
     * @return result
     */

    @Bean("agentStreamScheduler")
    public Scheduler agentStreamScheduler(@Qualifier("agentStreamExecutor") ThreadPoolTaskExecutor agentStreamExecutor) {
        return Schedulers.fromExecutor(agentStreamExecutor);
    }
}
