import { buildPushedContentCardFromEvent, buildPushedContentCard, buildPushedFileCard, parseJsonRecord, PushedContentPairer } from './agent-push-content.js';
import { isToolResultError } from '../../services/agent/tool-result-status.js';
// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；合入 923 租户基线：远程 SSE 重连透传 tenantId；Phase 10: 按 openJiuwen 错误码契约透传 SSE 错误；Java API v1.0：路径前缀改为 /api/agents，重连前完成 TS/Java 任务 ID 映射

// =============================================================================
// DeepAnalyze - Remote Agent Stream Adapter
// =============================================================================
// Helpers for SSE event-flow adaptation in the remote Java engine mode.
//
// RemoteAgentEngine.runSingle() consumes Java's SSE stream and forwards each
// event through onEvent, so /run-stream stores events in taskEventBuffer.
//
// For /stream/:taskId, if the task is not in the local buffer (e.g. the TS
// server restarted and the in-memory buffer was lost), we proxy the request
// to Java's /api/agents/stream/:taskId endpoint and transparently forward
// the raw SSE response to the client.
// =============================================================================

import { stream } from "hono/streaming";
import type { Context } from "hono";
import { AGENT_ENGINE_ERROR_CODES, AgentEngineError, getAgentEngineErrorInfo, inferAgentEngineErrorCode, isAgentEngineErrorCode } from "../../services/agent/engine/agent-engine-errors.js";

import { AgentEngineClient, normalizeRemoteSsePayload, mergeRemoteTerminalPayload } from "../../services/agent/engine/agent-engine-client.js";
import { errorMessage } from "../../utils/errors.ts";
import { resolveAgentEngineTaskMapping } from '../../services/agent/engine/agent-task-id-mapper.js';
import { parseSseFrame, readSseFrames } from '../../services/agent/engine/sse-frames.js';
import { taskEventBuffer } from '../../services/agent/task-event-buffer.js';
import type { AgentEvent } from '../../services/agent/types.js';
import type { WorkflowEvent } from '../../services/agent/remote-workflow-types.js';
import { getRepos } from '../../store/repos/index.js';
import { createReplayFrameIdAllocator, mergeReplayMetadata, replayFrameId, type ReplayFrame } from './replay-metadata.js';
import { DEEPANALYZE_CONFIG } from '../../core/config.js';
import { materializePushedContentCard } from '../../services/session/pushed-content-store.js';

/** A resumed Java run finishes outside the original POST request's lifetime. */
async function persistReplayResult(taskId: string, sessionId: string | undefined, tenantId: string | undefined, payload: Record<string, unknown>, frames: ReplayFrame[], fullReplay: boolean): Promise<Record<string, unknown>> {
  const status = typeof payload.status === 'string' ? payload.status : 'completed';
  if (!['completed', 'failed', 'cancelled', 'awaiting_answer'].includes(status)) { return payload; }
  const repos = await getRepos();
  const scopedRepos = tenantId ? repos.forTenant(tenantId) : repos;
  const task = await scopedRepos.agentTask.get(taskId);
  if (!task || task.sessionId !== sessionId) { return payload; }
  const output = typeof payload.output === 'string' ? payload.output : typeof payload.question === 'string' ? payload.question : undefined;
  const error = typeof payload.error === 'string' ? payload.error : undefined;
  await scopedRepos.agentTask.updateStatus(taskId, status, output, error);
  const canonical = await scopedRepos.agentTask.get(taskId);
  let terminalPayload = payload;
  if (canonical && ['completed', 'failed', 'cancelled'].includes(canonical.status)) {
    terminalPayload = { ...payload, status: canonical.status };
    if (typeof canonical.output === 'string') { terminalPayload.output = canonical.output; }
    else { delete terminalPayload.output; }
    if (typeof canonical.error === 'string') { terminalPayload.error = canonical.error; }
    else { delete terminalPayload.error; }
  }
  if (!sessionId) { return terminalPayload; }
  const messages = await repos.message.list(sessionId);
  for (const message of messages) {
    if (message.role !== 'assistant') { continue; }
    let metadata: Record<string, unknown> = {};
    try { metadata = typeof message.metadata === 'string' ? JSON.parse(message.metadata) : message.metadata ?? {}; } catch { continue; }
    if (metadata.taskId === taskId) {
      const projectedFrames = frames.map((frame, index) =>
        index === frames.length - 1 && (frame.event === 'done' || frame.event === 'task_complete')
          ? { ...frame, data: terminalPayload }
          : frame,
      );
      const nextMetadata = mergeReplayMetadata(metadata, projectedFrames, fullReplay);
      if (terminalPayload.usage && typeof terminalPayload.usage === 'object') { nextMetadata.usage = terminalPayload.usage; }
      const canonicalOutput = typeof terminalPayload.output === 'string' ? terminalPayload.output : undefined;
      await repos.message.updateContent(message.id, canonicalOutput ?? message.content, nextMetadata);
      return terminalPayload;
    }
  }
  return terminalPayload;
}

