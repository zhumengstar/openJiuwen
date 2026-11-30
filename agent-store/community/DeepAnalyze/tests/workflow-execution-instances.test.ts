import { beforeEach, describe, expect, it } from "vitest";
import {
  dispatchWorkflowEvent,
  useWorkflowStore,
} from "../frontend/src/store/workflow.js";

function startWorkflow() {
  dispatchWorkflowEvent({
    type: "workflow_start",
    workflowId: "wf-1",
    sessionId: "session-1",
    teamName: "team",
    mode: "parallel",
    agentCount: 2,
  });
}

function agents() {
  return useWorkflowStore.getState().activeWorkflows.get("wf-1")?.agents;
}

describe("workflow execution instance state", () => {
  beforeEach(() => {
    useWorkflowStore.setState({ activeWorkflows: new Map() });
    startWorkflow();
  });

  it("keeps parallel runs of the same logical agent isolated", () => {
    for (const agentRunId of ["run-a", "run-b"]) {
      dispatchWorkflowEvent({
        type: "workflow_agent_start",
        workflowId: "wf-1",
        agentId: "researcher",
        agentRunId,
        role: "Researcher",
        task: `task-${agentRunId}`,
      });
    }

    dispatchWorkflowEvent({
      type: "workflow_agent_chunk",
      workflowId: "wf-1",
      agentId: "researcher",
      agentRunId: "run-a",
      content: "partial A",
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_tool_call",
      workflowId: "wf-1",
      agentId: "researcher",
      agentRunId: "run-a",
      toolCallId: "call-a",
      toolName: "search",
      input: { query: "A" },
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_tool_result",
      workflowId: "wf-1",
      agentId: "researcher",
      agentRunId: "run-a",
      toolCallId: "call-a",
      toolName: "search",
      output: "result A",
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_chunk",
      workflowId: "wf-1",
      agentId: "researcher",
      agentRunId: "run-b",
      content: "partial B",
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_complete",
      workflowId: "wf-1",
      agentId: "researcher",
      agentRunId: "run-b",
      status: "failed",
      durationMs: 1250,
      error: "",
      errorCode: "MEMBER_EXECUTION_FAILED",
    });

    const states = agents();
    expect(states?.size).toBe(2);
    expect(states?.get("run-a")).toMatchObject({
      agentId: "researcher",
      agentRunId: "run-a",
      status: "running",
      toolCallCount: 1,
    });
    expect(states?.get("run-a")?.messages).toEqual([
      { type: "chunk", content: "partial A" },
      expect.objectContaining({ type: "tool_call", toolCallId: "call-a" }),
      expect.objectContaining({ type: "tool_result", toolCallId: "call-a", content: "result A" }),
    ]);
    expect(states?.get("run-b")).toMatchObject({
      status: "error",
      duration: 1250,
      errorCode: "MEMBER_EXECUTION_FAILED",
      messages: [
        { type: "chunk", content: "partial B" },
        { type: "error", content: "MEMBER_EXECUTION_FAILED" },
      ],
    });
  });

  it("renders a terminal instance even when its start event was drained", () => {
    dispatchWorkflowEvent({
      type: "workflow_agent_complete",
      workflowId: "wf-1",
      agentId: "writer",
      agentRunId: "run-late",
      status: "completed",
      durationMs: 800,
      resultSummary: "finished summary",
    });

    expect(agents()?.get("run-late")).toMatchObject({
      agentId: "writer",
      agentRunId: "run-late",
      status: "completed",
      duration: 800,
      resultSummary: "finished summary",
      messages: [{ type: "output", content: "finished summary" }],
    });
  });

  it("preserves cancelled and skipped terminal states", () => {
    dispatchWorkflowEvent({
      type: "workflow_agent_start",
      workflowId: "wf-1",
      agentId: "writer",
      agentRunId: "run-cancelled",
      role: "Writer",
      task: "write",
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_complete",
      workflowId: "wf-1",
      agentId: "writer",
      agentRunId: "run-cancelled",
      status: "cancelled",
      duration: 20,
    });
    dispatchWorkflowEvent({
      type: "workflow_agent_complete",
      workflowId: "wf-1",
      agentId: "writer",
      agentRunId: "run-skipped",
      status: "skipped",
      duration: 0,
    });

    expect(agents()?.get("run-cancelled")?.status).toBe("cancelled");
    expect(agents()?.get("run-skipped")?.status).toBe("skipped");
  });
});
