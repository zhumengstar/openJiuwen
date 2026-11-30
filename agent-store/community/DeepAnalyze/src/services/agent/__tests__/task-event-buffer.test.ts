// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { afterEach, describe, expect, it } from "vitest";
import { taskEventBuffer } from "../task-event-buffer.js";

describe("TaskEventBuffer", () => {
  afterEach(() => {
    taskEventBuffer.destroy();
  });

  it("uses the Java SSE id as the authoritative replay id", () => {
    const localId = taskEventBuffer.push("task-1", "start", { taskId: "task-1" });
    taskEventBuffer.push("task-1", "text_delta", { delta: "hello" }, "java-2");

    expect(localId).toBe("task-1-1");
    expect(taskEventBuffer.getEvents("task-1").map((event) => event.externalId))
      .toEqual(["task-1-1", "java-2"]);
  });

  it("resumes from a Java SSE id without mixing tasks", () => {
    taskEventBuffer.push("task-1", "start", {}, "java-1");
    taskEventBuffer.push("task-1", "text_delta", {}, "java-2");
    taskEventBuffer.push("task-1", "complete", {}, "java-3");
    taskEventBuffer.push("task-2", "start", {}, "java-2");

    const resumed = taskEventBuffer.getEventsSince("task-1", "java-2");
    expect(resumed).toHaveLength(1);
    expect(resumed[0].externalId).toBe("java-3");
    expect(resumed[0].event).toBe("complete");
  });

  it("returns only externally visible ids for persisted replay cursors", () => {
    taskEventBuffer.push("task-1", "start", {}, "java-1");
    taskEventBuffer.push("task-1", "content_start", {});
    taskEventBuffer.push("task-1", "content_delta", {}, "java-3");

    expect(taskEventBuffer.getFirstEventId("task-1")).toBe("java-1");
    expect(taskEventBuffer.getLastEventId("task-1")).toBe("java-3");
    expect(taskEventBuffer.getFirstEventId("missing-task")).toBeNull();
    expect(taskEventBuffer.getLastEventId("missing-task")).toBeNull();
  });

  it("generates local ids for TS synthetic events", () => {
    const firstId = taskEventBuffer.push("task-1", "content_start", {});
    const secondId = taskEventBuffer.push("task-1", "content_end", {});

    expect(firstId).toBe("task-1-1");
    expect(secondId).toBe("task-1-2");
    expect(taskEventBuffer.getEventsSince("task-1", firstId)[0].id).toBe(secondId);
  });

  it("does not expose local ids after a Java event id is seen", () => {
    taskEventBuffer.push("task-1", "start", {}, "java-1");
    const syntheticId = taskEventBuffer.push("task-1", "content_start", {});
    taskEventBuffer.push("task-1", "content_delta", {}, "java-2");
    taskEventBuffer.push("task-1", "done", {}, "java-3");

    const events = taskEventBuffer.getEvents("task-1");
    expect(events[1].id).toBe(syntheticId);
    expect(events[1].externalId).toBeNull();
    expect(taskEventBuffer.getEventsSince("task-1", "java-1").map((event) => event.event))
      .toEqual(["content_start", "content_delta", "done"]);
    expect(taskEventBuffer.getEventsSince("task-1", syntheticId)).toHaveLength(4);
  });

  it("never evicts ask_user frames under buffer pressure", () => {
    // Regression: ask_user was not in PROTECTED_EVENTS, so a long-running task
    // (> MAX_EVENTS_PER_TASK buffered events) could have its permission dialog
    // frame evicted. Full replay then cannot rebuild the dialog and the
    // awaiting_answer task stays stuck forever.
    taskEventBuffer.push("task-1", "start", {}, "java-1");
    taskEventBuffer.push("task-1", "ask_user", { question: "允许写入文件吗？" }, "java-2");
    taskEventBuffer.push("task-1", "content_start", {});

    // Filler must be a non-delta event type: strategy 1 evicts oldest
    // content_delta/thinking_delta/tool_result_delta first, which would mask
    // the regression. Non-delta filler forces strategy 2 (oldest non-protected),
    // the path that used to evict ask_user.
    const MAX_EVENTS_PER_TASK = 5000;
    for (let i = 0; i < MAX_EVENTS_PER_TASK + 100; i++) {
      taskEventBuffer.push("task-1", "tool_result", { output: `r${i}` });
    }

    const events = taskEventBuffer.getEvents("task-1");
    expect(events.length).toBeLessThanOrEqual(MAX_EVENTS_PER_TASK);
    const askUser = events.find((event) => event.event === "ask_user");
    expect(askUser).toBeDefined();
    expect(askUser?.externalId).toBe("java-2");
    expect(taskEventBuffer.getEventsSince("task-1", "java-1").some((event) => event.event === "ask_user"))
      .toBe(true);
  });

  it("never evicts ask_user_answered markers under buffer pressure", () => {
    // The answered marker must survive alongside ask_user: replay uses it to
    // drop already-answered questions. Losing it would resurrect stale dialogs.
    taskEventBuffer.push("task-1", "ask_user", { question: "允许写入文件吗？" }, "java-1");
    taskEventBuffer.push("task-1", "ask_user_answered", { answer: "允许" }, "java-2");

    // Non-delta filler forces strategy 2 eviction (see test above).
    const MAX_EVENTS_PER_TASK = 5000;
    for (let i = 0; i < MAX_EVENTS_PER_TASK + 100; i++) {
      taskEventBuffer.push("task-1", "tool_result", { output: `r${i}` });
    }

    const events = taskEventBuffer.getEvents("task-1");
    expect(events.some((event) => event.event === "ask_user")).toBe(true);
    expect(events.some((event) => event.event === "ask_user_answered")).toBe(true);
  });
});
