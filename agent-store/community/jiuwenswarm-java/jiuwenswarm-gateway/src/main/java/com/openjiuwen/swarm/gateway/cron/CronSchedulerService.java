/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.cron;

import com.cronutils.model.Cron;
import com.cronutils.model.definition.CronDefinition;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;
import com.cronutils.model.time.ExecutionTime;
import com.openjiuwen.swarm.common.SwarmException;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.e2a.GatewayNormalize;
import com.openjiuwen.swarm.common.schema.EventType;
import com.openjiuwen.swarm.common.schema.Message;
import com.openjiuwen.swarm.common.schema.ReqMethod;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.gateway.message_handler.MessageHandler;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.DoubleSupplier;

import static com.cronutils.model.CronType.QUARTZ;

/**
 * Cron scheduler that maintains a min-heap of scheduled events and runs a single scheduling loop on a daemon thread.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.cron.scheduler.CronSchedulerService}. The scheduler is
 * <b>not</b> a singleton — it is constructed once and injected into the {@link CronController}.
 *
 * <h2>Key mechanisms</h2>
 * <ul>
 *   <li><b>Single scheduling loop</b> — one daemon thread ({@code "cron-scheduler"}) running {@link #loop()}.</li>
 *   <li><b>Min-heap</b> — {@link PriorityQueue} of {@link CronEvent} tuples sorted by {@code (atTs, seq)}.</li>
 *   <li><b>Reload signal</b> — a {@link ReentrantLock} + {@code Condition} (replacing Python's {@code asyncio.Event});
 *       {@link #signalReload()} wakes the loop immediately when events are scheduled or the store changes.</li>
 *   <li><b>Store polling</b> — every {@link #storePollIntervalSeconds} (5s) the loop checks if the cron-jobs JSON
 *       file mtime changed and triggers {@link #reload()} if so.</li>
 *   <li><b>Three event kinds</b> — {@code wake} (start agent run), {@code push} (send/placeholder result),
 *       {@code push_update} (补发 final result after agent finishes).</li>
 *   <li><b>Next-fire computation</b> — uses cron-utils {@link ExecutionTime} (replacing Python's {@code croniter});
 *       7-field Quartz expressions are parsed via {@link CronDefinitionBuilder#instanceDefinitionFor(QUARTZ)}.</li>
 * </ul>
 *
 * <p>Final channel push: every push goes through {@link #pushToTargets} → builds a {@link Message} with
 * {@link EventType#CHAT_FINAL} → {@link MessageHandler#publishRobotMessages(Message)}.
 *
 * @since 0.2.0
 */
public class CronSchedulerService {

    private static final Logger LOG = LoggerFactory.getLogger(CronSchedulerService.class);

    private static final String CRON_CHANNEL_ID = "__cron__";
    private static final double STORE_POLL_INTERVAL_SECONDS = 5.0;

    private static final CronDefinition QUARTZ_DEF = CronDefinitionBuilder.instanceDefinitionFor(QUARTZ);
    private static final CronParser QUARTZ_PARSER = new CronParser(QUARTZ_DEF);

    private final CronJobStore store;
    private final AgentServerClient agentClient;
    private final MessageHandler messageHandler;
    private final DoubleSupplier nowFn;

    private volatile boolean running = false;
    private Thread loopThread;
    private final ReentrantLock reloadLock = new ReentrantLock();
    private final java.util.concurrent.locks.Condition reloadCondition = reloadLock.newCondition();
    private final Map<String, CronJob> jobs = new ConcurrentHashMap<>();
    private final PriorityQueue<CronEvent> events = new PriorityQueue<>(
            Comparator.comparingDouble((CronEvent e) -> e.atTs).thenComparingInt(e -> e.seq));
    private int seq = 0;
    private final Map<String, CronRunState> runs = new ConcurrentHashMap<>();
    private final Map<String, Thread> runTasks = new ConcurrentHashMap<>();
    private double lastStoreMtime = 0.0;
    private final ExecutorService runExecutor = Threads.newCachedDaemonExecutor("cron-run-");

    /**
     * @param store cron job store
     * @param agentClient agent server client
     * @param messageHandler message handler (for publishing robot messages)
     * @since 0.2.0
     */
    public CronSchedulerService(CronJobStore store, AgentServerClient agentClient, MessageHandler messageHandler) {
        this(store, agentClient, messageHandler, System::currentTimeMillis);
    }

    /**
     * @param store cron job store
     * @param agentClient agent server client
     * @param messageHandler message handler
     * @param nowFn epoch-seconds supplier (for testing)
     * @since 0.2.0
     */
    public CronSchedulerService(CronJobStore store, AgentServerClient agentClient, MessageHandler messageHandler,
            DoubleSupplier nowFn) {
        this.store = store;
        this.agentClient = agentClient;
        this.messageHandler = messageHandler;
        this.nowFn = nowFn;
    }

    // Store mtime helpers
    private double getStoreMtime() {
        try {
            return java.nio.file.Files.getLastModifiedTime(store.getPath()).toMillis() / 1000.0;
        } catch (java.io.IOException e) {
            return 0.0;
        }
    }

    private void syncStoreMtime() {
        lastStoreMtime = getStoreMtime();
    }

    /**
     * Check if the store file mtime changed and reload if so.
     *
     * <p>Mirrors Python {@code _check_store_changed}. Returns {@code true} if a reload was triggered.
     */
    private CompletableFuture<Boolean> checkStoreChanged() {
        double mtime = getStoreMtime();
        if (mtime != lastStoreMtime && lastStoreMtime != 0.0) {
            LOG.info("[Cron] store file changed (mtime {} -> {}), reloading", lastStoreMtime, mtime);
            return reload().thenApply(v -> true);
        }
        return CompletableFuture.completedFuture(false);
    }

    // Lifecycle
    /**
     * @return whether the scheduler is running
     * @since 0.2.0
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * Start the scheduler (idempotent).
     *
     * <p>Mirrors Python {@code start}. Sets {@code running=true}, calls {@link #reload()}, and starts the loop on a
     * daemon thread named {@code "cron-scheduler"}.
     *
     * @return future that completes when the scheduler is started
     * @since 0.2.0
     */
    public CompletableFuture<Void> start() {
        if (running) {
            return CompletableFuture.completedFuture(null);
        }
        running = true;
        return reload().thenRun(() -> {
            loopThread = Threads.startDaemon("cron-scheduler", this::loop);
            LOG.info("[Cron] scheduler started");
        });
    }