async function readPersistedReplayFrames(taskId: string, sessionId: string | undefined): Promise<ReplayFrame[]> {
  if (!sessionId) { return []; }
  const repos = await getRepos();
  const messages = await repos.message.list(sessionId);
  for (const message of messages) {
    if (message.role !== 'assistant') { continue; }
    let metadata: Record<string, unknown>;
    try { metadata = typeof message.metadata === 'string' ? JSON.parse(message.metadata) : message.metadata ?? {}; } catch { continue; }
    if (metadata.taskId === taskId && Array.isArray(metadata.remoteReplayFrames)) {
      return metadata.remoteReplayFrames as ReplayFrame[];
    }
  }
  return [];
}

export type RemoteWorkflowAgentEvent = Extract<AgentEvent, { type: WorkflowEvent["type"] }>;
type RemoteAskUserEvent = Extract<AgentEvent, { type: "ask_user" }>;

/** Forward a Java workflow event without changing its payload or SSE resume ID. */
export function pushRemoteWorkflowEvent(
  taskId: string,
  event: RemoteWorkflowAgentEvent,
): void {
  taskEventBuffer.push(taskId, "workflow_event", event, event.sseId);
}

/** Preserve ask_user metadata needed by permission-aware frontend states. */
export function remoteAskUserEventData(
  taskId: string,
  event: RemoteAskUserEvent,
): {
  taskId: string;
  question: string;
  options: NonNullable<RemoteAskUserEvent["options"]>;
  toolCallId?: string;
  kind?: string;
  toolName?: string;
  questions?: NonNullable<RemoteAskUserEvent["questions"]>;
  commandSummary?: string;
  matchedRules?: string[];
  fileGuardHits?: string[];
  riskHint?: string;
  decision?: string;
  actions?: string[];
} {
  return {
    taskId,
    question: event.question,
    options: event.options ?? [],
    ...(event.toolCallId ? { toolCallId: event.toolCallId } : {}),
    ...(event.kind ? { kind: event.kind } : {}),
    ...(event.toolName ? { toolName: event.toolName } : {}),
    ...(event.questions ? { questions: event.questions } : {}),
    ...(event.commandSummary ? { commandSummary: event.commandSummary } : {}),
    ...(event.matchedRules ? { matchedRules: event.matchedRules } : {}),
    ...(event.fileGuardHits ? { fileGuardHits: event.fileGuardHits } : {}),
    ...(event.riskHint ? { riskHint: event.riskHint } : {}),
    ...(event.decision ? { decision: event.decision } : {}),
    ...(event.actions ? { actions: event.actions } : {}),
  };
}

