// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号；日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Workflow State Store
// Manages active multi-agent workflow state driven by WebSocket events
// =============================================================================

import { create } from "zustand";
import { api } from "../api/client.js";
import type { PanelMode } from "../components/teams/panel-mode.js";
import { logInfo, logWarn } from '../../../src/utils/logger.js';


// ---------------------------------------------------------------------------
// Types
// ---------------------------------------------------------------------------

export type AgentMessageType = "thinking" | "tool_call" | "tool_result" | "chunk" | "output" | "error";

export interface AgentMessage {
  type: AgentMessageType;
  content: string;
  toolName?: string;
  toolCallId?: string;
  input?: Record<string, unknown>;
}

export interface AgentState {
  /** Logical member identity. Parallel runs may share this value. */
  agentId: string;
  /** Execution identity used as the map key when supplied by the engine. */
  agentRunId?: string;
  role: string;
  task: string;
  status: "queued" | "running" | "waiting" | "completed" | "error" | "cancelled" | "skipped";
  duration: number;
  toolCallCount: number;
  progress: number;
  resultSummary?: string;
  errorCode?: string;
  messages: AgentMessage[];
}

export interface ActiveWorkflow {
  workflowId: string;
  sessionId: string;
  teamName: string;
  mode: string;
  startedAt: string;
  agents: Map<string, AgentState>;
  /**
   * True when this card was created from REST fallback (reconnectToRunningTask)
   * rather than a real workflow_start event. Placeholder cards can be
   * overwritten by a subsequent real workflow_start event so the user sees
   * the true teamName/mode/agentCount instead of fallback values.
   */
  isPlaceholder?: boolean;
}

export interface WorkflowState {
  // Data – keyed by workflowId
  activeWorkflows: Map<string, ActiveWorkflow>;

  // Event handlers – called by the WebSocket handler in chat.ts
  handleWorkflowStart: (event: {
    workflowId: string;
    sessionId?: string;
    teamName: string;
    mode: string;
    agentCount: number;
    /**
     * True when called from REST fallback (reconnectToRunningTask). The card
     * is marked as a placeholder so a later real workflow_start event can
     * overwrite the fallback teamName/mode with real values.
     */
    isPlaceholder?: boolean;
  }) => void;

  handleAgentStart: (event: {
    workflowId: string;
    agentId: string;
    agentRunId?: string;
    role: string;
    task: string;
  }) => void;

  handleAgentToolCall: (event: {
    workflowId: string;
    agentId: string;
    agentRunId?: string;
    toolName: string;
    toolCallId?: string;
    input: Record<string, unknown>;
  }) => void;

  handleAgentToolResult: (event: {
    workflowId: string;
    agentId: string;
    agentRunId?: string;
    toolName: string;
    toolCallId?: string;
    output: string;
  }) => void;

  handleAgentChunk: (event: {
    workflowId: string;
    agentId: string;
    agentRunId?: string;
    content: string;
  }) => void;

  handleAgentComplete: (event: {
    workflowId: string;
    agentId: string;
    agentRunId?: string;
    status?: string;
    output?: string;
    resultSummary?: string;
    error?: string;
    errorCode?: string;
    duration: number;
  }) => void;

  handleWorkflowComplete: (event: {
    workflowId: string;
    status: string;
    duration: number;
  }) => void;

  // Manual clean-up
  clearWorkflow: (workflowId: string) => void;

  // UI state
  expandedAgentId: string | null;
  panelExpanded: boolean;
  setExpandedAgentId: (id: string | null) => void;
  setPanelExpanded: (expanded: boolean) => void;

  // ----- Compaction UI state (see docs/superpowers/specs/2026-06-27-subagent-panel-compaction-design.md) -----

  /** Explicit global expand/collapse command. Null restores automatic mode selection. */
  globalPanelMode: PanelMode | null;
  /** Changes whenever a global command is issued, resetting local detail expansion. */
  panelModeRevision: number;
  /** Per-workflow manual override, used when no explicit global mode is active. */
  userOverride: Map<string, PanelMode>;
  /** Apply a global mode and clear stale per-workflow overrides. */
  setGlobalPanelMode: (mode: PanelMode | null) => void;
  /** Set/clear per-workflow override. Pass null to clear. */
  setUserOverride: (workflowId: string, mode: PanelMode | null) => void;
}

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