    /**
     * Stop the scheduler and cancel all in-flight runs.
     *
     * <p>Mirrors Python {@code stop}.
     *
     * @return future that completes when the scheduler is stopped
     * @since 0.2.0
     */
    public CompletableFuture<Void> stop() {
        running = false;
        signalReload();
        if (loopThread != null) {
            loopThread.interrupt();
            try {
                loopThread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            loopThread = null;
        }
        for (Map.Entry<String, Thread> e : new ArrayList<>(runTasks.entrySet())) {
            if (e.getValue().isAlive()) {
                e.getValue().interrupt();
            }
        }
        runTasks.clear();
        runExecutor.shutdown();
        LOG.info("[Cron] scheduler stopped");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Signal the loop to wake immediately (replacing Python's {@code asyncio.Event.set()}).
     *
     * @since 0.2.0
     */
    public void signalReload() {
        reloadLock.lock();
        try {
            reloadCondition.signalAll();
        } finally {
            reloadLock.unlock();
        }
    }

    /**
     * Rebuild the event queue from the store.
     *
     * <p>Mirrors Python {@code reload}. Preserves in-flight {@code push_update} events, computes
     * next-fire times for all enabled jobs, and marks expired one-shot jobs.
     *
     * @return future that completes when the reload is done
     * @since 0.2.0
     */
    public CompletableFuture<Void> reload() {
        return store.listJobs().thenAccept(jobsList -> {
            Map<String, CronJob> newJobs = new LinkedHashMap<>();
            for (CronJob j : jobsList) {
                newJobs.put(j.getId(), j);
            }
            jobs.clear();
            jobs.putAll(newJobs);

            // Preserve in-flight push_update events
            List<CronEvent> preserved = new ArrayList<>();
            synchronized (events) {
                for (CronEvent ev : events) {
                    if ("push_update".equals(ev.kind)) {
                        preserved.add(ev);
                    }
                }
                events.clear();
                seq = 0;
            }
            for (CronEvent ev : preserved) {
                scheduleEvent(ev.atTs, ev.kind, ev.jobId, ev.runId);
            }

            double now = now();
            for (CronJob job : newJobs.values()) {
                if (!job.isEnabled()) {
                    continue;
                }
                try {
                    Object[] next = computeNextRun(job, now());
                    ZonedDateTime pushDt = (ZonedDateTime) next[0];
                    ZonedDateTime wakeDt = (ZonedDateTime) next[1];
                    String runId = (String) next[2];
                    scheduleEvent(wakeDt, "wake", job.getId(), runId);
                    scheduleEvent(pushDt, "push", job.getId(), runId);
                } catch (Exception e) {
                    if (isCronNoNextDate(e)) {
                        markExpired(job);
                    } else {
                        LOG.warn("[Cron] compute next run failed job={}: {}", job.getId(), e.getMessage());
                    }
                }
            }
            syncStoreMtime();
            signalReload();
        });
    }

    /**
     * Trigger an immediate run of a job (used by {@code cron run_now}).
     *
     * <p>Mirrors Python {@code trigger_run_now}.
     *
     * @param jobId job id
     * @return the run id ({@code "<jobId>:<pushTs>"})
     * @since 0.2.0
     */
    public CompletableFuture<String> triggerRunNow(String jobId) {
        return triggerRunNowInfo(jobId).thenApply(info -> info.get("run_id"));
    }

    /**
     * Trigger an immediate run, returning both run_id and exec session_id.
     *
     * <p>Mirrors Python {@code trigger_run_now_info}.
     *
     * @param jobId job id
     * @return map with {@code run_id} and {@code session_id}
     * @since 0.2.5
     */
    public CompletableFuture<Map<String, String>> triggerRunNowInfo(String jobId) {
        String id = jobId != null ? jobId.strip() : "";
        CronJob job = jobs.get(id);
        if (job == null) {
            return store.getJob(id).thenCompose(j -> {
                if (j == null) {
                    CompletableFuture<Map<String, String>> err = new CompletableFuture<>();
                    err.completeExceptionally(new IllegalArgumentException("job not found: " + id));
                    return err;
                }
                return scheduleImmediateRunInfo(j);
            });
        }
        return scheduleImmediateRunInfo(job);
    }

    private CompletableFuture<Map<String, String>> scheduleImmediateRunInfo(CronJob job) {
        ZonedDateTime now = ZonedDateTime.now(ZoneId.of(job.getTimezone()));
        String runId = job.getId() + ":" + (long) now.toEpochSecond();
        String[] ctx = makeExecutionContext(job);
        String channelId = ctx[0];
        String execSessionId = ctx[1];
        CronRunState state = new CronRunState(runId, job.getId(),
                now.toString(), now.toString());
        state.setJobName(job.getName());
        state.setTargets(job.getTargets());
        state.setSessionId(job.getSessionId());
        state.setChatType(job.getChatType());
        state.setTimezone(job.getTimezone());
        state.setExecChannelId(channelId);
        state.setExecSessionId(execSessionId);
        runs.put(runId, state);
        scheduleEvent(now, "wake", job.getId(), runId);
        scheduleEvent(now, "push", job.getId(), runId);
        signalReload();
        Map<String, String> info = new LinkedHashMap<>();
        info.put("run_id", runId);
        info.put("session_id", execSessionId);
        return CompletableFuture.completedFuture(info);
    }

    /**
     * Resolve channel_id and session_id for cron agent execution.
     *
     * <p>Mirrors Python {@code _make_execution_context}.
     * Non-team: {@code ("__cron__", "cron_{ts}_{jobId}")}.
     * Team: {@code (targets or "tui", "cron_{ts}_{jobId}")}.
     *
     * @param job cron job
     * @return {@code [channelId, sessionId]}
     * @since 0.2.5
     */
    private String[] makeExecutionContext(CronJob job) {
        String ts = Long.toHexString(System.currentTimeMillis());
        String mode = job.getMode() != null ? job.getMode().strip() : "";
        if (mode.isEmpty()) {
            mode = CronJob.CRON_JOB_DEFAULT_MODE;
        }
        String sessionId = "cron_" + ts + "_" + job.getId();
        if (CronJob.isTeamCronMode(mode)) {
            String channelId = job.getTargets() != null ? job.getTargets().strip() : "";
            if (channelId.isEmpty()) {
                channelId = CronTargetChannel.TUI.value();
            }
            return new String[]{channelId, sessionId};
        }
        return new String[]{"__cron__", sessionId};
    }

    // Event scheduling
    /**
     * Schedule an event at a specific time.
     *
     * <p>Mirrors Python {@code _schedule_event}. If the event is due within ~1 second, signals the
     * loop to wake immediately.
     */
    private void scheduleEvent(ZonedDateTime atDt, String kind, String jobId, String runId) {
        scheduleEvent(atDt.toEpochSecond(), kind, jobId, runId);
    }

    private void scheduleEvent(double atTs, String kind, String jobId, String runId) {
        synchronized (events) {
            seq++;
            events.offer(new CronEvent(atTs, seq, kind, jobId, runId));
        }
        if (atTs <= now() + 1.0) {
            signalReload();
        }
    }

    /**
     * Compute the next (pushDt, wakeDt, runId) for a job.
     *
     * <p>Mirrors Python {@code _compute_next_run}. Uses cron-utils {@link ExecutionTime} instead of
     * Python's {@code croniter}.
     */
    private Object[] computeNextRun(CronJob job, double nowTs) {
        ZoneId tz = ZoneId.of(job.getTimezone());
        ZonedDateTime base = ZonedDateTime.ofInstant(
                java.time.Instant.ofEpochSecond((long) nowTs), tz);
        ZonedDateTime pushDt = cronNextPushDt(job.getCronExpr(), base);
        // proactive.tick ignores wake_offset — to-Point execution, no advance wake.
        // Otherwise wake_dt could be in the past → reschedule immediately → loop every few seconds.
        int wakeOffset = "proactive.tick".equals(job.getMode()) ? 0
                : Math.max(0, job.getWakeOffsetSeconds());
        ZonedDateTime wakeDt = pushDt.minusSeconds(wakeOffset);
        String runId = job.getId() + ":" + pushDt.toEpochSecond();
        return new Object[]{pushDt, wakeDt, runId};
    }

    /**
     * Compute the next fire time after {@code baseDt} for a cron expression.
     *
     * <p>Mirrors Python {@code _cron_next_push_dt}. Python uses {@code croniter} with
     * {@code second_at_beginning=(fieldCount==7)}; Java uses cron-utils {@link ExecutionTime} with the Quartz
     * definition (7-field). All cron expressions in this system are 7-field Quartz (enforced by
     * {@link CronExpr#validateCronExpression}).
     */
    private static ZonedDateTime cronNextPushDt(String cronExpr, ZonedDateTime baseDt) {
        Cron cron = QUARTZ_PARSER.parse(cronExpr);
        ExecutionTime executionTime = ExecutionTime.forCron(cron);
        Optional<ZonedDateTime> next = executionTime.nextExecution(baseDt);
        if (next.isEmpty()) {
            throw new SwarmException("failed to find next date for cron: " + cronExpr);
        }
        ZonedDateTime result = next.get();
        if (result.getZone() == null) {
            return result.withZoneSameInstant(baseDt.getZone());
        }
        return result;
    }

    /**
     * Whether an exception indicates "no next date" (expired one-shot cron).
     *
     * <p>Mirrors Python {@code _is_croniter_no_next_date}. Python checks for
     * {@code CroniterBadDateError} or the message "failed to find next date"; Java checks for the RuntimeException
     * thrown by {@link #cronNextPushDt}.
     */
    private static boolean isCronNoNextDate(Exception exc) {
        String msg = String.valueOf(exc.getMessage());
        return msg.contains("failed to find next date");
    }

    private void markExpired(CronJob job) {
        try {
            boolean isProactive = "proactive.tick".equals(job.getMode());
            job.setExpired(true);
            // proactive.tick: enabled is managed by the ConfigPanel toggle, not here.
            // Idempotent guard: skip writeback if already expired+disabled.
            boolean alreadyDisabled = isProactive || !job.isEnabled();
            if (!(job.isExpired() && alreadyDisabled)) {
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("expired", true);
                if (!isProactive) {
                    patch.put("enabled", false);
                    job.setEnabled(false);
                }
                store.updateJob(job.getId(), patch);
            }
            LOG.info("[Cron] job {} marked expired (one-shot past)", job.getId());
        } catch (Exception e) {
            LOG.warn("[Cron] mark expired failed job={}: {}", job.getId(), e.getMessage());
        }
    }

    // Scheduling loop
    /**
     * The main scheduling loop. Runs on a daemon thread; blocks on the reload condition or a timeout, whichever
     * comes first.
     *
     * <p>Mirrors Python {@code _loop}.
     */
    private void loop() {
        while (running) {
            try {
                boolean empty;
                synchronized (events) {
                    empty = events.isEmpty();
                }
                if (empty) {
                    // Wait for reload signal or poll store after timeout
                    if (!awaitReload(STORE_POLL_INTERVAL_SECONDS)) {
                        checkStoreChanged().join();
                    }
                    continue;
                }

                CronEvent top;
                synchronized (events) {
                    top = events.peek();
                }
                if (top == null) {
                    continue;
                }
                double now = now();
                double delay = Math.max(0.0, top.atTs - now);

                if (delay > 0) {
                    double waitSecs = Math.min(delay, STORE_POLL_INTERVAL_SECONDS);
                    if (awaitReload(waitSecs)) {
                        continue; // reload signaled → restart loop
                    }
                    // Timeout: check store, then check if still not due
                    if (checkStoreChanged().join()) {
                        continue;
                    }
                    if (now() < top.atTs) {
                        continue;
                    }
                }

                // Due — pop and handle
                synchronized (events) {
                    events.poll();
                }
                handleEvent(top).join();
            } catch (InterruptedException ie) {
                if (!running) {
                    break;
                }
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                LOG.warn("[Cron] scheduler loop error: {}", e.getMessage(), e);
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!running) {
                        break;
                    }
                }
            }
        }
    }

    /**
     * Await the reload condition for up to {@code timeoutSeconds}. Returns {@code true} if signaled,
     * {@code false} on timeout.
     */
    private boolean awaitReload(double timeoutSeconds) throws InterruptedException {
        reloadLock.lock();
        try {
            return reloadCondition.await((long) (timeoutSeconds * 1000), TimeUnit.MILLISECONDS);
        } finally {
            reloadLock.unlock();
        }
    }

    // Event dispatcher
    /**
     * Dispatch a due event.
     *
     * <p>Mirrors Python {@code _handle_event}.
     */
    private CompletableFuture<Void> handleEvent(CronEvent ev) {
        CronJob job = jobs.get(ev.jobId);
        if (job == null && !"push_update".equals(ev.kind)) {
            return CompletableFuture.completedFuture(null);
        }
        if (job == null) {
            // push_update: rebuild a minimal CronJob from run state
            CronRunState state = runs.get(ev.runId);
            if (state == null) {
                LOG.info("[Cron] push_update skipped: no state and no job job_id={} run_id={}",
                        ev.jobId, ev.runId);
                return CompletableFuture.completedFuture(null);
            }
            job = new CronJob(state.getJobId(), state.getJobName() != null ? state.getJobName() : "",
                    "", state.getTimezone() != null ? state.getTimezone() : "Asia/Shanghai",
                    state.getTargets() != null ? state.getTargets() : "");
            job.setEnabled(false);
            job.setExpired(false);
            job.setSessionId(state.getSessionId());
            job.setChatType(state.getChatType());
            LOG.info("[Cron] push_update using rebuilt job from state job_id={} run_id={}", ev.jobId, ev.runId);
        }
        if (!job.isEnabled() && !"push_update".equals(ev.kind)) {
            return CompletableFuture.completedFuture(null);
        }

        final CronJob effectiveJob = job;

        // ── proactive.tick: send PROACTIVE_TICK WS request, reschedule, skip generic path ──
        if ("proactive.tick".equals(effectiveJob.getMode()) && "wake".equals(ev.kind)) {
            return runProactiveTick(effectiveJob, ev.runId);
        }
        if ("wake".equals(ev.kind)) {
            return onWake(effectiveJob, ev.runId);
        } else if ("push".equals(ev.kind)) {
            return onPush(effectiveJob, ev.runId).thenCompose(v -> {
                if (effectiveJob.isDeleteAfterRun()) {
                    LOG.info("[Cron] delete_after_run job={}, deleting after push", effectiveJob.getId());
                    return store.deleteJob(effectiveJob.getId()).thenAccept(deleted -> {
                        jobs.remove(effectiveJob.getId());
                    }).exceptionally(ex -> {
                        LOG.warn("[Cron] delete_after_run failed job={}: {}", effectiveJob.getId(), ex.getMessage());
                        return null;
                    });
                }
                try {
                    Object[] next = computeNextRun(effectiveJob, now());
                    ZonedDateTime pushDt = (ZonedDateTime) next[0];
                    ZonedDateTime wakeDt = (ZonedDateTime) next[1];
                    String nextRunId = (String) next[2];
                    scheduleEvent(wakeDt, "wake", effectiveJob.getId(), nextRunId);
                    scheduleEvent(pushDt, "push", effectiveJob.getId(), nextRunId);
                } catch (Exception e) {
                    if (isCronNoNextDate(e)) {
                        markExpired(effectiveJob);
                    } else {
                        LOG.warn("[Cron] compute next run failed after push job={}: {}", effectiveJob.getId(), e.getMessage());
                    }
                }
                return null;
            });
        } else if ("push_update".equals(ev.kind)) {
            return onPushUpdate(effectiveJob, ev.runId);
        } else {
            return CompletableFuture.completedFuture(null);
        }
    }

    // Wake + run agent
    /**
     * Wake handler: create run state (if absent) and launch the agent run on a daemon thread.
     *
     * <p>Mirrors Python {@code _on_wake}, including the nested {@code _run_agent} function.
     */
    private CompletableFuture<Void> onWake(CronJob job, String runId) {
        CronRunState state = runs.get(runId);
        if (state == null) {
            ZoneId tz = ZoneId.of(job.getTimezone());
            long pushTs;
            try {
                pushTs = Long.parseLong(runId.substring(runId.lastIndexOf(':') + 1));
            } catch (Exception e) {
                pushTs = (long) now();
            }
            ZonedDateTime pushDt = ZonedDateTime.ofInstant(java.time.Instant.ofEpochSecond(pushTs), tz);
            int wakeOffset = Math.max(0, job.getWakeOffsetSeconds());
            ZonedDateTime wakeDt = pushDt.minusSeconds(wakeOffset);
            state = new CronRunState(runId, job.getId(), wakeDt.toString(), pushDt.toString());
            state.setJobName(job.getName());
            state.setTargets(job.getTargets());
            state.setSessionId(job.getSessionId());
            state.setChatType(job.getChatType());
            state.setTimezone(job.getTimezone());
            runs.put(runId, state);
        }

        if (runTasks.containsKey(runId) && runTasks.get(runId).isAlive()) {
            return CompletableFuture.completedFuture(null);
        }

        final CronRunState finalState = state;
        Thread task = Threads.startDaemon("cron-run-" + job.getId(), () -> runAgent(job, runId, finalState));
        runTasks.put(runId, task);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Run the agent for a cron job.
     *
     * <p>Mirrors Python's nested {@code _run_agent} function.
     */
    private void runAgent(CronJob job, String runId, CronRunState state) {
        state.setStatus("running");
        state.setStartedAt(now());
        try {
            String ts = Long.toHexString(System.currentTimeMillis());
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("content", job.getDescription());
            params.put("query", job.getDescription());
            params.put("mode", job.getMode() != null && !job.getMode().isEmpty() ? job.getMode() : "agent");
            Map<String, Object> cronMeta = new LinkedHashMap<>();
            cronMeta.put("job_id", job.getId());
            cronMeta.put("job_name", job.getName());
            cronMeta.put("run_id", runId);
            cronMeta.put("push_at", state.getPushAtIso());
            cronMeta.put("wake_at", state.getWakeAtIso());
            params.put("cron", cronMeta);

            Map<String, Object> metadata = new LinkedHashMap<>();
            Map<String, Object> cronMeta2 = new LinkedHashMap<>();
            cronMeta2.put("job_id", job.getId());
            cronMeta2.put("run_id", runId);
            metadata.put("cron", cronMeta2);

            E2AEnvelope envelope = GatewayNormalize.e2aFromAgentFields(
                    "cron-" + runId, CRON_CHANNEL_ID, "cron_" + ts + "_" + job.getId(),
                    ReqMethod.CHAT_SEND, params, false, now(), metadata);
            AgentResponse resp = agentClient.sendRequest(envelope).join();
            String text = extractTextFromAgentPayload(resp.getPayload());
            if (text == null || text.isEmpty()) {
                text = "[cron] 任务完成，但未返回可展示文本";
            }
            state.setResultText(text);
            state.setStatus(resp.isOk() ? "succeeded" : "failed");
        } catch (java.util.concurrent.CancellationException ce) {
            state.setStatus("failed");
            state.setError("cancelled");
            throw ce;
        } catch (Exception e) {
            state.setStatus("failed");
            state.setError(e.getMessage());
        } finally {
            state.setFinishedAt(now());
            // Schedule push_update if placeholder already sent and result exists
            if (state.isPlaceholderSent() && !state.isPushedFinal() && state.getResultText() != null
                    && !state.getResultText().isEmpty()) {
                LOG.info("[Cron] scheduling immediate push_update (placeholder sent) job={} run={}",
                        job.getId(), runId);
                ZoneId tz = ZoneId.of(job.getTimezone());
                scheduleEvent(now(), "push_update", job.getId(), runId);
            }
            // Schedule late push_update if push_at <= now
            try {
                ZonedDateTime pushDt = ZonedDateTime.parse(state.getPushAtIso());
                if (pushDt.toEpochSecond() <= now() && !state.isPushedFinal()
                        && state.getResultText() != null && !state.getResultText().isEmpty()) {
                    LOG.info("[Cron] scheduling late push_update (push_at <= now) job={} run={}",
                            job.getId(), runId);
                    scheduleEvent(now(), "push_update", job.getId(), runId);
                }
            } catch (Exception ignored) {
                // push_at_iso parse failure
            }
        }
    }

    // proactive.tick
    /**
     * Execute a proactive.tick job: send a PROACTIVE_TICK WS request to AgentServer.
     *
     * <p>Mirrors Python {@code _handle_event} proactive.tick branch.
     * Bypasses the generic wake→runAgent→push path; sends its own request, reschedules,
     * and never sends an IM/channel push (results are internal AgentServer state).
     *
     * @param job  the proactive.tick cron job
     * @param runId current run id
     * @return a future that completes when the tick + reschedule are done
     * @since 0.2.5
     */
    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> runProactiveTick(CronJob job, String runId) {
        LOG.info("[Cron] triggering proactive.tick for job={} run_id={}", job.getId(), runId);
        ZoneId tz = ZoneId.of(job.getTimezone());
        long pushTs;
        try {
            pushTs = Long.parseLong(runId.substring(runId.lastIndexOf(':') + 1));
        } catch (NumberFormatException e) {
            pushTs = System.currentTimeMillis() / 1000;
        }
        ZonedDateTime pushDt = ZonedDateTime.ofInstant(
                java.time.Instant.ofEpochSecond(pushTs), tz);
        ZonedDateTime wakeDt = pushDt.minusSeconds(Math.max(0, job.getWakeOffsetSeconds()));
        CronRunState state = new CronRunState(runId, job.getId(),
                wakeDt.toString(), pushDt.toString());
        state.setJobName(job.getName());
        state.setTargets(job.getTargets());
        state.setSessionId(job.getSessionId());
        state.setChatType(job.getChatType());
        state.setTimezone(job.getTimezone());
        runs.put(runId, state);
        state.setStatus("running");
        state.setStartedAt(now());

        Map<String, Object> cronMeta = new LinkedHashMap<>();
        cronMeta.put("job_id", job.getId());
        cronMeta.put("run_id", runId);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("cron", cronMeta);
        E2AEnvelope envelope = GatewayNormalize.e2aFromAgentFields(
                "proactive-tick-" + runId, CRON_CHANNEL_ID, "cron_" + job.getId(),
                ReqMethod.PROACTIVE_TICK,
                Map.of("target_channel", (Object) (job.getTargets() != null ? job.getTargets() : "")),
                false, now(), metadata,
                job.getUserId() != null && !job.getUserId().strip().isEmpty()
                        ? job.getUserId().strip() : null);

        final CronRunState finalState = state;
        return agentClient.sendRequest(envelope)
                .thenAccept(resp -> {
                    finalState.setFinishedAt(now());
                    if (resp != null && resp.isOk()) {
                        Map<String, Object> payload = resp.getPayload() instanceof Map<?, ?> p
                                ? (Map<String, Object>) p : Map.of();
                        boolean success = Boolean.TRUE.equals(payload.get("success"));
                        finalState.setStatus(success ? "succeeded" : "skipped");
                        finalState.setResultText(success
                                ? "推荐已发送"
                                : "本次无需推荐（冷却中或无新内容）");
                        LOG.info("[Cron] proactive.tick completed job={} success={}", job.getId(), success);
                    } else {
                        finalState.setStatus("failed");
                        String error = "unknown";
                        if (resp != null && resp.getPayload() instanceof Map<?, ?> p) {
                            Object errObj = p.get("error");
                            if (errObj != null) {
                                error = String.valueOf(errObj);
                            }
                        }
                        finalState.setError(error);
                        LOG.warn("[Cron] proactive.tick failed job={}: {}", job.getId(), error);
                    }
                })
                .exceptionally(ex -> {
                    finalState.setFinishedAt(now());
                    finalState.setStatus("failed");
                    finalState.setError(ex.getMessage());
                    LOG.warn("[Cron] proactive.tick failed job={}: {}", job.getId(), ex.getMessage());
                    return null;
                })
                .thenCompose(v -> {
                    // Reschedule next run (proactive.tick does its own reschedule,
                    // skipping the generic push-branch reschedule)
                    try {
                        Object[] next = computeNextRun(job, now());
                        ZonedDateTime nextPushDt = (ZonedDateTime) next[0];
                        ZonedDateTime nextWakeDt = (ZonedDateTime) next[1];
                        String nextRunId = (String) next[2];
                        scheduleEvent(nextWakeDt, "wake", job.getId(), nextRunId);
                        scheduleEvent(nextPushDt, "push", job.getId(), nextRunId);
                    } catch (Exception e) {
                        if (isCronNoNextDate(e)) {
                            markExpired(job);
                        } else {
                            LOG.warn("[Cron] proactive.tick reschedule failed job={}: {}",
                                    job.getId(), e.getMessage());
                        }
                    }
                    return CompletableFuture.completedFuture(null);
                });
    }

    // Push
    /**
     * Push handler: send final result or placeholder.
     *
     * <p>Mirrors Python {@code _on_push}.
     */
    private CompletableFuture<Void> onPush(CronJob job, String runId) {
        CronRunState state = runs.get(runId);
        if (state == null) {
            ZoneId tz = ZoneId.of(job.getTimezone());
            long pushTs;
            try {
                pushTs = Long.parseLong(runId.substring(runId.lastIndexOf(':') + 1));
            } catch (Exception e) {
                pushTs = (long) now();
            }
            ZonedDateTime pushDt = ZonedDateTime.ofInstant(java.time.Instant.ofEpochSecond(pushTs), tz);
            int wakeOffset = Math.max(0, job.getWakeOffsetSeconds());
            ZonedDateTime wakeDt = pushDt.minusSeconds(wakeOffset);
            state = new CronRunState(runId, job.getId(), wakeDt.toString(), pushDt.toString());
            state.setJobName(job.getName());
            state.setTargets(job.getTargets());
            state.setSessionId(job.getSessionId());
            state.setChatType(job.getChatType());
            state.setTimezone(job.getTimezone());
            runs.put(runId, state);
        }
        if (state.isPushedFinal()) {
            return CompletableFuture.completedFuture(null);
        }
        final CronRunState effectiveState = state;
        if (effectiveState.getResultText() != null && !effectiveState.getResultText().isEmpty()) {
            return pushToTargets(job, effectiveState, effectiveState.getResultText(), false)
                    .thenRun(() -> effectiveState.setPushedFinal(true));
        }
        String placeholder = "[cron] " + job.getName() + " 正在执行中，结果稍后补发（push_at="
                + effectiveState.getPushAtIso() + "）";
        return pushToTargets(job, effectiveState, placeholder, true)
                .thenRun(() -> effectiveState.setPlaceholderSent(true));
    }

    /**
     * Push-update handler: send the final result after agent finishes.
     *
     * <p>Mirrors Python {@code _on_push_update}.
     */
    private CompletableFuture<Void> onPushUpdate(CronJob job, String runId) {
        CronRunState state = runs.get(runId);
        if (state == null) {
            LOG.info("[Cron] push_update skipped: no state job={} run={}", job.getId(), runId);
            return CompletableFuture.completedFuture(null);
        }
        if (state.isPushedFinal()) {
            LOG.info("[Cron] push_update skipped: already pushed_final job={} run={}", job.getId(), runId);
            return CompletableFuture.completedFuture(null);
        }
        if (state.getResultText() == null || state.getResultText().isEmpty()) {
            LOG.info("[Cron] push_update skipped: empty result_text job={} run={}", job.getId(), runId);
            return CompletableFuture.completedFuture(null);
        }
        LOG.info("[Cron] push_update start job={} run={} text_len={}", job.getId(), runId,
                state.getResultText() != null ? state.getResultText().length() : 0);
        return pushToTargets(job, state, state.getResultText(), false)
                .thenRun(() -> {
                    state.setPushedFinal(true);
                    LOG.info("[Cron] push_update done job={} run={}", job.getId(), runId);
                });
    }

    // Push to targets
    /**
     * Build a {@link Message} and publish it to the target channel.
     *
     * <p>Mirrors Python {@code _push_to_targets}. Resolves routing session id, metadata, and
     * group-digital-avatar routing for IM channels.
     */
    @SuppressWarnings("unchecked")
    private CompletableFuture<Void> pushToTargets(CronJob job, CronRunState state, String text,
            boolean isPlaceholder) {
        LOG.info("[Cron] push_to_targets job={} run={} channel={} is_placeholder={} text_len={} status={}",
                job.getId(), state.getRunId(), job.getTargets(), isPlaceholder,
                text != null ? text.length() : 0, state.getStatus());

        Map<String, Object> payloadExtra = new LinkedHashMap<>();
        payloadExtra.put("content", text);
        Map<String, Object> cronPayload = new LinkedHashMap<>();
        cronPayload.put("job_id", job.getId());
        cronPayload.put("job_name", job.getName());
        cronPayload.put("run_id", state.getRunId());
        cronPayload.put("push_at", state.getPushAtIso());
        cronPayload.put("wake_at", state.getWakeAtIso());
        cronPayload.put("is_placeholder", isPlaceholder);
        cronPayload.put("status", state.getStatus());
        payloadExtra.put("cron", cronPayload);

        String channelId = job.getTargets() != null ? job.getTargets().strip() : "";
        if (channelId.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        // Resolve metadata + msg session id
        Map<String, Object> metadata = null;
        String msgSessionId = null;
        String routingSid = job.getSessionId() != null ? job.getSessionId().strip() : "";
        if (!routingSid.isEmpty()) {
            msgSessionId = routingSid;
        }

        // feishu_enterprise routing session
        if (channelId.startsWith("feishu_enterprise:") && !routingSid.isEmpty() && routingSid.contains("::")) {
            String[] parts = routingSid.split("::");
            if (parts.length >= 3 && "feishu".equals(parts[0])) {
                String chatPart = parts[1].strip();
                if (!chatPart.isEmpty()) {
                    metadata = new LinkedHashMap<>();
                    metadata.put("feishu_chat_id", chatPart);
                    if (parts.length >= 6) {
                        String openPart = parts[3].strip();
                        if (!openPart.isEmpty()) {
                            metadata.put("feishu_open_id", openPart);
                        }
                    }
                    msgSessionId = chatPart;
                }
            }
        }

        // Config fallback for last-known platform identity
        if (metadata == null) {
            try {
                metadata = resolveConfigMetadata(channelId);
            } catch (Exception e) {
                metadata = null;
            }
        }
        if (metadata == null) {
            metadata = new LinkedHashMap<>();
        }

        // Group digital avatar routing
        boolean groupDigitalAvatar = false;
        String myUserId = "";
        try {
            Map<String, Object> cfg = com.openjiuwen.swarm.common.Config.getConfigRaw();
            Object channelsCfg = cfg.get("channels");
            Map<String, Object> chCfg = channelsCfg instanceof Map<?, ?> cm
                    && cm.get(channelId) instanceof Map<?, ?> cim ? uncheckedMap(cim) : Map.of();
            if ("wecom".equals(channelId) || "feishu".equals(channelId)) {
                groupDigitalAvatar = boolOr(chCfg.get("group_digital_avatar"), false);
                myUserId = strOr(chCfg.get("my_user_id"), "");
            } else if (channelId.startsWith("feishu_enterprise:")) {
                String appId = channelId.substring("feishu_enterprise:".length());
                Object fe = channelsCfg instanceof Map<?, ?> cm2 ? cm2.get("feishu_enterprise") : null;
                if (fe instanceof Map<?, ?> feMap) {
                    for (Map.Entry<?, ?> e : feMap.entrySet()) {
                        if (e.getValue() instanceof Map<?, ?> botCfg) {
                            if (appId.equals(strOr(botCfg.get("app_id"), ""))) {
                                groupDigitalAvatar = boolOr(botCfg.get("group_digital_avatar"), false);
                                myUserId = strOr(botCfg.get("my_user_id"), "");
                                break;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            // defaults: groupDigitalAvatar=false, myUserId=""
        }

        if (groupDigitalAvatar && !myUserId.isEmpty()) {
            boolean isCronFromGroup = "group".equals(job.getChatType());
            if (isCronFromGroup) {
                metadata.put("chat_type", "group");
                if ("wecom".equals(channelId)) {
                    metadata.put("reply_wecom_user_id", myUserId);
                } else if ("feishu".equals(channelId) || channelId.startsWith("feishu_enterprise:")) {
                    metadata.put("reply_candidate_feishu_open_id", myUserId);
                } else {
                    // no per-channel reply hint
                }
                metadata.put("reply_candidate_reason", "cron_target_user");
                metadata.put("reply_target_name", myUserId);
                metadata.put("is_cron_job", true);
                LOG.info("[Cron] IMOutboundPipeline routing enabled for cron job={} channel={}",
                        job.getId(), channelId);
            } else {
                LOG.info("[Cron] IMOutboundPipeline routing skipped (private chat) job={}", job.getId());
            }
        }

        Message msg = new Message(
                "cron-push-" + state.getRunId() + "-" + channelId, "event", channelId, msgSessionId,
                Map.of(), now(), true);
        msg.setPayload(payloadExtra);
        msg.setEventType(EventType.CHAT_FINAL);
        msg.setMetadata(metadata);
        msg.setGroupDigitalAvatar(groupDigitalAvatar);
        return messageHandler.publishRobotMessages(msg);
    }

    /**
     * Resolve last-known platform identity from config for a channel.
     *
     * <p>Mirrors Python config-fallback block.
     */
    @SuppressWarnings("unchecked")
    private Map<String, Object> resolveConfigMetadata(String channelId) {
        Map<String, Object> cfg = com.openjiuwen.swarm.common.Config.getConfigRaw();
        Object channelsCfg = cfg.get("channels");
        Map<String, Object> chCfg = channelsCfg instanceof Map<?, ?> cm
                && cm.get(channelId) instanceof Map<?, ?> cim ? uncheckedMap(cim) : Map.of();
        Map<String, Object> md = new LinkedHashMap<>();
        switch (channelId) {
            case "feishu" -> {
                String chatId = strOr(chCfg.get("last_chat_id"), "");
                String openId = strOr(chCfg.get("last_open_id"), "");
                if (!chatId.isEmpty() || !openId.isEmpty()) {
                    md.put("feishu_chat_id", chatId);
                    md.put("feishu_open_id", openId);
                }
            }
            case "xiaoyi" -> {
                String sessId = strOr(chCfg.get("last_session_id"), "");
                String taskId = strOr(chCfg.get("last_task_id"), "");
                md.put("xiaoyi_session_id", sessId);
                md.put("xiaoyi_task_id", taskId);
            }
            case "whatsapp" -> {
                String jid = strOr(chCfg.get("last_jid"), "");
                md.put("whatsapp_jid", jid);
            }
            case "wecom" -> {
                String chatId = strOr(chCfg.get("last_chat_id"), "");
                String userId = strOr(chCfg.get("last_user_id"), "");
                md.put("wecom_chat_id", chatId);
                md.put("wecom_user_id", userId);
            }
            case "wechat" -> {
                String userId = strOr(chCfg.get("last_user_id"), "");
                md.put("wechat_user_id", userId);
                md.put("reply_to_user_id", userId);
                String ctxToken = strOr(chCfg.get("last_context_token"), "");
                if (!ctxToken.isEmpty()) {
                    md.put("wechat_context_token", ctxToken);
                    md.put("context_token", ctxToken);
                }
            }
            default -> {
                if (channelId.startsWith("feishu_enterprise:")) {
                    String appId = channelId.substring("feishu_enterprise:".length());
                    Object fe = channelsCfg instanceof Map<?, ?> cm2 ? cm2.get("feishu_enterprise") : null;
                    if (fe instanceof Map<?, ?> feMap) {
                        for (Map.Entry<?, ?> e : feMap.entrySet()) {
                            if (e.getValue() instanceof Map<?, ?> botCfg) {
                                if (appId.equals(strOr(botCfg.get("app_id"), ""))) {
                                    String chatId = strOr(botCfg.get("last_chat_id"), "");
                                    String openId = strOr(botCfg.get("last_open_id"), "");
                                    md.put("feishu_chat_id", chatId);
                                    md.put("feishu_open_id", openId);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        return md.isEmpty() ? null : md;
    }

    // ---------- Helpers ----------

    private static String extractTextFromAgentPayload(Object payload) {
        if (!(payload instanceof Map<?, ?> pm)) {
            return "";
        }
        Object error = pm.get("error");
        if (error instanceof String es && !es.strip().isEmpty()) {
            return es;
        }
        Object content = pm.get("content");
        if (content instanceof Map<?, ?> cm) {
            Object out = cm.get("output");
            if (out instanceof String s) {
                return s;
            }
            if (out != null) {
                return String.valueOf(out);
            }
            return String.valueOf(content);
        }
        if (content instanceof String s) {
            return s;
        }
        Object hb = pm.get("heartbeat");
        if (hb instanceof String hs && !hs.isEmpty()) {
            return hs;
        }
        Object text = pm.get("text");
        if (text instanceof String ts && !ts.isEmpty()) {
            return ts;
        }
        return "";
    }

    // team / workflow text helpers
    /** Key priority for extracting result text from a parsed workflow result JSON. */
    private static final List<String> WORKFLOW_RESULT_KEYS =
            List.of("final_report", "executive_summary", "summary", "report");

    private static String normalizeWorkflowResultText(String result) {
        String text = result.strip();
        String prefix = "Workflow completed, result:";
        if (!text.startsWith(prefix)) {
            return text;
        }
        String remainder = text.substring(prefix.length()).strip();
        try {
            Map<String, Object> dict = com.openjiuwen.swarm.common.Json.parseMap(remainder);
            for (String key : WORKFLOW_RESULT_KEYS) {
                Object value = dict.get(key);
                if (value instanceof String s && !s.strip().isEmpty()) {
                    return s.strip();
                }
            }
        } catch (Exception ignored) {
            // JSON parse failed
        }
        return remainder;
    }

    @SuppressWarnings("unchecked")
    private static String extractWorkflowResultText(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        String eventType = String.valueOf(payload.getOrDefault("event_type", "")).strip();
        if (!"workflow.updated".equals(eventType)) {
            return null;
        }
        Object wfObj = payload.get("workflow");
        if (!(wfObj instanceof Map<?, ?>)) {
            return null;
        }
        Map<String, Object> workflow = (Map<String, Object>) wfObj;
        String status = String.valueOf(workflow.getOrDefault("status", "")).strip().toLowerCase();
        if (!"completed".equals(status) && !"failed".equals(status)) {
            return null;
        }
        Object summary = workflow.get("summary");
        if (summary instanceof String s && !s.strip().isEmpty()) {
            return s.strip();
        }
        Object result = workflow.get("result");
        if (result instanceof String s && !s.strip().isEmpty()) {
            return normalizeWorkflowResultText(s);
        }
        Object phasesObj = workflow.get("phases");
        if (phasesObj instanceof List<?> phases) {
            for (int i = phases.size() - 1; i >= 0; i--) {
                if (!(phases.get(i) instanceof Map<?, ?> phase)) {
                    continue;
                }
                Object agentsObj = phase.get("agents");
                if (!(agentsObj instanceof List<?> agents)) {
                    continue;
                }
                for (int j = agents.size() - 1; j >= 0; j--) {
                    if (!(agents.get(j) instanceof Map<?, ?> agent)) {
                        continue;
                    }
                    Object outcome = agent.get("outcome");
                    if (outcome instanceof String s && !s.strip().isEmpty()) {
                        return s.strip();
                    }
                }
            }
        }
        if ("failed".equals(status)) {
            Object error = workflow.get("error");
            if (error != null) {
                return "[cron] SwarmFlow 执行失败: " + error;
            }
        }
        return null;
    }

    private static String extractTextFromStreamPayload(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        String eventType = String.valueOf(payload.getOrDefault("event_type", "")).strip();
        if ("chat.final".equals(eventType)) {
            Object content = payload.get("content");
            if (content instanceof String s && !s.strip().isEmpty()) {
                return s;
            }
        }
        if ("chat.error".equals(eventType)) {
            Object error = payload.get("error");
            if (error instanceof String s && !s.strip().isEmpty()) {
                return s;
            }
        }
        String workflowText = extractWorkflowResultText(payload);
        if (workflowText != null) {
            return workflowText;
        }
        Object content = payload.get("content");
        if (content instanceof String s && !s.strip().isEmpty()) {
            return s;
        }
        return null;
    }

    private static boolean isCronTeamResultInsufficient(String text) {
        String normalized = text != null ? text.strip() : "";
        if (normalized.isEmpty()) {
            return true;
        }
        return com.openjiuwen.swarm.common.CronTeamCompletion.isCronLeaderPlaceholderText(normalized);
    }

    private static String pickCronTeamResultText(String leaderText, String workflowText) {
        String leader = leaderText != null ? leaderText.strip() : "";
        String workflow = workflowText != null ? workflowText.strip() : "";
        if (!leader.isEmpty()
                && !com.openjiuwen.swarm.common.CronTeamCompletion.isCronLeaderPlaceholderText(leader)) {
            return leader;
        }
        if (!workflow.isEmpty()) {
            return workflow;
        }
        return leader;
    }

    /**
     * Resolve the final result text for a timed-out team cron job.
     *
     * @return {@code [resultText, isComplete]}
     */
    private static String[] resolveCronTeamTimeoutResult(
            String leaderText, String workflowText,
            boolean workflowCompleted, int timeoutMin) {
        String resultText = pickCronTeamResultText(leaderText, workflowText);
        boolean isPlaceholder = com.openjiuwen.swarm.common.CronTeamCompletion
                .isCronLeaderPlaceholderText(resultText);
        if (resultText != null && !resultText.isEmpty() && workflowCompleted && !isPlaceholder) {
            return new String[]{resultText, "true"};
        }
        if (resultText != null && !resultText.isEmpty() && !isPlaceholder) {
            return new String[]{
                    resultText + "\n\n[cron] 任务流超时（>" + timeoutMin + "min），以上为已获取的结果。",
                    "false"};
        }
        return new String[]{"[cron] 任务执行超时（>" + timeoutMin + "min）", "false"};
    }

    private static String formatCronBroadcastText(String jobName, String text, boolean isPlaceholder) {
        return text != null ? text.strip() : "";
    }

    private double now() {
        return nowFn.getAsDouble() / 1000.0;
    }

    private static String strOr(Object v, String def) {
        if (v == null) {
            return def;
        }
        return v instanceof String s ? s : String.valueOf(v);
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean b) {
            return b;
        }
        if (v instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return def;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> uncheckedMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return Map.of();
    }

    /**
     * Immutable heap element.
     *
     * <p>Mirrors Python's {@code @dataclass(frozen=True) _Event}.
     */
    private static final class CronEvent {
        final double atTs;
        final int seq;
        final String kind;
        final String jobId;
        final String runId;

        CronEvent(double atTs, int seq, String kind, String jobId, String runId) {
            this.atTs = atTs;
            this.seq = seq;
            this.kind = kind;
            this.jobId = jobId;
            this.runId = runId;
        }
    }
}