/** Convert a non-2xx Java stream response to the shared HTTP error contract. */
async function streamResponseError(c: Context, response: Response): Promise<Response> {
  const text = await response.text().catch(() => "");
  let payload: Record<string, unknown> = {};
  try {
    const parsed = JSON.parse(text) as unknown;
    if (parsed && typeof parsed === "object") { payload = parsed as Record<string, unknown>; }
  } catch {
    // HTTP status is still enough to infer the contract code.
  }

  const rawCode = payload.code ?? payload.errorCode;
  const code = isAgentEngineErrorCode(rawCode)
    ? rawCode
    : inferAgentEngineErrorCode(response.status);
  const engineMessage =
    (payload.error as string | undefined) ??
    (payload.message as string | undefined) ??
    `HTTP ${response.status}`;
  const info = getAgentEngineErrorInfo(
    new AgentEngineError(code, engineMessage, {
      context: "Java stream error",
      responseStatus: response.status,
    }),
  );
  return c.json(
    { error: info.message, ...(info.code ? { code: info.code } : {}) },
    info.httpStatus,
  );
}


/**
 * Proxy a reconnect stream from the Java AgentEngine service.
 *
 * Used by /stream/:taskId when the task is not found in the local
 * taskEventBuffer (typically after a TS server restart). Fetches Java's
 * /api/agents/stream/:taskId and pipes the raw SSE response to the client.
 *
 * Supports Last-Event-ID for resume — the header/query is forwarded to Java
 * so only events after the last received ID are replayed.
 */