/** Convenience wrapper to update a single workflow inside the Map immutably. */
function updateWorkflow(
  map: Map<string, ActiveWorkflow>,
  workflowId: string,
  updater: (wf: ActiveWorkflow) => ActiveWorkflow,
): Map<string, ActiveWorkflow> {
  const wf = map.get(workflowId);
  if (!wf) { return map; }
  const next = new Map(map);
  next.set(workflowId, updater(wf));
  return next;
}

/** Convenience wrapper to update one execution instance inside a workflow. */
function updateAgent(
  agents: Map<string, AgentState>,
  identity: { agentId: string; agentRunId?: string },
  updater: (agent: AgentState) => AgentState,
): Map<string, AgentState> {
  const key = identity.agentRunId ?? identity.agentId;
  const existing = agents.get(key);
  const next = new Map(agents);
  const base: AgentState = existing ?? {
    agentId: identity.agentId,
    ...(identity.agentRunId ? { agentRunId: identity.agentRunId } : {}),
    role: identity.agentId,
    task: "",
    status: "running",
    duration: 0,
    toolCallCount: 0,
    progress: 0,
    messages: [],
  };
  next.set(key, updater(base));
  return next;
}

function terminalAgentStatus(status?: string, error?: string): AgentState["status"] {
  const normalized = status?.toLowerCase();
  if (normalized === "cancelled" || normalized === "canceled") { return "cancelled"; }
  if (normalized === "skipped") { return "skipped"; }
  if (error || normalized === "error" || normalized === "failed") { return "error"; }
  return "completed";
}

// ---------------------------------------------------------------------------
// Store
// ---------------------------------------------------------------------------

