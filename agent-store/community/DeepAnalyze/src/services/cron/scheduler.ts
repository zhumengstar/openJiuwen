import { randomUUID } from "node:crypto";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { fetchDuePlatformCronJobs, reportPlatformCronJobResult, renewPlatformCronClaim,
  type PlatformCronJob, type PlatformCronResult } from "./platform-pull.js";
import { CronExecutionJournal, type CronExecution } from "./execution-journal.js";
import { CronService } from "./service.js";
import type { CronJob } from "../../store/repos/index.js";
import type { AgentEvent, AgentResult } from "../agent/types.js";
import type { AgentEngine } from "../agent/engine/agent-engine.js";
import { logErrorOutput, logInfo, logWarn } from "../../utils/logger.js";

class CronSessionBusyError extends Error {
  constructor(readonly sessionId: string) { super("Session " + sessionId + " is busy"); }
}
class CronTerminalError extends Error {}

export class CronScheduler {
  private running = false;
  private ticking = false;
  private timer: ReturnType<typeof setInterval> | null = null;
  private activeJobs = new Set<string>();
  private activeJobIds = new Map<string,string>();
  private activeSessions = new Set<string>();
  private maxConcurrent = 3;
  private platformUrl = DEEPANALYZE_CONFIG.toolPlatformUrl;
  private journal = new CronExecutionJournal();
  private service = new CronService();

