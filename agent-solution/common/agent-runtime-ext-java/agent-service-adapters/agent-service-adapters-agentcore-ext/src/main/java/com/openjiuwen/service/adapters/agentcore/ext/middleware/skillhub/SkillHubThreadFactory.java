/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ThreadFactory;

/**
 * 技能中心后台线程的统一工厂。
 *
 * <p>本中间件的所有执行器都通过它取线程，以保证三件事：线程是守护线程，不会阻止 JVM 退出；
 * 每个线程都注册了未捕获异常处理器（G.CON.08），异常落进日志而不是被默认处理器打到标准错误
 * 后丢失；线程名带 {@code skillhub-} 前缀，便于在线程转储里定位归属。集中创建也便于满足
 * G.CON.12 对线程资源受控创建的要求。</p>
 *
 * <p>处理器只记录线程名与异常摘要，不记录异常消息之外的上下文，避免凭据或预签名地址进入日志。</p>
 *
 * @since 2026-10-26
 */
public final class SkillHubThreadFactory implements ThreadFactory {
    private static final Logger LOG = LoggerFactory.getLogger(SkillHubThreadFactory.class);

    private final String threadName;

    /**
     * 构造一个命名线程工厂。
     *
     * @param threadName 线程名，建议以 {@code skillhub-} 开头
     */
    public SkillHubThreadFactory(String threadName) {
        this.threadName = threadName;
    }

    /**
     * 创建一个守护线程，并注册未捕获异常处理器。
     *
     * @param task 线程要执行的任务
     * @return 尚未启动的守护线程
     */
    @Override
    public Thread newThread(Runnable task) {
        Thread thread = new Thread(task, threadName);
        thread.setDaemon(true);
        thread.setUncaughtExceptionHandler((failed, error) -> LOG.error(
                "SkillHub background thread died on an uncaught exception thread={} reason={}",
                failed.getName(), error.toString()));
        return thread;
    }
}