export const useWorkflowStore = create<WorkflowState>((set, get) => ({
  activeWorkflows: new Map(),
  expandedAgentId: null,
  panelExpanded: false,
  globalPanelMode: null,
  panelModeRevision: 0,
  userOverride: new Map(),

  // ---- Workflow lifecycle ----

  handleWorkflowStart: (event) => {
    set((state) => {
      const next = new Map(state.activeWorkflows);
      const existing = next.get(event.workflowId);
      if (existing) {
        // Don't overwrite a real (non-placeholder) card — prevents duplicate
        // SSE+WebSocket events from resetting agent statuses.
        // BUT: if the existing card is a placeholder (created by REST fallback),
        // allow the real event to overwrite teamName/mode while preserving
        // startedAt and agent state.
        if (!existing.isPlaceholder) {
          return state;
        }
        next.set(event.workflowId, {
          ...existing,
          teamName: event.teamName ?? existing.teamName,
          mode: event.mode ?? existing.mode,
          isPlaceholder: event.isPlaceholder ?? false,
        });
        return { activeWorkflows: next };
      }
      next.set(event.workflowId, {
        workflowId: event.workflowId,
        sessionId: event.sessionId || "",
        teamName: event.teamName,
        mode: event.mode,
        startedAt: new Date().toISOString(),
        agents: new Map(),
        isPlaceholder: event.isPlaceholder ?? false,
      });
      return { activeWorkflows: next };
    });
  },

  handleAgentStart: (event) => {
    set((state) => ({
      activeWorkflows: updateWorkflow(state.activeWorkflows, event.workflowId, (wf) => {
        const key = event.agentRunId ?? event.agentId;
        const nextAgents = new Map(wf.agents);
        // A replayed start must not reset an instance that already reached a
        // terminal state. A new run of the same logical agent has a new key.
        const existing = nextAgents.get(key);
        if (existing && ["completed", "error", "cancelled", "skipped"].includes(existing.status)) {
          return wf;
        }
        nextAgents.set(key, {
          agentId: event.agentId,
          ...(event.agentRunId ? { agentRunId: event.agentRunId } : {}),
          role: event.role,
          task: event.task,
          status: "running",
          duration: existing?.duration ?? 0,
          toolCallCount: existing?.toolCallCount ?? 0,
          progress: existing?.progress ?? 0,
          messages: existing?.messages ?? [],
        });
        return { ...wf, agents: nextAgents };
      }),
    }));
  },

  handleAgentToolCall: (event) => {
    set((state) => ({
      activeWorkflows: updateWorkflow(state.activeWorkflows, event.workflowId, (wf) => ({
        ...wf,
        agents: updateAgent(wf.agents, event, (agent) => ({
          ...agent,
          toolCallCount: agent.toolCallCount + 1,
          messages: [
            ...agent.messages,
            {
              type: "tool_call" as const,
              content: `${event.toolName}(${JSON.stringify(event.input)})`,
              toolName: event.toolName,
              ...(event.toolCallId ? { toolCallId: event.toolCallId } : {}),
              input: event.input,
            },
          ].slice(-200),
        })),
      })),
    }));
  },

  handleAgentToolResult: (event) => {
    set((state) => ({
      activeWorkflows: updateWorkflow(state.activeWorkflows, event.workflowId, (wf) => ({
        ...wf,
        agents: updateAgent(wf.agents, event, (agent) => ({
          ...agent,
          messages: [
            ...agent.messages,
            {
              type: "tool_result" as const,
              content: typeof event.output === "string" ? event.output : JSON.stringify(event.output),
              toolName: event.toolName,
              ...(event.toolCallId ? { toolCallId: event.toolCallId } : {}),
            },
          ].slice(-200),
        })),
      })),
    }));
  },

  handleAgentChunk: (event) => {
    set((state) => ({
      activeWorkflows: updateWorkflow(state.activeWorkflows, event.workflowId, (wf) => ({
        ...wf,
        agents: updateAgent(wf.agents, event, (agent) => ({
          ...agent,
          messages: [
            ...agent.messages,
            { type: "chunk" as const, content: event.content },
          ].slice(-200),
        })),
      })),
    }));
  },

  handleAgentComplete: (event) => {
    set((state) => ({
      activeWorkflows: updateWorkflow(state.activeWorkflows, event.workflowId, (wf) => ({
        ...wf,
        agents: updateAgent(wf.agents, event, (agent) => ({
          ...agent,
          status: terminalAgentStatus(event.status, event.error),
          duration: event.duration,
          progress: 100,
          ...(event.resultSummary || event.output
            ? { resultSummary: event.resultSummary ?? event.output }
            : {}),
          ...(event.errorCode ? { errorCode: event.errorCode } : {}),
          messages: event.error
            ? [...agent.messages, { type: "error" as const, content: event.error }].slice(-200)
            : event.output || event.resultSummary
              ? [...agent.messages, { type: "output" as const, content: event.output ?? event.resultSummary ?? "" }].slice(-200)
              : agent.messages,
        })),
      })),
    }));
  },

  handleWorkflowComplete: (event) => {
    // Terminal workflows are persisted by the backend; remove their transient UI cards immediately.
    logInfo(`[UI] handleWorkflowComplete wfId=${event.workflowId} status=${event.status}; clearing immediately`);
    get().clearWorkflow(event.workflowId);
  },

  clearWorkflow: (workflowId) => {
    logInfo(`[UI] clearWorkflow wfId=${workflowId}`);
    set((state) => {
      const next = new Map(state.activeWorkflows);
      next.delete(workflowId);
      // Also clear per-workflow override so the Map doesn't grow unbounded.
      const nextOverride = new Map(state.userOverride);
      nextOverride.delete(workflowId);
      return {
        activeWorkflows: next,
        expandedAgentId: null,
        panelExpanded: false,
        userOverride: nextOverride,
      };
    });
  },

  setGlobalPanelMode: (mode) => {
    set((state) => ({
      globalPanelMode: mode,
      panelModeRevision: state.panelModeRevision + 1,
      userOverride: new Map(),
    }));
  },

  setUserOverride: (workflowId, mode) => {
    set((state) => {
      const next = new Map(state.userOverride);
      if (mode === null) {
        next.delete(workflowId);
      } else {
        next.set(workflowId, mode);
      }
      return { userOverride: next };
    });
  },

  setExpandedAgentId: (id) => {
    set({ expandedAgentId: id });
  },

  setPanelExpanded: (expanded) => {
    set({ panelExpanded: expanded });
  },
}));

/**
 * Normalize workflow events from SSE and WebSocket into the same execution-
 * instance updates. Keeping this mapping beside the store prevents reconnects
 * from losing fields that the live WebSocket path already handles.
 */
