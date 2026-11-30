import type { AgentResult } from "../services/agent/types.js";

export type AgentToolCallStatus = "running" | "completed" | "error";

export interface AgentToolCallRecord {
  id: string;
  toolName: string;
  input: Record<string, unknown>;
  output?: string;
  status: AgentToolCallStatus;
}

type FinalToolCall = NonNullable<AgentResult["toolCalls"]>[number];

const LONE_SURROGATE_RE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g;

function normalizeOutput(value: unknown): string | undefined {
  if (value === undefined) { return undefined; }
  const raw = typeof value === "string" ? value : JSON.stringify(value);
  if (raw === undefined) { return undefined; }
  return raw.replace(/\u0000/g, "").replace(LONE_SURROGATE_RE, "\uFFFD");
}

function normalizeTerminalStatus(value: unknown): AgentToolCallStatus | undefined {
  const status = typeof value === "string" ? value.toLowerCase() : "";
  if (status === "completed" || status === "success" || status === "done") {
    return "completed";
  }
  if (status === "failed" || status === "error" || status === "cancelled" || status === "canceled") {
    return "error";
  }
  return undefined;
}

function inputMatches(local: unknown, final: unknown): boolean {
  try {
    return JSON.stringify(local) === JSON.stringify(final);
  } catch {
    return false;
  }
}

function findFinalToolCall(
  local: AgentToolCallRecord,
  finalToolCalls: FinalToolCall[],
  used: Set<number>,
): { detail: FinalToolCall; index: number } | undefined {
  const candidates = finalToolCalls
    .map((detail, index) => ({ detail, index }))
    .filter(({ detail, index }) => !used.has(index) && detail.toolName === local.toolName);

  const exact = candidates.find(({ detail }) => detail.id === local.id);
  if (exact) { return exact; }

  const sameInput = candidates.find(({ detail }) => inputMatches(local.input, detail.input));
  if (sameInput) { return sameInput; }

  return candidates[0];
}

/**
 * Merge terminal tool-call details from AgentResult into the records collected
 * from the live stream. Returns records that need a synthetic tool_result event.
 */
export function backfillFinalToolCalls(
  localToolCalls: AgentToolCallRecord[],
  finalToolCalls: readonly FinalToolCall[] | undefined,
  receivedToolResultIds: ReadonlySet<string> = new Set(),
): AgentToolCallRecord[] {
  if (!finalToolCalls?.length || !localToolCalls.length) { return []; }

  const validFinalToolCalls = finalToolCalls.filter((detail) =>
    typeof detail?.id === "string" && detail.id &&
    typeof detail?.toolName === "string" && detail.toolName &&
    normalizeTerminalStatus(detail.status) !== undefined,
  );
  const used = new Set<number>();
  const backfilledIds = new Set<string>();
  const assignments = new Map<AgentToolCallRecord, {detail: FinalToolCall; index: number}>();

  // Reserve every exact native ID before any legacy fallback can consume it.
  for (const local of localToolCalls) {
    const index = validFinalToolCalls.findIndex((detail, index) => !used.has(index) && detail.id === local.id && detail.toolName === local.toolName);
    if (index >= 0) { assignments.set(local, {detail:validFinalToolCalls[index],index}); used.add(index); }
  }
  for (const local of localToolCalls) {
    if (assignments.has(local)) { continue; }
    const match = findFinalToolCall(local, validFinalToolCalls, used);
    if (match) { assignments.set(local, match); used.add(match.index); }
  }

  for (const local of localToolCalls) {
    const match = assignments.get(local);
    if (!match) { continue; }

    const status = normalizeTerminalStatus(match.detail.status);
    const output = normalizeOutput(match.detail.output);
    const changed = local.status !== status || (output !== undefined && local.output !== output);
    if (local.status === "running") {
      local.status = status;
      if (output !== undefined) {
        local.output = output;
      } else if (local.output === undefined) {
        local.output = status === "error" ? "[tool result unavailable]" : "";
      }
      backfilledIds.add(local.id);
    } else if (local.output === undefined && output !== undefined) {
      local.output = output;
    }
    // Final engine details are authoritative, including corrections to a live result.
    local.status = status;
    if (output !== undefined) { local.output = output; }
    if (changed) { backfilledIds.add(local.id); }
  }

  return localToolCalls.filter((toolCall) =>
    backfilledIds.has(toolCall.id),
  );
}

/** Close tool calls whose terminal detail never arrived, without leaving running state. */
export function finalizeIncompleteToolCalls(
  toolCalls: AgentToolCallRecord[],
  taskStatus: string,
  receivedToolResultIds: ReadonlySet<string> = new Set(),
): AgentToolCallRecord[] {
  if (!["completed", "failed", "cancelled"].includes(taskStatus)) { return []; }
  const status = taskStatus === "completed" ? "completed" : "error";
  const backfilled: AgentToolCallRecord[] = [];

  for (const toolCall of toolCalls) {
    if (toolCall.status !== "running") { continue; }
    const hadStreamResult = receivedToolResultIds.has(toolCall.id);
    toolCall.status = status;
    if (toolCall.output === undefined) {
      toolCall.output = status === "error" ? "[tool result unavailable]" : "";
    }
    if (!hadStreamResult) { backfilled.push(toolCall); }
  }

  return backfilled;
}
