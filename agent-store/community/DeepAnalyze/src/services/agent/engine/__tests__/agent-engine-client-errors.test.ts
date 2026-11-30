vi.mock('../../../../store/repos/index.js', () => ({ getRepos: async () => ({ settings: { get: async () => null } }) }));
// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 联调对齐：错误码从 ENGINE_001~012 对齐为 Java DaErrorCodes 5 个码

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AgentEngineClient } from "../agent-engine-client.js";
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
} from "../agent-engine-errors.js";

const mockSettings = vi.hoisted(() => ({ get: vi.fn() }));

vi.mock("../../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({ settings: mockSettings })),
}));

function jsonResponse(body: unknown, status: number): Response {
  return {
    ok: status >= 200 && status < 300,
    status,
    json: async () => body,
    text: async () => JSON.stringify(body),
  } as unknown as Response;
}

function sseResponse(frames: Array<{ event?: string; data: unknown }>): Response {
  const encoder = new TextEncoder();
  const chunks = frames.map((frame) => {
    const lines = frame.event ? [`event: ${frame.event}`] : [];
    lines.push(`data: ${JSON.stringify(frame.data)}`);
    return encoder.encode(`${lines.join("\n")}\n\n`);
  });
  const body = new ReadableStream({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(chunk));
      controller.close();
    },
  });
  return { ok: true, status: 200, body } as unknown as Response;
}