  start(): void {
    if (this.running) { return; }
    this.running = true;
    if (!this.platformUrl) { logWarn("[CronScheduler] TOOL_PLATFORM_URL missing; cron is unavailable, local clock disabled"); return; }
    void this.tick();
    this.timer = setInterval(() => void this.tick(), 30_000);
  }
  stop(): void {
    if (this.timer) { clearInterval(this.timer); this.timer = null; }
    this.running = false;
  }
  private async tick(): Promise<void> {
    if (this.ticking || !this.platformUrl) { return; }
    this.ticking = true;
    try { await this.pullTick(); }
    catch (error) { logErrorOutput("[CronScheduler] Platform tick failed:", error); }
    finally { this.ticking = false; }
  }
  private async pullTick(): Promise<void> {
    for (const tenantId of DEEPANALYZE_CONFIG.cronTenantIds) {
      const pending = await this.journal.pending(tenantId);
      for (const job of pending) {
        if (this.activeJobs.size >= this.maxConcurrent) { break; }
        try { await this.executePlatformJob(job, tenantId); }
        catch (error) { logWarn("[CronScheduler] Pending occurrence will retry after claim reconciliation:", error); }
      }
      const capacity = this.maxConcurrent - this.activeJobs.size;
      if (capacity <= 0) { continue; }
      const due = await fetchDuePlatformCronJobs(this.platformUrl, tenantId, capacity);
      for (const job of due) {
        if (this.activeJobs.size >= this.maxConcurrent) { break; }
        // Reserve a process slot before yielding; the DB journal is the actual
        // duplicate-execution fence and survives restart.
        this.activeJobs.add(job.occurrenceId);
        void this.executePlatformJob({ ...job, tenantId }, tenantId).catch((error) => {
          logErrorOutput("[CronScheduler] Durable execution pending:", error);
        });
      }
    }
  }
  private async executePlatformJob(job: PlatformCronJob, tenantId: string): Promise<void> {
    const key = job.occurrenceId;
    let row: CronExecution | null;
    try { row = await this.journal.acquire(job, tenantId); }
    catch (error) { this.activeJobs.delete(key); throw error; }
    if (!row) { this.activeJobs.delete(key); return; }
    this.activeJobs.add(key);
    this.activeJobIds.set(key,job.id);
    const replayingResult = row.result !== null;
    let leaseLost = false;
    let renewing = false;
    const heartbeat = setInterval(() => {
      if (renewing) { return; }
      renewing = true;
      const renewals = [this.journal.heartbeat(row)];
      if (!replayingResult) { renewals.push(renewPlatformCronClaim(this.platformUrl, job.id, tenantId, job)); }
      void Promise.all(renewals).catch(() => { leaseLost = true; }).finally(() => { renewing = false; });
    }, 20_000);
    try {
      if (row.result) {
        // A prior result request may have committed while its HTTP ACK was lost.
        // Completed platform occurrences cannot be renewed. Replay the same
        // fenced outcome first; platform complete() is the idempotent authority.
        await reportPlatformCronJobResult(this.platformUrl, job.id, tenantId, row.result, job);
        await this.journal.update(row, { reported: true, deferred: row.result.state === "pending" });
        return;
      }
      await renewPlatformCronClaim(this.platformUrl, job.id, tenantId, job);
      let result = row.result;
      if (!result && row.stage === "prepared") {
        try {
          const output = await this.runAgentJob(job, undefined, row);
          result = { state: "succeeded", output: output.output };
        } catch (error) {
          if (error instanceof CronSessionBusyError) { result = { state: "pending", reason: error.message }; }
          else if (row.stage === "prepared" || error instanceof CronTerminalError) { result = { state: "failed", error: error instanceof Error ? error.message : String(error) }; }
          else { await this.journal.update(row, { stage: row.stage === "submitting" ? "unknown" : row.stage, error: "Execution outcome unknown; reconciliation required" }); }
        }
      } else if (!result) {
        result = await this.recoverExecution(row);
      }
      if (leaseLost) { throw new Error("Cron claim renewal failed; execution will be reconciled"); }
      if (result) {
        // Outbox is durable BEFORE the first result HTTP request.
        await this.journal.update(row, { stage: "completed", result });
        await reportPlatformCronJobResult(this.platformUrl, job.id, tenantId, result, job);
        await this.journal.update(row, { reported: true, deferred: result.state === "pending" });
      }
    } finally {
      clearInterval(heartbeat);
      try { await this.journal.release(row); }
      catch (error) { logWarn("[CronScheduler] Journal release failed; durable worker lease will expire:", error); }
      finally {
        this.activeJobs.delete(key);
        this.activeJobIds.delete(key);
      }
    }
  }
  private async recoverExecution(row: CronExecution): Promise<PlatformCronResult | null> {
    if (!row.task_id || !row.session_id) {
      await this.journal.update(row, { stage: "unknown", error: "Submission outcome unknown; not automatically resubmitted" });
      return null;
    }
    const { getRepos } = await import("../../store/repos/index.js");
    const task = await (await getRepos()).forTenant(row.tenant_id).agentTask.get(row.task_id);
    if (!task?.engineTaskId) {
      await this.journal.update(row, { stage: "unknown", error: "Remote task identity unknown; not automatically resubmitted" });
      return null;
    }
    const { getAgentEngine } = await import("../agent/engine/agent-engine-factory.js");
    const engine = await getAgentEngine();
    const state = await engine.getTaskStatus(row.task_id, row.session_id, row.tenant_id);
    if (!state || !["completed", "failed", "cancelled"].includes(state.status)) { return null; }
    await this.journal.message(row, "assistant", state.output?.trim() ? state.output : this.cronFallbackOutput(state.status), {
      cronJobId: row.job_id, taskId: row.task_id, status: state.status,
    });
    return state.status === "completed" && state.output?.trim()
      ? { state: "succeeded", output: state.output }
      : { state: "failed", error: state.error ?? "Cron task ended with " + state.status };
  }
  /** Manual runs use the existing TS job store; scheduled runs still use platform claims. */
  async executeJob(jobId: string, message?: string, tenantId = "default-user"): Promise<void> {
    const key = `manual:${jobId}`;
    if (this.activeJobs.has(key)) { return; }
    this.activeJobs.add(key);
    this.activeJobIds.set(key, jobId);
    logInfo(`[CronScheduler] Executing manual job ${jobId}`);
    try {
      const job = await this.service.getJob(jobId, tenantId);
      if (!job) {
        logWarn(`[CronScheduler] Job ${jobId} not found`);
        return;
      }
      if (job.action) {
        throw new CronTerminalError("System cron actions are managed by the tool platform");
      }
      const result = await this.runAgentJob(job, message);
      await this.service.markCompleted(jobId, tenantId);
      logInfo(`[CronScheduler] Manual job ${jobId} completed (${result.turnsUsed} turns, ${result.toolCallsCount} tool calls)`);
    } catch (error) {
      const message = error instanceof Error ? error.message : String(error);
      logErrorOutput(`[CronScheduler] Manual job ${jobId} failed:`, message);
      await this.service.markFailed(jobId, message, tenantId);
    } finally {
      this.activeJobs.delete(key);
      this.activeJobIds.delete(key);
    }
  }
  isJobActive(jobId: string): boolean { return [...this.activeJobIds.values()].includes(jobId); }
  isSessionActive(sessionId: string): boolean { return this.activeSessions.has(sessionId); }
  private async runAgentJob(job: CronJob, message?: string, execution?: CronExecution): Promise<AgentResult> {
    const prompt = message ?? job.message;
    const { getAgentEngine } = await import("../agent/engine/agent-engine-factory.js");
    const { getRepos } = await import("../../store/repos/index.js");

    const repos = await getRepos();
    const tenantId = job.tenantId ?? "default-user";
    const tenantRepos = repos.forTenant(tenantId);
    if (job.kbId && !await tenantRepos.knowledgeBase.get(job.kbId)) {
      throw new Error("Cron knowledge base not found for tenant");
    }

    let sessionId: string;
    if (job.sessionId) {
      if (!await tenantRepos.session.get(job.sessionId)) {
        throw new Error("Cron session not found for tenant");
      }
      const tasks = await tenantRepos.agentTask.listBySession(job.sessionId);
      const hasRunning = tasks.some((task) => ["running", "pending", "awaiting_answer"].includes(task.status));
      if (hasRunning || this.activeSessions.has(job.sessionId)) {
        throw new CronSessionBusyError(job.sessionId);
      }
      sessionId = job.sessionId;
      logInfo(`[CronScheduler] Resuming on existing session ${sessionId}`);
    } else {
      const session = await tenantRepos.session.create(`[定时任务] ${job.name}`);
      sessionId = session.id;
    }

    this.activeSessions.add(sessionId);
    let assistantWritten = false;
    let pendingTaskId: string | undefined;
    let engine: AgentEngine | undefined;
    let generator: AsyncGenerator<AgentEvent, AgentResult> | undefined;

    try {
      if (execution) {
        // Persist intent and the TS identity before any request can reach Java.
        // A crash after this point is reconciled, never automatically submitted again.
        await this.journal.update(execution, { stage: "submitting", sessionId, taskId: randomUUID() });
      }
      const write = (role: "user" | "assistant", text: string, metadata: Record<string,unknown>) => execution
        ? this.journal.message(execution, role, text, metadata)
        : repos.message.create(sessionId, role, text, metadata);
      await write("user", prompt, {
        cronJobId: job.id,
      });

      engine = await getAgentEngine();
      generator = engine.runSingleGenerator({
        input: prompt,
        taskId: execution?.task_id ?? undefined,
        sessionId,
        agentType: job.agentType || "general",
        tenantId,
        scope: job.kbId ? { kbIds: [job.kbId] } : undefined,
      });

      let result: AgentResult | undefined;
      while (true) {
        const next = await generator.next();
        if (next.done) {
          result = next.value;
          break;
        }
        const event = next.value as AgentEvent;
        if (event.type === "start") { pendingTaskId = event.taskId; if (execution) { await this.journal.update(execution, { stage: "running", taskId: event.taskId }); } }
        if (event.type === "ask_user") {
          pendingTaskId = event.taskId;
          await this.answerCronAskUser(engine, event, sessionId, tenantId);
        }
      }

      if (!result) {
        throw new Error("Cron agent run ended without a result");
      }
      pendingTaskId = result.taskId;
      if (execution) { await this.journal.update(execution, { stage: "running", taskId: result.taskId }); }

      // Remote streams can end at a user-answer boundary even after the answer
      // request has started the continuation. Wait for its actual terminal state.
      if (result.status === "awaiting_answer") {
        pendingTaskId = result.taskId;
        result = await this.waitForRemoteCompletion(engine, result, sessionId, tenantId);
      }

      const status = result.status ?? "completed";
      if (["completed", "failed", "cancelled"].includes(status)) { pendingTaskId = undefined; }
      const output = result.output?.trim()
        ? result.output
        : this.cronFallbackOutput(status);
      await write("assistant", output, {
        taskId: result.taskId,
        cronJobId: job.id,
        status,
      });
      assistantWritten = true;

      if (status !== "completed" || !result.output?.trim()) {
        throw new CronTerminalError(status === "completed"
          ? "Cron agent run completed without output"
          : `Cron agent run ended with status ${status}`);
      }

      return result;
    } catch (err) {
      if (pendingTaskId && engine && (!execution || (err instanceof Error && err.message.startsWith("Timed out waiting for")))) {
        await engine.cancel(pendingTaskId, sessionId, tenantId).catch((cancelErr) => {
          logWarn("[CronScheduler] Failed to cancel interrupted cron task:", cancelErr);
        });
      }
      if (!execution && !assistantWritten) {
        const errorMsg = err instanceof Error ? err.message : String(err);
        await repos.message.create(sessionId, "assistant", `定时任务执行失败：${errorMsg}`, {
          cronJobId: job.id,
          status: "failed",
        }).catch((writeErr) => {
          logWarn(`[CronScheduler] Failed to persist cron failure message:`, writeErr);
        });
      }
      throw err;
    } finally {
      await generator?.return(undefined as never).catch((err) => {
        logWarn("[CronScheduler] Failed to close cron agent stream:", err);
      });
      this.activeSessions.delete(sessionId);
    }
  }