export function dispatchWorkflowEvent(
  event: Record<string, any>,
  subscriptions?: {
    subscribe?: (workflowIds: string[]) => void;
    unsubscribe?: (workflowIds: string[]) => void;
  },
): void {
  const store = useWorkflowStore.getState();
  const workflowId = event.workflowId as string;
  const agentId = event.agentId as string;
  const agentRunId = typeof event.agentRunId === "string" ? event.agentRunId : undefined;
  const identity = { workflowId, agentId, ...(agentRunId ? { agentRunId } : {}) };

  switch (event.type) {
    case "workflow_start":
      store.handleWorkflowStart(event as any);
      subscriptions?.subscribe?.([workflowId]);
      break;
    case "workflow_agent_start":
      store.handleAgentStart({
        ...identity,
        role: (event.role ?? agentId) as string,
        task: (event.task ?? "") as string,
      });
      break;
    case "workflow_agent_tool_call":
      store.handleAgentToolCall({
        ...identity,
        toolName: (event.toolName ?? event.tool ?? "") as string,
        toolCallId: (event.toolCallId ?? event.id) as string | undefined,
        input: ((event.input ?? event.args ?? {}) as Record<string, unknown>),
      });
      break;
    case "workflow_agent_tool_result":
      store.handleAgentToolResult({
        ...identity,
        toolName: (event.toolName ?? event.tool ?? "") as string,
        toolCallId: (event.toolCallId ?? event.id) as string | undefined,
        output: (event.output ?? event.result ?? "") as string,
      });
      break;
    case "workflow_agent_chunk":
      store.handleAgentChunk({
        ...identity,
        content: (event.content ?? event.chunk ?? "") as string,
      });
      break;
    case "workflow_agent_complete": {
      const status = event.status as string | undefined;
      const failed = status === "error" || status === "failed";
      const errorMessage = typeof event.error === "string" && event.error.trim()
        ? event.error
        : failed ? event.errorCode ?? status : undefined;
      store.handleAgentComplete({
        ...identity,
        status,
        output: (event.output ?? event.resultSummary ?? event.summary) as string | undefined,
        resultSummary: (event.resultSummary ?? event.summary ?? event.output) as string | undefined,
        error: errorMessage as string | undefined,
        errorCode: event.errorCode as string | undefined,
        duration: (event.durationMs ?? event.duration ?? 0) as number,
      });
      break;
    }
    case "workflow_complete":
      store.handleWorkflowComplete({
        workflowId,
        status: event.status as string,
        duration: (event.totalDuration ?? event.durationMs ?? event.duration ?? 0) as number,
      });
      subscriptions?.unsubscribe?.([workflowId]);
      break;
    default:
      break;
  }
}

// Expose store to window for E2E testing
if (typeof window !== "undefined") {
  (window as any).__WORKFLOW_STORE__ = useWorkflowStore;
}

// ---------------------------------------------------------------------------
// Watchdog: periodically checks for stale workflow cards whose events may
// have been lost. If a workflow exceeds expectedMaxDurationMs without
// receiving workflow_complete, the watchdog queries the REST API and
// forces cleanup (handleWorkflowComplete or clearWorkflow).
// ---------------------------------------------------------------------------

const WATCHDOG_INTERVAL_MS = 30_000;
const DEFAULT_MAX_DURATION_MS = 10 * 60 * 1000; // 10 minutes

if (typeof window !== "undefined") {
  const watchdog = setInterval(async () => {
    const state = useWorkflowStore.getState();
    const now = Date.now();
    for (const [wfId, wf] of state.activeWorkflows) {
      const startedAtMs = new Date(wf.startedAt).getTime();
      const elapsed = now - startedAtMs;
      if (elapsed < DEFAULT_MAX_DURATION_MS) { continue; }

      logWarn(`[UI] watchdog: wfId=${wfId} exceeded max duration (${elapsed}ms); checking server state`);
      try {
        const { workflows } = await api.listSessionWorkflows(wf.sessionId);
        const serverWf = workflows.find((w) => w.workflowId === wfId);
        if (!serverWf) {
          // Workflow no longer on server — event was lost; force cleanup
          logWarn(`[UI] watchdog: wfId=${wfId} not found on server; forcing clearWorkflow`);
          state.clearWorkflow(wfId);
        } else if (
          serverWf.status === "completed" ||
          serverWf.status === "failed" ||
          serverWf.status === "cancelled"
        ) {
          // Workflow finished but complete event was lost — force completion
          logWarn(`[UI] watchdog: wfId=${wfId} server status=${serverWf.status}; forcing handleWorkflowComplete`);
          state.handleWorkflowComplete({
            workflowId: wfId,
            status: serverWf.status,
            duration: serverWf.durationMs ?? elapsed,
          });
        } else {
          // Still running on server — keep waiting but log
          logWarn(`[UI] watchdog: wfId=${wfId} still running on server after ${elapsed}ms`);
        }
      } catch (err) {
        logWarn(`[UI] watchdog: failed to check wfId=${wfId}:`, err);
      }
    }
  }, WATCHDOG_INTERVAL_MS);
  if (watchdog.unref) { watchdog.unref(); }
}
