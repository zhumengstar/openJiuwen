/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.runner;

import com.openjiuwen.studio.dsl.multiagent.model.MultiAgentReasonCode;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * Single-thread run space polling {@link StandaloneRunner#processNext()} (L2 §4.4/D2, Python
 * {@code core/runner/agent_run_space.py:AgentRunSpace}).
 *
 * <p>Like the Python oracle the pump swallows per-iteration failures (log-only, wrapped as
 * {@code MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR}) so a bad envelope cannot kill the loop.</p>
 *
 * @since 0.1.1
 */
public class AgentRunSpace {
    private static final Logger LOG = Logger.getLogger(AgentRunSpace.class.getName());
    private static final AtomicLong SPACE_IDS = new AtomicLong();

    private final StandaloneRunner runner;
    private final ExecutorService executor;
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private volatile Future<?> pumpFuture;

    /**
     * Constructor — creates the single-thread executor; the pump starts via {@link #start()}
     * (Python schedules {@code _run} from the constructor).
     *
     * @param runner runner to poll
     * @since 0.1.1
     */
    public AgentRunSpace(StandaloneRunner runner) {
        this.runner = runner;
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "agent-run-space-" + SPACE_IDS.incrementAndGet());
            thread.setDaemon(true);
            thread.setUncaughtExceptionHandler((t, e) ->
                    LOG.severe("Uncaught exception in run space thread " + t.getName() + ": " + e));
            return thread;
        });
    }

    /**
     * Starts the pump loop (called by {@code StandaloneRunner#start}).
     *
     * @since 0.1.1
     */
    public void start() {
        pumpFuture = executor.submit(this::runPump);
    }

    /**
     * Python {@code stop} parity — sets the stop flag, shuts the queue down (waking the pump via
     * the sentinel) and cancels the pump task. Failures map to the {@code MULTI_AGENT_RUN_SPACE_*}
     * reasons and are logged, never propagated.
     *
     * @since 0.1.1
     */
    public void stop() {
        stopped.set(true);
        try {
            runner.messageQueue().shutdown();
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOG.warning(MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_SHUTDOWN_QUEUE_ERROR.format(
                    e.getMessage()));
        }
        Future<?> future = pumpFuture;
        if (future != null && !future.isDone()) {
            try {
                future.cancel(true);
            } catch (IllegalStateException | IllegalArgumentException e) {
                LOG.warning(MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_STOP_TASK_ERROR.format(e.getMessage()));
            }
        }
        executor.shutdownNow();
    }

    @SuppressWarnings("java:S2221") // C4 最后兜底：RuntimeException 不能杀死泵线程（见 catch 注释）
    private void runPump() {
        while (!stopped.get()) {
            try {
                ProcessResult result = runner.processNext();
                if (result.status() == ProcessStatus.NO_MESSAGES) {
                    // M-12 已知偏差:oracle 仅记日志、靠 run space 自身 stop 标志退出
                    // (agent_run_space.py:92-108);Java 泵与 runner stop 联动提前退出,
                    // 生产路径等价(哨兵仅由 shutdown() 投递)
                    LOG.info("received shutdown sentinel from receive_queue, runner is stopped");
                    break;
                }
                if (result.status() == ProcessStatus.INTERRUPTED) {
                    // M-12 已知偏差:oracle 仅记日志、靠 run space 自身 stop 标志退出
                    // (agent_run_space.py:92-108);Java 泵与 runner stop 联动提前退出,
                    // 生产路径等价(哨兵仅由 shutdown() 投递)
                    LOG.fine("Runner has been stopped");
                    break;
                }
                if (result.status() == ProcessStatus.ERROR) {
                    LOG.warning("AgentRunSpace process error: " + result.errorMessage());
                }
            } catch (RuntimeException e) {
                // C4: 最后一层兜底 — 任何非预期 RuntimeException（ClassCastException/UOE/...）
                // 都不能杀死泵线程；记录后继续消费队列，与 javadoc "a bad envelope cannot
                // kill the loop" 一致。日志带稳定类别名 + 数值码 + 原始异常 detail（issue #241）。
                LOG.warning(MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR.name()
                        + " [" + MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR.reasonCode() + "] "
                        + MultiAgentReasonCode.MULTI_AGENT_RUN_SPACE_EXECUTION_ERROR.format(e.toString()));
            }
        }
    }
}
