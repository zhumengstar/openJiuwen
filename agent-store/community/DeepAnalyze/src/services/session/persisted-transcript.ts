// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { createHash } from "node:crypto";
import type { EntryBase, TranscriptEntry, TurnUsageEntry } from "./entry-types.js";

export interface PersistedTranscriptMessage {
  role: string;
  content: string | null;
  metadata: unknown;
  createdAt: string;
}

export interface PersistedTranscriptOptions {
  sessionId: string;
  taskId: string;
  taskInput?: unknown;
  taskOutput?: unknown;
  taskCreatedAt?: string;
  userMessage?: PersistedTranscriptMessage;
  assistantMessage: PersistedTranscriptMessage;
}

type JsonRecord = Record<string, unknown>;

function isRecord(value: unknown): value is JsonRecord {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function readPersistedMessageMetadata(metadata: unknown): JsonRecord {
  if (isRecord(metadata)) {
    return metadata;
  }
  if (typeof metadata !== "string" || !metadata.trim()) {
    return {};
  }
  try {
    const parsed: unknown = JSON.parse(metadata);
    return isRecord(parsed) ? parsed : {};
  } catch {
    return {};
  }
}

function text(value: unknown): string {
  if (typeof value === "string") {
    return value;
  }
  if (value === undefined || value === null) {
    return "";
  }
  try {
    return JSON.stringify(value) ?? "";
  } catch {
    return String(value);
  }
}

function taskInputText(options: PersistedTranscriptOptions): string {
  if (typeof options.taskInput === "string") {
    return options.taskInput;
  }
  if (isRecord(options.taskInput)) {
    const input = options.taskInput.input ?? options.taskInput.content;
    if (typeof input === "string") {
      return input;
    }
  }
  if (options.taskInput !== undefined && options.taskInput !== null) {
    return text(options.taskInput);
  }
  return options.userMessage?.content ?? "";
}

function isoTimestamp(...values: unknown[]): string {
  for (const value of values) {
    if (typeof value !== "number" && typeof value !== "string") {
      continue;
    }
    const date = new Date(value);
    if (!Number.isNaN(date.getTime())) {
      return date.toISOString();
    }
  }
  return new Date(0).toISOString();
}

function turnOf(event: JsonRecord): number {
  const meta = isRecord(event.meta) ? event.meta : {};
  return typeof meta.turn === "number" && Number.isFinite(meta.turn) ? meta.turn : 0;
}

function base(timestamp: string): EntryBase {
  return { uuid: "", parentUuid: null, timestamp };
}

function deterministicUuid(sessionId: string, taskId: string, index: number, type: string): string {
  const hex = createHash("sha256")
    .update(`${sessionId}\0${taskId}\0${index}\0${type}`)
    .digest("hex")
    .slice(0, 32);
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function usageOf(event: JsonRecord): TurnUsageEntry["usage"] | undefined {
  const meta = isRecord(event.meta) ? event.meta : {};
  if (!isRecord(meta.usage)) {
    return undefined;
  }
  const usage = meta.usage;
  const inputTokens = typeof usage.inputTokens === "number" && Number.isFinite(usage.inputTokens)
    ? usage.inputTokens
    : 0;
  const outputTokens = typeof usage.outputTokens === "number" && Number.isFinite(usage.outputTokens)
    ? usage.outputTokens
    : 0;
  const result: TurnUsageEntry["usage"] = { inputTokens, outputTokens };
  if (typeof usage.cacheReadTokens === "number" && Number.isFinite(usage.cacheReadTokens)) {
    result.cacheReadTokens = usage.cacheReadTokens;
  }
  if (typeof usage.cacheWriteTokens === "number" && Number.isFinite(usage.cacheWriteTokens)) {
    result.cacheWriteTokens = usage.cacheWriteTokens;
  }
  return result;
}

function summaryInput(call: JsonRecord): unknown {
  if (call.input !== undefined) {
    return call.input;
  }
  if (call.fullInput !== undefined) {
    return call.fullInput;
  }
  if (typeof call.inputSummary !== "string") {
    return call.inputSummary ?? {};
  }
  try {
    return JSON.parse(call.inputSummary) as unknown;
  } catch {
    return call.inputSummary;
  }
}

/**
 * Rebuild the existing JSONL transcript contract from remote-mode persistence.
 * Timeline events retain full tool data; legacy toolCalls are summary-only fallback.
 */
export function buildPersistedTaskTranscript(
  options: PersistedTranscriptOptions,
): TranscriptEntry[] {
  const { sessionId, taskId, assistantMessage } = options;
  const metadata = readPersistedMessageMetadata(assistantMessage.metadata);
  const events = Array.isArray(metadata.events) ? metadata.events.filter(isRecord) : [];
  const entries: TranscriptEntry[] = [];
  const fallbackTime = isoTimestamp(options.taskCreatedAt, assistantMessage.createdAt);

  const userContent = taskInputText(options);
  if (userContent) {
    entries.push({
      ...base(isoTimestamp(options.userMessage?.createdAt, options.taskCreatedAt, assistantMessage.createdAt)),
      type: "user",
      content: userContent,
      sessionId,
    });
  }

  const toolUses = new Map<string, { toolName: string; turn: number }>();
  for (const event of events) {
    if (event.type !== "tool_call" || !isRecord(event.meta)) {
      continue;
    }
    const { toolCallId, toolName } = event.meta;
    if (typeof toolCallId === "string" && toolCallId && typeof toolName === "string" && toolName) {
      toolUses.set(toolCallId, { toolName, turn: turnOf(event) });
    }
  }

  let hasContentEvent = false;
  for (const event of events) {
    const meta = isRecord(event.meta) ? event.meta : {};
    const turn = turnOf(event);
    const timestamp = isoTimestamp(event.startedAt, event.completedAt, assistantMessage.createdAt, fallbackTime);
    switch (event.type) {
      case "thinking": {
        const content = text(event.text);
        if (content) {
          entries.push({ ...base(timestamp), type: "thinking", content, turn, taskId });
        }
        break;
      }
      case "content": {
        hasContentEvent = true;
        const content = text(event.text);
        if (content) {
          entries.push({ ...base(timestamp), type: "assistant", content, turn, taskId, isDelta: false });
        }
        break;
      }
      case "tool_call": {
        const toolCallId = typeof meta.toolCallId === "string" ? meta.toolCallId : "";
        const toolName = typeof meta.toolName === "string" ? meta.toolName : "";
        if (toolCallId && toolName) {
          entries.push({
            ...base(timestamp),
            type: "tool_use",
            toolCallId,
            toolName,
            input: meta.toolArgs ?? {},
            turn,
            taskId,
          });
        }
        break;
      }
      case "tool_result": {
        const toolCallId = typeof meta.toolCallId === "string" ? meta.toolCallId : "";
        if (!toolCallId) {
          break;
        }
        const call = toolUses.get(toolCallId);
        entries.push({
          ...base(timestamp),
          type: "tool_result",
          toolCallId,
          toolName: call?.toolName ?? (typeof meta.toolName === "string" ? meta.toolName : "unknown"),
          output: text(event.text),
          ...(event.status === "error" || typeof meta.errorMessage === "string" ? { error: true } : {}),
          turn: call?.turn ?? turn,
          taskId,
        });
        break;
      }
      case "usage": {
        const usage = usageOf(event);
        if (usage) {
          entries.push({ ...base(timestamp), type: "turn_usage", turn, taskId, usage });
        }
        break;
      }
      default:
        break;
    }
  }

  if (events.length === 0 && typeof metadata.thinkingContent === "string" && metadata.thinkingContent) {
    entries.push({
      ...base(fallbackTime),
      type: "thinking",
      content: metadata.thinkingContent,
      turn: 0,
      taskId,
    });
  }

  if (events.length === 0 && Array.isArray(metadata.toolCalls)) {
    for (const value of metadata.toolCalls) {
      if (!isRecord(value)) {
        continue;
      }
      const toolCallId = typeof value.id === "string" ? value.id : "";
      const toolName = typeof value.toolName === "string" ? value.toolName : "";
      if (!toolCallId || !toolName) {
        continue;
      }
      const turn = typeof value.turn === "number" && Number.isFinite(value.turn) ? value.turn : 0;
      entries.push({
        ...base(fallbackTime),
        type: "tool_use",
        toolCallId,
        toolName,
        input: summaryInput(value),
        turn,
        taskId,
      });
      entries.push({
        ...base(fallbackTime),
        type: "tool_result",
        toolCallId,
        toolName,
        output: text(value.fullOutput ?? value.output ?? value.outputSummary),
        ...(value.status === "failed" || value.status === "error" ? { error: true } : {}),
        turn,
        taskId,
      });
    }
  }

  if (!hasContentEvent) {
    const finalContent = text(options.taskOutput) || assistantMessage.content || "";
    if (finalContent) {
      entries.push({
        ...base(isoTimestamp(assistantMessage.createdAt, fallbackTime)),
        type: "assistant",
        content: finalContent,
        turn: 0,
        taskId,
        isDelta: false,
      });
    }
  }

  const uuids = entries.map((entry, index) => deterministicUuid(sessionId, taskId, index, entry.type));
  entries.forEach((entry, index) => {
    entry.uuid = uuids[index];
    entry.parentUuid = index === 0 ? null : uuids[index - 1];
  });
  return entries;
}