export async function proxyRemoteStream(
  c: Context,
  taskId: string,
  lastEventId?: string | null,
  sessionId?: string,
  tenantId?: string,
): Promise<Response> {
  const mapping = await resolveAgentEngineTaskMapping(taskId, tenantId);
  const engineTaskId = mapping?.engineTaskId;
  if (!engineTaskId) {
    return c.json(
      { error: 'Task not found or engine task mapping expired', code: AGENT_ENGINE_ERROR_CODES.validation },
      404,
    );
  }

  const client = new AgentEngineClient();
  const controller = new AbortController();
  let resp: Response;

  try {
    resp = await client.proxyStream(engineTaskId, lastEventId, mapping?.sessionId ?? sessionId, tenantId, controller.signal);
  } catch (err) {
    const info = getAgentEngineErrorInfo(err);
    return c.json(
      { error: info.message, ...(info.code ? { code: info.code } : {}) },
      info.httpStatus,
    );
  }

  if (resp.status === 404) {
    return c.json({ error: "Task not found", code: AGENT_ENGINE_ERROR_CODES.validation }, 404);
  }
  if (!resp.ok) {
    return streamResponseError(c, resp);
  }

  // SSE response headers
  c.header("Content-Type", "text/event-stream");
  c.header("Cache-Control", "no-cache");
  c.header("Connection", "keep-alive");
  c.header("X-Accel-Buffering", "no");

  return stream(c, async (s) => {
    if (!resp.body) {
      s.write(
        `event: error\ndata: ${JSON.stringify({
          taskId,
          error: "No response body from Java service",
          code: AGENT_ENGINE_ERROR_CODES.internal,
        })}\n\n`,
      );
      return;
    }

    let aborted = false;
    const frames = readSseFrames(resp.body);
    const replay: ReplayFrame[] = [];
    const toolIds = new Map<string, string>();
    const pushPairer = new PushedContentPairer();
    let frameIdAllocator: Promise<ReturnType<typeof createReplayFrameIdAllocator>> | undefined;
    const nextReplayFrameId = async (javaId: string | undefined, event: string, data: unknown): Promise<string> => {
      if (javaId !== undefined) { return replayFrameId(javaId, event, data); }
      frameIdAllocator ??= readPersistedReplayFrames(taskId, mapping?.sessionId ?? sessionId)
        .then(previousFrames => createReplayFrameIdAllocator(previousFrames, !lastEventId));
      return (await frameIdAllocator)(undefined, event, data);
    };
    let terminalPayload: Record<string, unknown> | undefined;

    s.onAbort(() => {
      aborted = true;
      controller.abort();
      void frames.return(undefined).catch(() => {});
    });

    // Keepalive heartbeat (same cadence as local SSE routes)
    const keepalive = setInterval(() => {
      if (!aborted) { s.write(": keepalive\n\n"); }
    }, 15_000);
    if (keepalive.unref) { keepalive.unref(); }

    try {
      for await (const frame of frames) {
        if (aborted) { break; }
        const parsed = parseSseFrame(frame);
        if (!parsed.data) { continue; }
        try {
          let payload = normalizeRemoteSsePayload(parsed, JSON.parse(parsed.data));
          if (['complete', 'done', 'task_complete'].includes(String(payload.type))) {
            payload = mergeRemoteTerminalPayload(payload, terminalPayload);
            terminalPayload = payload;
          }
          if (payload.taskId === engineTaskId) { payload.taskId = taskId; }
          const type = String(payload.type ?? parsed.event);
          const eventName = type.startsWith('workflow_') ? 'workflow_event' : type === 'text_delta' ? 'content_delta' : type === 'task_complete' ? 'done' : type;
          // Allocate the fallback ID from the original frame exactly once. Both
          // tool fallback IDs and replay persistence must reuse this identity.
          const frameId = await nextReplayFrameId(parsed.id, type, payload);
          pushPairer.beginFrame();
          let forwardPayload = true;
          if (type === 'tool_call') {
            payload.id ??= payload.toolCallId ?? `replay-tool-${frameId}`;
            toolIds.set(String(payload.toolName), String(payload.id));
          } else if (type === 'push_content') {
            const card = buildPushedContentCardFromEvent(payload as never);
            if (card) {
              const materializedCard = materializePushedContentCard(card, mapping?.sessionId ?? sessionId, DEEPANALYZE_CONFIG.dataDir);
              if (!materializedCard.downloadUrl) {
                delete payload.downloadUrl;
                delete payload.fileSize;
              }
              forwardPayload = pushPairer.shouldEmitNative(materializedCard);
              Object.assign(payload, materializedCard);
            }
          } else if (type === 'tool_result') {
            payload.status = isToolResultError(payload.result, payload.status, payload.isError) ? 'error' : 'complete';
            payload.id ??= payload.toolCallId ?? toolIds.get(String(payload.toolName));
            payload.output ??= typeof payload.result === 'string' ? payload.result : JSON.stringify(payload.result ?? '');
            const specialResult = parseJsonRecord(payload.result);
            const card = payload.toolName === 'push_content' && specialResult ? buildPushedContentCard(specialResult) : payload.toolName === 'push_file' && specialResult ? buildPushedFileCard(specialResult) : null;
            if (card && specialResult) {
              const materializedCard = materializePushedContentCard(card, mapping?.sessionId ?? sessionId, DEEPANALYZE_CONFIG.dataDir);
              const materializedResult = { ...specialResult, ...materializedCard };
              if (!materializedCard.downloadUrl) {
                delete materializedResult.downloadUrl;
                delete materializedResult.fileSize;
              }
              const materializedOutput = JSON.stringify(materializedResult);
              payload.result = typeof payload.result === 'string' ? materializedOutput : materializedResult;
              payload.output = materializedOutput;
              if (pushPairer.shouldEmitSynthetic(materializedCard)) {
                await s.write(`event: push_content\ndata: ${JSON.stringify(materializedCard)}\n\n`);
              }
            }
          }
          // Suppression is presentation-only; retain both Java frames for exact replay and pairing.
          replay.push({ id: frameId, event: type, data: payload, timestamp: Date.now() });
          if (type === 'done' || type === 'task_complete') {
            payload = await persistReplayResult(taskId, mapping?.sessionId ?? sessionId, tenantId, payload, replay, !lastEventId);
            replay[replay.length - 1]!.data = payload;
            terminalPayload = payload;
          }
          if (forwardPayload) {
            await s.write(`${parsed.id !== undefined ? `id: ${parsed.id}\n` : ''}event: ${eventName}\ndata: ${JSON.stringify(payload)}\n\n`);
          }
        } catch (error) {
          if (error instanceof SyntaxError) { await s.write(frame + '\n\n'); }
          else { throw error; }
        }
      }
    } catch (err) {
      if (!aborted) {
        s.write(
          `event: error\ndata: ${JSON.stringify({
            taskId,
            error: errorMessage(err),
            code: AGENT_ENGINE_ERROR_CODES.internal,
          })}\n\n`,
        );
      }
    } finally {
      clearInterval(keepalive);
      await frames.return(undefined).catch(() => {});
    }
  });
}
