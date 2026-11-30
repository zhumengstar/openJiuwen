import { describe, expect, it } from "vitest";
import {
  backfillFinalToolCalls,
  finalizeIncompleteToolCalls,
  type AgentToolCallRecord,
} from "../agent-tool-calls.js";

function toolCall(overrides: Partial<AgentToolCallRecord> = {}): AgentToolCallRecord {
  return {
    id: "tool-1",
    toolName: "kb_search",
    input: { query: "test" },
    status: "running",
    ...overrides,
  };
}

describe("agent terminal tool-call reconciliation", () => {
  it('reserves exact native ids before fallback across completed and running same-name calls', () => {
    const previous=toolCall({id:'old-completed',status:'completed',input:{},output:'old success'});
    const current=toolCall({id:'current',status:'running',input:{}});
    const calls=[previous,current];
    const corrected=backfillFinalToolCalls(calls,[{id:'current',toolName:current.toolName,input:{},status:'failed',output:'current failure'}]);
    expect(previous).toMatchObject({status:'completed',output:'old success'});
    expect(current).toMatchObject({status:'error',output:'current failure'});
    expect(corrected).toEqual([current]);
  });
  it("backfills a running call from the final result by exact id", () => {
    const calls = [toolCall()];
    const backfilled = backfillFinalToolCalls(calls, [{
      id: "tool-1",
      toolName: "kb_search",
      input: { query: "test" },
      output: "{\"results\":[]}",
      status: "completed",
    }]);

    expect(calls[0]).toMatchObject({ status: "completed", output: "{\"results\":[]}" });
    expect(backfilled).toEqual([calls[0]]);
  });

  it("matches an unused same-name result when ids are not compatible", () => {
    const first = toolCall({ id: "local-1", input: { query: "one" } });
    const second = toolCall({ id: "local-2", input: { query: "two" } });
    const calls = [first, second];

    const backfilled = backfillFinalToolCalls(calls, [
      { id: "engine-1", toolName: "kb_search", input: { query: "one" }, output: "one result", status: "completed" },
      { id: "engine-2", toolName: "kb_search", input: { query: "two" }, output: "two result", status: "completed" },
    ]);

    expect(first.output).toBe("one result");
    expect(second.output).toBe("two result");
    expect(backfilled).toEqual(calls);
  });

  it("normalizes failed terminal details to error status", () => {
    const calls = [toolCall()];
    backfillFinalToolCalls(calls, [{
      id: "tool-1",
      toolName: "kb_search",
      input: {},
      status: "failed",
    }]);

    expect(calls[0].status).toBe("error");
    expect(calls[0].output).toBe("[tool result unavailable]");
  });

  it("does not treat a running final detail as a terminal result", () => {
    const calls = [toolCall()];
    const backfilled = backfillFinalToolCalls(calls, [{
      id: "tool-1",
      toolName: "kb_search",
      input: {},
      output: "late result",
      status: "running",
    }]);

    expect(calls[0]).toMatchObject({ status: "running" });
    expect(calls[0].output).toBeUndefined();
    expect(backfilled).toEqual([]);
  });

  it("corrects an already completed stream result using authoritative final failure", () => {
    const calls = [toolCall({ status: "completed", output: "stream result" })];
    const backfilled = backfillFinalToolCalls(calls, [{
      id: "tool-1",
      toolName: "kb_search",
      input: {},
      output: "late result",
      status: "failed",
    }]);

    expect(calls[0]).toMatchObject({ status: "error", output: "late result" });
    expect(backfilled).toEqual([calls[0]]);
  });

  it("does not synthesize a result already received from the stream", () => {
    const calls = [toolCall({status:"completed",output:"final result"})];
    const backfilled = backfillFinalToolCalls(calls, [{
      id: "tool-1",
      toolName: "kb_search",
      input: {},
      output: "final result",
      status: "completed",
    }], new Set(["tool-1"]));

    expect(calls[0].status).toBe("completed");
    expect(backfilled).toEqual([]);
  });

  it("closes incomplete calls on failed tasks without duplicating streamed results", () => {
    const missing = toolCall({ id: "missing" });
    const received = toolCall({ id: "received" });
    const calls = [missing, received];
    const backfilled = finalizeIncompleteToolCalls(calls, "failed", new Set(["received"]));

    expect(missing).toMatchObject({ status: "error", output: "[tool result unavailable]" });
    expect(received.status).toBe("error");
    expect(backfilled).toEqual([missing]);
  });

  it("closes incomplete calls on completed tasks without fabricating an error", () => {
    const calls = [toolCall()];
    const backfilled = finalizeIncompleteToolCalls(calls, "completed");

    expect(calls[0]).toMatchObject({ status: "completed", output: "" });
    expect(backfilled).toEqual([calls[0]]);
  });
});
