import { describe, expect, it } from "vitest";
import { applyAgentEventToTracker, normalizeToolExecutionStatus } from "./agent-event-reducer.js";
import { EventTracker } from "./event-tracker.js";

describe("agent event reducer", () => {
  it("keeps unavailable tools distinct from success and failure", () => {
    const tracker = new EventTracker();
    applyAgentEventToTracker(tracker, "tool_call", { id: "missing", toolName: "search", input: {} }, "missing-1");
    applyAgentEventToTracker(tracker, "tool_result", { id: "missing", status: "unavailable", output: "结果未获取" }, "missing-2");
    applyAgentEventToTracker(tracker, "done", { status: "completed" }, "missing-3");
    expect(normalizeToolExecutionStatus("unavailable")).toBe("unavailable");
    expect(tracker.snapshot()[0].status).toBe("unavailable");

  });
  it("preserves partial tools while the task is recovering", () => {
    const tracker = new EventTracker();
    applyAgentEventToTracker(tracker, "tool_call", { id: "recovering-call", toolName: "synthetic", input: {} }, "recover-1");
    applyAgentEventToTracker(tracker, "done", { status: "recovering" }, "recover-2");
    expect(tracker.snapshot()[0].status).toBe("streaming");
    applyAgentEventToTracker(tracker, "tool_result", { id: "recovering-call", status: "completed", output: "restored" }, "recover-3");
    applyAgentEventToTracker(tracker, "done", { status: "completed" }, "recover-4");
    expect(tracker.snapshot()[0].status).toBe("complete");
  });
  it("keeps an interrupted tool available for the remote answer continuation", () => {
    const tracker = new EventTracker();
    applyAgentEventToTracker(tracker, "tool_call", { id: "pending-call", toolName: "synthetic", input: {} }, "pending-1");
    applyAgentEventToTracker(tracker, "done", { status: "awaiting_answer" }, "pending-2");
    expect(tracker.snapshot()[0].status).toBe("streaming");
    applyAgentEventToTracker(tracker, "tool_result", { id: "pending-call", output: "synthetic result", status: "completed" }, "pending-3");
    applyAgentEventToTracker(tracker, "done", { status: "completed" }, "pending-4");
    expect(tracker.snapshot()[0].status).toBe("complete");
    expect(tracker.snapshot()[1].text).toBe("synthetic result");
  });
  it("normalizes engine tool statuses without inspecting result text", () => {
    expect(normalizeToolExecutionStatus("complete")).toBe("completed");
    expect(normalizeToolExecutionStatus("completed")).toBe("completed");
    expect(normalizeToolExecutionStatus("error")).toBe("error");
    expect(normalizeToolExecutionStatus("failed")).toBe("error");
    expect(normalizeToolExecutionStatus("cancelled")).toBe("error");
    expect(normalizeToolExecutionStatus("canceled")).toBe("error");
    expect(normalizeToolExecutionStatus(undefined)).toBe("completed");
  });

  it("keeps a failed tool call failed even when its output mentions success", () => {
    const tracker = new EventTracker();
    applyAgentEventToTracker(tracker, "tool_call", {
      id: "call-1",
      toolName: "push_content",
      input: {},
    }, "sse-1");
    applyAgentEventToTracker(tracker, "tool_result", {
      id: "call-1",
      toolName: "push_content",
      output: "报告显示已成功，但工具本身失败",
      status: "error",
    }, "sse-2");

    expect(tracker.snapshot().find((event) => event.type === "tool_call")?.status).toBe("error");
  });

  it("keeps a successful tool call successful when its output mentions errors", () => {
    const tracker = new EventTracker();
    applyAgentEventToTracker(tracker, "tool_call", {
      id: "call-2",
      toolName: "push_content",
      input: {},
    }, "sse-3");
    applyAgentEventToTracker(tracker, "tool_result", {
      id: "call-2",
      toolName: "push_content",
      output: "报告中出现 error 和失败字样",
      status: "complete",
    }, "sse-4");

    expect(tracker.snapshot().find((event) => event.type === "tool_call")?.status).toBe("complete");
  });
});