describe("AgentEngineClient error contract", () => {
  const originalFetch = globalThis.fetch;
  let client: AgentEngineClient;

  beforeEach(() => {
    client = new AgentEngineClient("http://localhost:8192", 30000, "secret");
    mockSettings.get.mockReset();
    mockSettings.get.mockResolvedValue(null);
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    vi.restoreAllMocks();
  });

  it("preserves Java error codes from HTTP error bodies", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse({ code: "ENGINE_VALIDATION", error: "context is too long" }, 413),
    ) as unknown as typeof fetch;

    const error = await client.runSingle({ input: "test" }).catch((err: unknown) => err);
    expect(error).toBeInstanceOf(AgentEngineError);
    expect(error).toMatchObject({
      code: AGENT_ENGINE_ERROR_CODES.validation,
      httpStatus: 400,
      responseStatus: 413,
    });
  });

  it("infers contract codes when Java omits the code field", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse({ error: "task timeout" }, 408),
    ) as unknown as typeof fetch;

    const error = await client.runSingle({ input: "test" }).catch((err: unknown) => err);
    expect(error).toMatchObject({
      code: AGENT_ENGINE_ERROR_CODES.timeout,
      httpStatus: 408,
    });
  });

  it("rejects a malformed HTTP 200 tools response instead of reporting no tools", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse({ tools: "not-an-array" }, 200),
    ) as unknown as typeof fetch;

    const error = await client.listTools().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(AgentEngineError);
    expect(error).toMatchObject({
      code: AGENT_ENGINE_ERROR_CODES.internal,
      engineMessage: "Invalid tools response: expected an array or an object with a tools array",
    });
    expect((error as AgentEngineError).message).toContain("AgentEngine GET /api/agents/tools");
  });

  it("accepts an empty tools array", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse([], 200),
    ) as unknown as typeof fetch;

    await expect(client.listTools()).resolves.toEqual([]);
  });

  it("accepts an empty wrapped tools array", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse({ tools: [] }, 200),
    ) as unknown as typeof fetch;

    await expect(client.listTools()).resolves.toEqual([]);
  });

  it("preserves terminal failure details from a non-streaming result", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      jsonResponse({
        taskId: "t1",
        status: "failed",
        output: "",
        error: "Output data may contain inappropriate content",
        errorCode: "data_inspection_failed",
      }, 200),
    ) as unknown as typeof fetch;

    await expect(client.runSingle({ input: "test" })).resolves.toMatchObject({
      taskId: "t1",
      status: "failed",
      error: "Output data may contain inappropriate content",
      code: "data_inspection_failed",
    });
  });

  it("preserves Java error codes from SSE error events", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "agent_error", data: { taskId: "t1", error: "model unavailable", code: "ENGINE_MODEL_ERROR" } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    const errorEvent = await stream.next();
    expect(errorEvent.value).toMatchObject({
      type: "error",
      error: "model unavailable",
      code: AGENT_ENGINE_ERROR_CODES.modelError,
    });

    const error = await stream.next().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(AgentEngineError);
    expect(error).toMatchObject({
      code: AGENT_ENGINE_ERROR_CODES.modelError,
      userMessage: "model unavailable",
    });
  });

  it.each([
    ["ENGINE_MODEL_UNREACHABLE", "model host connection refused"],
    ["ENGINE_MODEL_ENDPOINT_INVALID", "configured model endpoint is invalid"],
    ["ENGINE_AUTH_FAILED", "model provider rejected the API key"],
  ])("preserves Java model diagnostic code %s from SSE errors", async (javaCode, engineDetail) => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "agent_error", data: { taskId: "t1", error: engineDetail, code: javaCode } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    const errorEvent = await stream.next();
    expect(errorEvent.value).toMatchObject({
      type: "error",
      error: engineDetail,
      code: javaCode,
    });

    const error = await stream.next().catch((err: unknown) => err);
    expect(error).toBeInstanceOf(AgentEngineError);
    expect(error).toMatchObject({
      code: javaCode,
      httpStatus: 500,
      userMessage: engineDetail,
    });
  });

  it("preserves terminal failure details without a preceding SSE error event", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        {
          event: "done",
          data: {
            taskId: "t1",
            status: "failed",
            output: "",
            error: "Output data may contain inappropriate content",
            code: "ENGINE_MODEL_ERROR",
          },
        },
      ]),
    ) as unknown as typeof fetch;

    const terminal = await client.runStream({ input: "test" }).next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({
      taskId: "t1",
      status: "failed",
      error: "Output data may contain inappropriate content",
      code: AGENT_ENGINE_ERROR_CODES.modelError,
    });
  });

  it("returns the explicit failed terminal result after an SSE error event", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "agent_error", data: { taskId: "t1", error: "model unavailable", code: "ENGINE_MODEL_ERROR" } },
        {
          event: "done",
          data: {
            taskId: "t1",
            status: "failed",
            output: "",
            usage: { inputTokens: 3, outputTokens: 1 },
          },
        },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    const errorEvent = await stream.next();
    expect(errorEvent.value).toMatchObject({
      type: "error",
      error: "model unavailable",
      code: AGENT_ENGINE_ERROR_CODES.modelError,
    });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({
      taskId: "t1",
      status: "failed",
      error: "model unavailable",
      code: AGENT_ENGINE_ERROR_CODES.modelError,
      usage: { inputTokens: 3, outputTokens: 1 },
    });
  });

  it("does not let a successful done event hide a preceding SSE error", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "thinking_delta", data: { taskId: "t1", turn: 1, delta: "准备综合生成报告" } },
        { event: "agent_error", data: { taskId: "t1", error: "model stream failed", code: "ENGINE_MODEL_ERROR" } },
        {
          event: "done",
          data: {
            taskId: "t1",
            status: "completed",
            usage: { inputTokens: 8, outputTokens: 2 },
          },
        },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    expect((await stream.next()).value).toMatchObject({ type: "thinking_delta" });
    expect((await stream.next()).value).toMatchObject({ type: "error", error: "model stream failed" });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({
      taskId: "t1",
      status: "failed",
      output: "",
      error: "model stream failed",
      code: AGENT_ENGINE_ERROR_CODES.modelError,
      usage: { inputTokens: 8, outputTokens: 2 },
    });
  });

  it("fails an empty successful terminal that contains only thinking", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "thinking_delta", data: { taskId: "t1", turn: 1, delta: "准备综合生成报告" } },
        { event: "done", data: { taskId: "t1", status: "completed" } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    expect((await stream.next()).value).toMatchObject({ type: "thinking_delta" });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({
      taskId: "t1",
      status: "failed",
      output: "",
      code: AGENT_ENGINE_ERROR_CODES.internal,
    });
    expect(terminal.done && terminal.value.error).toContain("without a final answer or artifact");
  });

  it("keeps content-delta-only streams compatible with an empty done payload", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        { event: "content_delta", data: { taskId: "t1", turn: 1, delta: "最终报告正文" } },
        { event: "done", data: { taskId: "t1", status: "completed" } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    expect((await stream.next()).value).toMatchObject({ type: "text_delta", delta: "最终报告正文" });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({ taskId: "t1", status: "completed" });
  });

  it("accepts a successful content artifact without a final text answer", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        {
          event: "push_content",
          data: { taskId: "t1", type: "report", title: "审查报告", data: "# 报告正文" },
        },
        { event: "done", data: { taskId: "t1", status: "completed" } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    expect((await stream.next()).value).toMatchObject({ type: "push_content", title: "审查报告" });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({ taskId: "t1", status: "completed" });
  });

  it("accepts a successful push_file tool artifact without a final text answer", async () => {
    globalThis.fetch = vi.fn().mockResolvedValue(
      sseResponse([
        {
          event: "tool_result",
          data: {
            taskId: "t1",
            turn: 1,
            toolName: "push_file",
            result: {
              pushed: true,
              fileName: "report.md",
              downloadUrl: "/api/sessions/s1/output/report.md",
            },
          },
        },
        { event: "done", data: { taskId: "t1", status: "completed" } },
      ]),
    ) as unknown as typeof fetch;

    const stream = client.runStream({ input: "test" });
    expect((await stream.next()).value).toMatchObject({ type: "tool_result", toolName: "push_file" });

    const terminal = await stream.next();
    expect(terminal.done).toBe(true);
    expect(terminal.value).toMatchObject({ taskId: "t1", status: "completed" });
  });

  it("normalizes aborted connections to ENGINE_INTERNAL with 503", async () => {
    globalThis.fetch = vi.fn().mockRejectedValue(
      new DOMException("The operation was aborted", "AbortError"),
    ) as unknown as typeof fetch;

    const error = await client.proxyStream("t1").catch((err: unknown) => err);
    expect(error).toMatchObject({
      code: AGENT_ENGINE_ERROR_CODES.internal,
      httpStatus: 503,
    });
  });
});
