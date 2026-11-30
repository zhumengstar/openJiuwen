import { describe, expect, it } from "vitest";
import { buildPersistedTaskTranscript } from "../persisted-transcript.js";

const baseOptions = {
  sessionId: "session-1",
  taskId: "task-1",
  taskInput: "question",
  taskOutput: "final answer",
  taskCreatedAt: "2026-11-11T00:00:00.000Z",
  userMessage: {
    role: "user",
    content: "question",
    metadata: null,
    createdAt: "2026-11-11T00:00:00.100Z",
  },
};

describe("persisted remote task transcript", () => {
  it("preserves full timeline content, usage and tool data without duplicating the final answer", () => {
    const toolCallId = "call-1";
    const result = buildPersistedTaskTranscript({
      ...baseOptions,
      assistantMessage: {
        role: "assistant",
        content: "final answer",
        createdAt: "2026-11-11T00:00:01.000Z",
        metadata: JSON.stringify({
          taskId: "task-1",
          events: [
            { id: "e1", type: "thinking", text: "reasoning", startedAt: 1000, meta: { turn: 2 } },
            { id: "e2", type: "usage", text: "", startedAt: 1100, meta: { turn: 2, usage: { inputTokens: 10, outputTokens: 3, cacheReadTokens: 4 } } },
            { id: "e3", type: "tool_call", text: "", startedAt: 1200, meta: { turn: 2, toolCallId, toolName: "doc_grep", toolArgs: { pattern: "56000", maxResults: 50 } } },
            { id: "e4", type: "tool_result", text: "{\"totalMatches\":3}", startedAt: 1300, meta: { toolCallId } },
            { id: "e5", type: "content", text: "streamed answer", startedAt: 1400, meta: { turn: 2 } },
          ],
        }),
      },
    });

    expect(result.map((entry) => entry.type)).toEqual([
      "user", "thinking", "turn_usage", "tool_use", "tool_result", "assistant",
    ]);
    expect(result[0]).toMatchObject({ type: "user", content: "question", parentUuid: null });
    expect(result[1]).toMatchObject({ type: "thinking", content: "reasoning", turn: 2, timestamp: "1970-01-01T00:00:01.000Z" });
    expect(result[2]).toMatchObject({ type: "turn_usage", usage: { inputTokens: 10, outputTokens: 3, cacheReadTokens: 4 } });
    expect(result[3]).toMatchObject({ type: "tool_use", toolCallId, toolName: "doc_grep", input: { pattern: "56000", maxResults: 50 }, turn: 2 });
    expect(result[4]).toMatchObject({ type: "tool_result", toolCallId, toolName: "doc_grep", output: "{\"totalMatches\":3}", turn: 2 });
    expect(result.filter((entry) => entry.type === "assistant")).toHaveLength(1);
    expect(result[5]).toMatchObject({ content: "streamed answer" });
    expect(result[5].parentUuid).toBe(result[4].uuid);
  });

  it("keeps the authoritative final output when events contain no content", () => {
    const result = buildPersistedTaskTranscript({
      ...baseOptions,
      assistantMessage: {
        role: "assistant",
        content: "partial assistant message",
        metadata: { taskId: "task-1", events: [{ type: "thinking", text: "reasoning", startedAt: 1000 }] },
        createdAt: "2026-11-11T00:00:01.000Z",
      },
    });
    expect(result.at(-1)).toMatchObject({ type: "assistant", content: "final answer" });
  });

  it("preserves multiple content events without appending differently formatted task output", () => {
    const result = buildPersistedTaskTranscript({
      ...baseOptions,
      taskOutput: "# Conclusion\n\n1. first\n2. second",
      assistantMessage: {
        role: "assistant",
        content: "# Conclusion\n\n1. first\n2. second",
        metadata: {
          taskId: "task-1",
          events: [
            { type: "content", text: "I will inspect the evidence.", startedAt: 1000 },
            { type: "content", text: "The evidence is consistent.", startedAt: 1100 },
            { type: "content", text: "# Conclusion\n1. first\n2. second", startedAt: 1200 },
          ],
        },
        createdAt: "2026-11-11T00:00:01.000Z",
      },
    });

    const assistantContents = result.flatMap((entry) =>
      entry.type === "assistant" ? [entry.content] : []);
    expect(assistantContents).toEqual([
      "I will inspect the evidence.",
      "The evidence is consistent.",
      "# Conclusion\n1. first\n2. second",
    ]);
    expect(assistantContents).not.toContain("# Conclusion\n\n1. first\n2. second");
  });

  it("uses legacy tool summaries only when timeline events are unavailable", () => {
    const result = buildPersistedTaskTranscript({
      ...baseOptions,
      taskOutput: undefined,
      assistantMessage: {
        role: "assistant",
        content: "legacy answer",
        metadata: {
          taskId: "task-1",
          thinkingContent: "legacy thinking",
          toolCalls: [{
            id: "summary-1",
            toolName: "expand",
            inputSummary: "{\"docId\":\"doc-1\"}",
            outputSummary: "full legacy output",
            status: "completed",
          }],
        },
        createdAt: "2026-11-11T00:00:01.000Z",
      },
    });
    expect(result.map((entry) => entry.type)).toEqual([
      "user", "thinking", "tool_use", "tool_result", "assistant",
    ]);
    expect(result[2]).toMatchObject({ input: { docId: "doc-1" } });
    expect(result[3]).toMatchObject({ output: "full legacy output" });
    expect(result[4]).toMatchObject({ content: "legacy answer" });
  });

  it("does not mix summary tool data into an existing event timeline and is deterministic", () => {
    const assistantMessage = {
      role: "assistant",
      content: "answer",
      createdAt: "2026-11-11T00:00:01.000Z",
      metadata: {
        taskId: "task-1",
        events: [{ type: "content", text: "answer", startedAt: 1000 }],
        toolCalls: [{ id: "summary-only", toolName: "ignored", inputSummary: "{}" }],
      },
    };
    const first = buildPersistedTaskTranscript({ ...baseOptions, assistantMessage });
    const second = buildPersistedTaskTranscript({ ...baseOptions, assistantMessage });
    expect(first).toEqual(second);
    expect(first.some((entry) => entry.type === "tool_use")).toBe(false);
    expect(first[1].parentUuid).toBe(first[0].uuid);
  });
});
