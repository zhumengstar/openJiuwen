// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  api,
  parseAgentStream,
  setLastEventId,
  isUploadTooLarge,
  MAX_UPLOAD_FILE_BYTES,
  UPLOAD_LIMIT_MB,
  uploadDocumentWithRetry,
} from "./client.js";
import { setUploadLimitMB } from "../utils/upload-limit";

function createStorageStub(): Storage {
  const values = new Map<string, string>();
  return {
    get length() { return values.size; },
    clear: () => values.clear(),
    getItem: (key) => values.get(key) ?? null,
    key: (index) => Array.from(values.keys())[index] ?? null,
    removeItem: (key) => { values.delete(key); },
    setItem: (key, value) => { values.set(key, String(value)); },
  };
}

function sseStream(text: string): ReadableStream<Uint8Array> {
  const encoder = new TextEncoder();
  return new ReadableStream({
    start(controller) {
      controller.enqueue(encoder.encode(text));
      controller.close();
    },
  });
}

describe("retired product APIs", () => {
  afterEach(() => { vi.unstubAllGlobals(); });

  it("does not expose the retired Docling or VLM-container APIs", () => {
    for (const method of ["getDoclingConfig", "saveDoclingConfig", "getDoclingModels", "getVlmContainerStatus", "startVlmContainer", "stopVlmContainer"]) {
      expect(api).not.toHaveProperty(method);
    }
  });

});
describe("parseAgentStream", () => {
  it("dispatches run_queued before the authoritative task id arrives", async () => {
    const queued: unknown[] = [];
    const started: string[] = [];

    await parseAgentStream(sseStream([
      "event: run_queued\ndata: {\"reason\":\"global_limit\",\"ahead\":2,\"running\":32,\"limit\":32}\n\n",
      "event: start\ndata: {\"taskId\":\"task-1\",\"agentType\":\"general\"}\n\n",
    ].join("")), {
      onRunQueued: (data, taskId) => queued.push({ data, taskId }),
      onStart: (taskId) => started.push(taskId),
    }, "");

    expect(queued).toEqual([{
      taskId: "",
      data: { reason: "global_limit", ahead: 2, running: 32, limit: 32 },
    }]);
    expect(started).toEqual(["task-1"]);
  });
});

describe("native resource URL authentication", () => {
  beforeEach(() => {
    vi.stubGlobal("localStorage", { getItem: () => "synthetic-native-token" });
  });
  afterEach(() => { vi.unstubAllGlobals(); });

  it.each([
    "/api/knowledge/kbs/k/documents/d/original",
    "/api/knowledge/kbs/k/documents/d/thumbnail",
    "/api/knowledge/kbs/k/documents/d/download",
    "/api/knowledge/kbs/k/documents/d/frames/0",
    "/api/files/k/documents/d/original",
    "/api/sessions/s/media/m?type=original#preview",
    "/api/sessions/s/output/report%20name.txt",
    "/api/reports/reports/report-id/export?format=pdf",
  ])("authenticates the allowed native resource %s", path => {
    const authenticated = new URL(api.authedUrl(path), window.location.origin);
    expect(authenticated.searchParams.get("token")).toBe("synthetic-native-token");
    expect(authenticated.pathname).toBe(new URL(path, window.location.origin).pathname);
    if (path.includes("type=original")) {
      expect(authenticated.searchParams.get("type")).toBe("original");
      expect(authenticated.hash).toBe("#preview");
    }
  });

  it.each([
    "https://third-party.example/api/sessions/s/output/report.txt",
    "//third-party.example/api/sessions/s/output/report.txt",
    "//localhost/api/sessions/s/output/report.txt",
    "data:image/png;base64,synthetic",
    "blob:http://localhost/synthetic",
    "/public/image.png",
    "/api/sessions/s",
    "/api/agents/stream/task",
    "/api/knowledge/kbs/k/documents/d/preview",
    "/api/sessions/s/output/%2fsecret",
    "/api/sessions/s/output/%25252fsecret",
    "/api/sessions/s/output/%5csecret",
    "/api/sessions/s/output/%00secret",
    "/api/sessions/s/output/%0dsecret",
    "/api/sessions/s/../media/m",
    "/api/sessions/s/output/%2e%2e",
  ])("never attaches the access token to %s", url => {
    expect(api.authedUrl(url)).toBe(url);
  });

  it("supports same-origin absolute URLs and replaces stale tokens once", () => {
    const path = window.location.origin + "/api/sessions/s/output/report.txt?token=stale";
    const result = new URL(api.authedUrl(path));
    expect(result.searchParams.getAll("token")).toEqual(["synthetic-native-token"]);
  });

  it("keeps document original, thumbnail and frame helpers authenticated", () => {
    for (const path of [api.getOriginalFileUrl("k", "d"), api.getThumbnailUrl("k", "d"), api.getFrameUrl("k", "d", 0)]) {
      expect(new URL(path, window.location.origin).searchParams.get("token")).toBe("synthetic-native-token");
    }
  });
});

