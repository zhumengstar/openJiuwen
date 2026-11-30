/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.mvp.runtime.tool.ToolLifecycleRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 工具槽位定时清扫线程（lifecycle MR，2026-09-17）——TTL 唯一删除者的执行方。
 * 
 * <p>背景：!596 方案A 后每会话在 agent-core 全局 ResourceMgr 留 11 个 harness 工具槽位，
 * 叠加 A++ 每章 chNN_* 工具、收集器工具的既有泄漏，lead 长跑注册表只增不减（现靠重启清零）。
 * 同步注销不可行（DeepAgent 流结束 ≠ run 结束，同会话重叠 run 共用槽位——设计文档
 * doc/chapter-sink-session-crosstalk-2026-09-17.md §7.2 终稿），故删除只发生在本清扫线程：
 * 「TTL 内无工具调用 + 会话不忙 + 同一性断言」三重保险后才删，历史任务接着跑不断链。
 * 
 * <p>会话忙碌判定 {@link OrchestratorController#isSessionBusy}（活跃流句柄 + 编排器
 * RUNNING/PAUSED）；TTL/周期配置见 {@link ToolLifecycleRegistry}（-Dtoolcard.sweep.ttl-hours，
 * 默认 6h，≤0 关闭）与本类（-Dtoolcard.sweep.period-minutes，默认 30）。
 *
 * @since v1.0.0
 */
@Component
public class ToolSlotSweeper {
    private static final Logger log = LoggerFactory.getLogger(ToolSlotSweeper.class);

    private final OrchestratorController controller;
    private final AtomicBoolean isStopRequested = new AtomicBoolean(false);
    private final CountDownLatch stopSignal = new CountDownLatch(1);
    private ExecutorService exec;

    public ToolSlotSweeper(OrchestratorController controller) {
        this.controller = controller;
    }

    /**
     * 开始。
     */
    @PostConstruct
    public void start() {
        long periodMin = Long.getLong("toolcard.sweep.period-minutes", 30);
        if (periodMin <= 0) {
            log.info("toolcard.sweep.period-minutes<=0, tool slot sweep not started");
            return;
        }
        // G.CON.12：显式 new ThreadPoolExecutor（模板同 DatabaseConfigController.withTimeout，
        // 工厂保留原线程名/daemon/uncaught handler）；周期语义由 sweepLoop 的
        // CountDownLatch.await(periodMin) 承接，与原 scheduleWithFixedDelay 固定延迟等价
        exec = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), r -> {
                    Thread t = new Thread(r, "tool-slot-sweeper");
                    t.setDaemon(true);
                    t.setUncaughtExceptionHandler((thread, throwable) ->
                            log.error("Tool slot sweeper thread {} terminated", thread.getName(), throwable));
                    return t;
                });
        exec.execute(() -> sweepLoop(periodMin));
        log.info("tool slot sweep started: period {} minutes, TTL {} hours (-Dtoolcard.sweep.ttl-hours overrides)",
                periodMin, Long.getLong("toolcard.sweep.ttl-hours", 6L));
    }

    /**
     * 周期清扫循环（G.CON.12 自 scheduleWithFixedDelay 等价迁移）：首轮延迟与轮间隔均为
     * periodMin、自上轮清扫结束起算（固定延迟语义不变）；stop() 置停止标志 + countDown
     * 立即退出等待，不再扫完剩余周期。
     *
     * @param periodMin 周期分钟数。
     */
    private void sweepLoop(long periodMin) {
        while (!isStopRequested.get()) {
            try {
                if (stopSignal.await(periodMin, TimeUnit.MINUTES)) {
                    break;
                }
            } catch (InterruptedException e) {
                // G.CON.10：不恢复中断位，按停止处理直接退出循环
                log.debug("tool slot sweep loop interrupted, exiting: {}", e.getMessage());
                break;
            }
            if (isStopRequested.get()) {
                break;
            }
            sweepOnce();
        }
        log.info("tool slot sweep loop exited");
    }

    private void sweepOnce() {
        try {
            List<String> removed = ToolLifecycleRegistry.sweep(this::busy);
            if (!removed.isEmpty()) {
                log.info("tool slot sweep: deleted {} timeout slots {}", removed.size(),
                        removed.size() <= 10 ? removed : removed.subList(0, 10) + "…");
            }
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException | SecurityException t) {
            // 边界兜底：定时清扫线程入口，常见运行时异常不得终止调度线程，下轮重试
            log.warn("tool slot sweep exception (retry next round): {}", t.toString());
        }
    }

    /**
     * 忙判定异常按忙处理（保守不删）。 
     *
     * @param sessionId 会话ID。
     * @return 返回处理结果。
     */
    private boolean busy(String sessionId) {
        try {
            return controller.isSessionBusy(sessionId);
        } catch (IllegalStateException | IllegalArgumentException | NullPointerException | SecurityException t) {
            // 边界兜底：调用编排器忙判定失败，按忙处理（保守不删）
            return true;
        }
    }

    /**
     * 停止。
     */
    @PreDestroy
    public void stop() {
        isStopRequested.set(true);
        stopSignal.countDown();
        if (exec != null) {
            // G.CON.12：优雅 shutdown（不中断在途清扫；清扫线程为 daemon，不阻塞 JVM 退出）
            exec.shutdown();
        }
    }
}
