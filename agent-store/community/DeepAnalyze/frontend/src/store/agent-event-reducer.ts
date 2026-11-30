import type { ChatTurnUsage } from "../types/index.js";
import type { EventTracker } from "./event-tracker.js";

export function normalizeToolExecutionStatus(status: unknown): "completed" | "error" | "unavailable" {
  const value = typeof status === "string" ? status.toLowerCase() : "";
  if (value === "unavailable") { return "unavailable"; }
  if (value === "error" || value === "failed" || value === "cancelled" || value === "canceled") {
    return "error";
  }
  return "completed";
}

/**
 * Feed one raw agent SSE event into the timeline tracker.
 *
 * Both normal streaming and refresh reconnect must use this reducer so that
 * new event types cannot become visible in one path and missing in the other.
 * Returns false when the SSE event has already been processed.
 */
export function applyAgentEventToTracker(
  tracker: EventTracker,
  eventName: string,
  data: unknown,
  sseId: string,
): boolean {
  if (tracker.hasSeenSseId(sseId)) { return false; }
  tracker.markSeenSseId(sseId);

  const d = (data ?? {}) as Record<string, any>;
  const turn = typeof d.turn === "number" ? d.turn : undefined;
  switch (eventName) {
    case "thinking_start":
      tracker.thinkingStart(Date.now(), d.reason, turn);
      break;
    case "thinking_delta":
      tracker.thinkingDelta(d.delta, turn);
      break;
    case "thinking_end":
      tracker.thinkingEnd(d.durationMs);
      break;
    case "content_start":
      tracker.contentStart(Date.now(), turn);
      break;
    case "content_delta":
      tracker.contentDelta(d.delta, turn);
      break;
    case "content_end":
      tracker.contentEnd(d.durationMs);
      break;
    case "content_reset":
      tracker.contentReset();
      break;
    case "tool_call":
      tracker.toolCallStart(d.id, d.toolName, d.input, turn);
      break;
    case "tool_result":
      tracker.toolExecEnd(d.id, normalizeToolExecutionStatus(d.status));
      tracker.toolResultStart(d.id);
      tracker.toolResultDelta(d.id, d.output);
      tracker.toolResultEnd(d.id);
      break;
    case "push_content":
      tracker.pushContent({
        pushType: d.type,
        title: d.title,
        content: d.data,
        contentType:
          d.type === "code" ? "text" :
          d.type === "table" ? "text" :
          d.type === "file" ? "url" :
          "markdown",
        metadata: {
          fileName: d.fileName,
          fileSize: d.fileSize,
          mimeType: d.mimeType,
          downloadUrl: d.downloadUrl,
          format: d.format,
          timestamp: d.timestamp,
        },
      });
      break;
    case "push_content_chunk":
      tracker.pushContentChunk(d.itemId, d.chunkIndex, d.chunkCount, d.chunk, d.totalSize);
      break;
    case "subagent_start":
      tracker.subagentStart(d.subAgentId, d.subAgentType, d.parentTaskId, d.goal);
      break;
    case "subagent_end":
      tracker.subagentEnd(d.subAgentId, d.status, d.durationMs, d.summary);
      break;
    case "turn_usage":
      tracker.turnUsage(
        typeof d.turn === "number" ? d.turn : 0,
        (d.usage ?? {}) as ChatTurnUsage,
      );
      break;
    case "done":
      if (d.status !== "awaiting_answer" && d.status !== "recovering") { tracker.finalize(); }
      break;
    case "complete":
    case "error":
    case "cancelled":
      tracker.finalize();
      break;
    default:
      break;
  }
  return true;
}