describe("runAgentStream conversation-busy retry", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("retries a 409 conversation-busy response before parsing the stream", async () => {
    vi.stubGlobal("localStorage", {
      getItem: () => null,
      setItem: () => undefined,
      removeItem: () => undefined,
    });
    const busyResponse = new Response("conversation_busy", { status: 409 });
    const streamResponse = new Response([
      "event: start\ndata: {\"taskId\":\"task-busy\",\"agentType\":\"general\"}\n\n",
    ].join(""), { status: 200 });
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(busyResponse)
      .mockResolvedValueOnce(streamResponse);
    vi.stubGlobal("fetch", fetchMock);

    const busyRetries: Array<[number, number]> = [];
    const started: string[] = [];
    const stream = api.runAgentStream("sess-1", "hello", undefined, {
      onBusyRetry: (attempt, nextDelayMs) => busyRetries.push([attempt, nextDelayMs]),
      onStart: (taskId) => started.push(taskId),
    });
    await stream.promise;

    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(busyRetries).toEqual([[1, 1000]]);
    expect(started).toEqual(["task-busy"]);
  });

  it("does not retry non-busy failures", async () => {
    vi.stubGlobal("localStorage", {
      getItem: () => null,
      setItem: () => undefined,
      removeItem: () => undefined,
    });
    const fetchMock = vi.fn().mockResolvedValue(new Response("bad request", { status: 400 }));
    vi.stubGlobal("fetch", fetchMock);

    const stream = api.runAgentStream("sess-1", "hello", undefined, {});
    await expect(stream.promise).rejects.toThrow("API error: 400 bad request");
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("does not retry an ambiguous server failure containing busy text", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(new Response("conversation busy", { status: 500 })));
    const stream = api.runAgentStream("synthetic-session", "synthetic", undefined, {});
    await expect(stream.promise).rejects.toThrow("API error: 500");
    expect(fetch).toHaveBeenCalledTimes(1);
  });

  it("preserves tool failure and permission question metadata from remote SSE", async () => {
    const onToolResult = vi.fn(), onAskUser = vi.fn();
    await parseAgentStream(sseStream([
      'event: tool_result\ndata: {"taskId":"remote-fields","id":"tool-call","toolName":"synthetic","output":"denied","status":"error"}\n\n',
      'event: ask_user\ndata: {"taskId":"remote-fields","question":"Allow?","options":[{"label":"Allow","description":"synthetic"}],"toolCallId":"tool-call","kind":"permission_confirm","toolName":"synthetic"}\n\n',
    ].join("")), { onToolResult, onAskUser }, "remote-fields");
    expect(onToolResult).toHaveBeenCalledWith(expect.objectContaining({ status: "error" }), "remote-fields");
    expect(onAskUser).toHaveBeenCalledWith(expect.objectContaining({
      toolCallId: "tool-call", kind: "permission_confirm", toolName: "synthetic",
      options: [{ label: "Allow", description: "synthetic" }],
    }));
  });

  it("supports full replay without an in-memory cursor and explicit incremental cursors", async () => {
    const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(new Response("", { status: 200 })));
    vi.stubGlobal("fetch", fetchMock);
    setLastEventId("replay-contract-task", "memory-cursor");
    await api.reconnectAgentStream("replay-contract-task", {}, { fullReplay: true }).promise;
    await api.reconnectAgentStream("replay-contract-task", {}, { lastEventId: "persisted-cursor" }).promise;
    expect(new Headers(fetchMock.mock.calls[0][1].headers).get("Last-Event-ID")).toBeNull();
    expect(new Headers(fetchMock.mock.calls[1][1].headers).get("Last-Event-ID")).toBe("persisted-cursor");
  });
});

describe("uploadDocumentWithRetry size limit", () => {
  beforeEach(() => {
    vi.stubGlobal("localStorage", createStorageStub());
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  /** 只造 name / size，不真的分配上百 MB 内存。 */
  function fakeFile(name: string, size: number): File {
    return { name, size } as File;
  }

  it("rejects a file over the limit without sending any request", async () => {
    const xhrCtor = vi.fn();
    vi.stubGlobal("XMLHttpRequest", xhrCtor);

    const file = fakeFile("big.docx", 257 * 1024 * 1024);
    expect(isUploadTooLarge(file)).toBe(true);
    await expect(uploadDocumentWithRetry("kb-1", file)).rejects.toThrow(
      `文件大小 257.0MB，超过 ${UPLOAD_LIMIT_MB}MB 上传上限`,
    );
    expect(xhrCtor).not.toHaveBeenCalled();
  });

  it("allows files up to exactly the 256 MiB page limit", () => {
    expect(MAX_UPLOAD_FILE_BYTES).toBe(256 * 1024 * 1024);
    expect(isUploadTooLarge(fakeFile("ok.docx", 200 * 1024 * 1024))).toBe(false);
    expect(isUploadTooLarge(fakeFile("edge.docx", 256 * 1024 * 1024))).toBe(false);
    expect(isUploadTooLarge(fakeFile("over.docx", 256 * 1024 * 1024 + 1))).toBe(true);
  });

  it("uses the configured browser limit for validation and error messages", async () => {
    setUploadLimitMB(512);
    const xhrCtor = vi.fn();
    vi.stubGlobal("XMLHttpRequest", xhrCtor);

    expect(isUploadTooLarge(fakeFile("allowed.docx", 300 * 1024 * 1024))).toBe(false);
    expect(isUploadTooLarge(fakeFile("blocked.docx", 513 * 1024 * 1024))).toBe(true);
    await expect(uploadDocumentWithRetry("kb-1", fakeFile("blocked.docx", 513 * 1024 * 1024))).rejects.toThrow(
      "文件大小 513.0MB，超过 512MB 上传上限",
    );
    expect(xhrCtor).not.toHaveBeenCalled();
  });
});
