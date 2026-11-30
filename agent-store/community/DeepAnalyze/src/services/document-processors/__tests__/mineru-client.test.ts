// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import {
  DEFAULT_MINERU_CONFIG,
  MinerUClient,
} from "../mineru-client.js";
import { checkMinerUHealth } from "../mineru-health.js";

function jsonResponse(payload: unknown): Response {
  return new Response(JSON.stringify(payload), {
    headers: { "Content-Type": "application/json" },
  });
}

describe("MinerU client", () => {
  let tempDir: string;

  afterEach(async () => {
    vi.unstubAllGlobals();
    if (tempDir) {
      await rm(tempDir, { recursive: true, force: true });
    }
  });

  it("prefers the MinerU 4.x health endpoint", async () => {
    const fetchMock = vi.fn(async (_url: RequestInfo | URL) =>
      jsonResponse({ version: "4.0.12" }));
    vi.stubGlobal("fetch", fetchMock);

    const health = await checkMinerUHealth("http://mineru:8001/");

    expect(health).toEqual({
      healthy: true,
      endpoint: "http://mineru:8001/v1/health",
      status: 200,
    });
    expect(fetchMock.mock.calls.map(([url]) => String(url))).toEqual([
      "http://mineru:8001/v1/health",
    ]);
  });

  it("falls back to the legacy MinerU health endpoint", async () => {
    const fetchMock = vi.fn(async (
      url: RequestInfo | URL,
      _init?: RequestInit,
    ) => {
      if (String(url).endsWith("/v1/health")) {
        return new Response("not found", { status: 404 });
      }
      return jsonResponse({ version: "0.7.6" });
    });
    vi.stubGlobal("fetch", fetchMock);

    const health = await checkMinerUHealth("http://mineru:8001");

    expect(health).toEqual({
      healthy: true,
      endpoint: "http://mineru:8001/health",
      status: 200,
    });
    expect(fetchMock.mock.calls.map(([url]) => String(url))).toEqual([
      "http://mineru:8001/v1/health",
      "http://mineru:8001/health",
    ]);
  });

  it("does not retry the legacy endpoint after a network failure", async () => {
    const fetchMock = vi.fn(async () => {
      throw new Error("connect ECONNREFUSED");
    });
    vi.stubGlobal("fetch", fetchMock);

    const health = await checkMinerUHealth("http://mineru:8001", 3000);

    expect(health.healthy).toBe(false);
    expect(health.error).toBe("connect ECONNREFUSED");
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("uses the async task API for small files", async () => {
    tempDir = await mkdtemp(join(tmpdir(), "mineru-client-"));
    const filePath = join(tempDir, "sample.pdf");
    await writeFile(filePath, Buffer.from("sample-pdf"));

    const responses = [
      jsonResponse({ task_id: "task-1" }),
      jsonResponse({ status: "completed" }),
      jsonResponse({
        task_id: "task-1",
        results: {
          "sample.pdf": {
            md_content: "# parsed",
            middle_json: JSON.stringify({ pages: 1 }),
            content_list: JSON.stringify([{ type: "text", text: "parsed" }]),
            images: {},
          },
        },
      }),
    ];
    const fetchMock = vi.fn(async (
      _url: RequestInfo | URL,
      _init?: RequestInit,
    ) => responses.shift());
    vi.stubGlobal("fetch", fetchMock);

    const client = new MinerUClient({
      ...DEFAULT_MINERU_CONFIG,
      apiUrl: "http://mineru:8001",
      enabled: true,
    });
    const result = await client.parse(filePath);

    expect(result.mdContent).toBe("# parsed");
    expect(result.taskId).toBe("task-1");
    expect(result.middleJson).toEqual({ pages: 1 });
    expect(result.contentList).toEqual([{ type: "text", text: "parsed" }]);
    expect(fetchMock.mock.calls.map(([url]) => String(url))).toEqual([
      "http://mineru:8001/tasks",
      "http://mineru:8001/tasks/task-1",
      "http://mineru:8001/tasks/task-1/result",
    ]);
    expect(fetchMock.mock.calls[0]?.[1]?.method).toBe("POST");
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/file_parse")))
      .toBe(false);
  });

  it("rejects when the async task fails", async () => {
    tempDir = await mkdtemp(join(tmpdir(), "mineru-client-"));
    const filePath = join(tempDir, "failed.pdf");
    await writeFile(filePath, Buffer.from("failed-pdf"));

    const responses = [
      jsonResponse({ task_id: "task-2" }),
      jsonResponse({ status: "failed", error: "engine failed" }),
    ];
    vi.stubGlobal("fetch", vi.fn(async () => responses.shift()));

    const client = new MinerUClient({
      ...DEFAULT_MINERU_CONFIG,
      apiUrl: "http://mineru:8001",
      enabled: true,
    });

    await expect(client.parse(filePath)).rejects.toThrow(
      "MinerU task failed: engine failed",
    );
  });
});