  private async waitForRemoteCompletion(
    engine: AgentEngine,
    result: AgentResult,
    sessionId: string,
    tenantId: string,
  ): Promise<AgentResult> {
    const deadline = Date.now() + DEEPANALYZE_CONFIG.agent.engineTimeoutMs;
    while (Date.now() < deadline) {
      const task = await engine.getTaskStatus(result.taskId, sessionId, tenantId);
      if (task && ["completed", "failed", "cancelled"].includes(task.status)) {
        return { ...result, status: task.status as AgentResult["status"], output: task.output ?? "" };
      }
      await new Promise((resolve) => setTimeout(resolve, 500));
    }
    throw new Error("Timed out waiting for cron agent continuation");
  }

  private async answerCronAskUser(
    engine: AgentEngine,
    event: Extract<AgentEvent, { type: "ask_user" }>,
    sessionId: string,
    tenantId: string,
  ): Promise<void> {
    const questionText = event.questions?.length
      ? event.questions.map((item, index) => `${index + 1}. ${item.question}`).join("\n")
      : event.question;
    const answer = `这是定时任务无人值守运行，没有用户可以确认该操作。问题：${questionText}`;

    for (let attempt = 0; attempt < 10; attempt++) {
      const resolved = await engine.resolveUserAnswer(
        event.taskId,
        answer,
        sessionId,
        tenantId,
        event.toolCallId,
      );
      if (resolved) {
        return;
      }
      if (attempt < 9) {
        await new Promise((resolve) => setTimeout(resolve, 500));
      }
    }

    throw new Error(`Timed out waiting for ask_user to become answerable (task ${event.taskId})`);
  }

  private cronFallbackOutput(status: string): string {
    if (status === "cancelled") {
      return "定时任务已取消，未产生文本输出。";
    }
    if (status === "failed") {
      return "定时任务执行失败，未产生文本输出。";
    }
    return "定时任务执行完成，但未产生文本输出。";
  }


}
