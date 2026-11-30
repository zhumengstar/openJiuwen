// Copyright 2025-2026 zhonghedong <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { beforeEach, describe, expect, it, vi } from "vitest";
import { attachKbDocStats, normalizeKbScope } from "../kb-doc-stats.js";

const transactionMock = vi.hoisted(() => vi.fn());

vi.mock("../../../store/pg.js", () => ({
  transaction: transactionMock,
}));

vi.mock("../../../utils/logger.js", () => ({
  logWarn: vi.fn(),
}));

interface QueryCall {
  sql: string;
  params: unknown[];
}

function createClient(options: {
  snapshot?: unknown;
  statsRows?: Array<Record<string, unknown>>;
  updatedRows?: Array<Record<string, unknown>>;
  kbExists?: boolean;
  failOnStats?: boolean;
}) {
  const calls: QueryCall[] = [];
  const query = vi.fn(async (sql: string, params: unknown[] = []) => {
    calls.push({ sql, params });

    if (options.failOnStats && sql.startsWith("SELECT count(*)::int AS total")) {
      throw new Error("stats query failed");
    }
    if (sql.startsWith("SELECT kb_doc_state_snapshot")) {
      return { rows: [options.snapshot ? { kb_doc_state_snapshot: options.snapshot } : {}] };
    }
    if (sql.startsWith("SELECT now()")) {
      return { rows: [{ now: new Date("2026-10-29T08:00:00.000Z") }] };
    }
    if (sql.startsWith("SELECT 1 FROM knowledge_bases")) {
      return { rowCount: options.kbExists === false ? 0 : 1 };
    }
    if (sql.startsWith("SELECT count(*)::int AS total")) {
      return { rows: options.statsRows ?? [] };
    }
    if (sql.startsWith("SELECT count(*) OVER()")) {
      return { rows: options.updatedRows ?? [] };
    }
    if (sql.startsWith("UPDATE sessions")) {
      return { rowCount: 1 };
    }
    throw new Error(`Unexpected SQL: ${sql}`);
  });

  return { query, calls };
}

describe("normalizeKbScope", () => {
  it("normalizes legacy kbIds to canonical all-mode scope", () => {
    expect(normalizeKbScope({ kbIds: [" kb-1 ", "kb-1", "kb-2"], webSearch: true })).toEqual({
      knowledgeBases: [
        { kbId: "kb-1", mode: "all", documentIds: [] },
        { kbId: "kb-2", mode: "all", documentIds: [] },
      ],
      webSearch: true,
    });
  });

  it("keeps selected mode even when documentIds is empty", () => {
    expect(normalizeKbScope({
      knowledgeBases: [{ kbId: "kb-1", mode: "selected", documentIds: [] }],
    })).toEqual({
      knowledgeBases: [{ kbId: "kb-1", mode: "selected", documentIds: [] }],
      webSearch: false,
    });
  });

  it("deduplicates and trims selected document IDs", () => {
    expect(normalizeKbScope({
      knowledgeBases: [{ id: "kb-1", type: "selected", documentIds: [" doc-1 ", "doc-1", 2, "doc-2"] }],
    })).toEqual({
      knowledgeBases: [{ kbId: "kb-1", mode: "selected", documentIds: ["doc-1", "doc-2"] }],
      webSearch: false,
    });
  });
});

describe("attachKbDocStats", () => {
  beforeEach(() => {
    transactionMock.mockReset();
  });

  it("builds first-run stats, sanitizes filenames, and persists the snapshot", async () => {
    const client = createClient({
      statsRows: [{ total: 3, ready: 2, error: 1, max_updated_at: new Date("2026-10-29T07:59:00.000Z") }],
      updatedRows: [{
        matched: 3,
        id: "doc-1",
        filename: "bad\r\nfilename.pdf",
        status: "ready",
        updated_at: new Date("2026-10-29T07:59:00.000Z"),
      }],
    });
    transactionMock.mockImplementation(async fn => fn(client));

    const result = await attachKbDocStats({
      scope: { knowledgeBases: [{ kbId: "kb-1", mode: "all", documentIds: [] }], webSearch: false },
      sessionId: "session-1",
      tenantId: "tenant-1",
    });

    expect(result.knowledgeBases[0].docStats).toEqual({
      version: 1,
      total: 3,
      ready: 2,
      notReady: 0,
      error: 1,
      maxUpdatedAt: "2026-10-29T07:59:00.000Z",
      capturedAt: "2026-10-29T08:00:00.000Z",
      change: {
        previousCapturedAt: null,
        changed: true,
        selectionChanged: false,
        updatedCount: 3,
        netCountDelta: null,
        updatedDocuments: [{
          docId: "doc-1",
          filename: "bad filename.pdf",
          status: "ready",
          updatedAt: "2026-10-29T07:59:00.000Z",
        }],
        truncated: false,
      },
    });

    const snapshotRead = client.calls.find(call => call.sql.includes("SELECT kb_doc_state_snapshot"));
    expect(snapshotRead?.sql).toContain("FOR UPDATE");
    expect(snapshotRead?.params).toEqual(["session-1", "tenant-1"]);

    const statsQuery = client.calls.find(call => call.sql.startsWith("SELECT count(*)::int AS total"));
    expect(statsQuery?.params).toEqual(["tenant-1", "kb-1", [], true]);

    const snapshotWrite = client.calls.find(call => call.sql.startsWith("UPDATE sessions"));
    expect(snapshotWrite?.params[0]).toEqual(JSON.stringify({
      version: 1,
      knowledgeBases: [{
        kbId: "kb-1",
        selectionKey: "all",
        total: 3,
        capturedAt: "2026-10-29T08:00:00.000Z",
      }],
    }));
  });

  it("uses the previous snapshot as the change baseline", async () => {
    const previous = {
      version: 1,
      knowledgeBases: [{
        kbId: "kb-1",
        selectionKey: "all",
        total: 2,
        capturedAt: "2026-10-29T07:00:00.000Z",
      }],
    };
    const client = createClient({
      snapshot: previous,
      statsRows: [{ total: 3, ready: 2, error: 1, max_updated_at: new Date("2026-10-29T07:59:00.000Z") }],
      updatedRows: [{
        matched: 1,
        id: "doc-1",
        filename: "updated.pdf",
        status: "ready",
        updated_at: new Date("2026-10-29T07:30:00.000Z"),
      }],
    });
    transactionMock.mockImplementation(async fn => fn(client));

    const result = await attachKbDocStats({
      scope: { knowledgeBases: [{ kbId: "kb-1", mode: "all", documentIds: [] }], webSearch: false },
      sessionId: "session-1",
      tenantId: "tenant-1",
    });

    expect(result.knowledgeBases[0].docStats?.change).toEqual({
      previousCapturedAt: "2026-10-29T07:00:00.000Z",
      changed: true,
      selectionChanged: false,
      updatedCount: 1,
      netCountDelta: 1,
      updatedDocuments: [{
        docId: "doc-1",
        filename: "updated.pdf",
        status: "ready",
        updatedAt: "2026-10-29T07:30:00.000Z",
      }],
      truncated: false,
    });

    const updatedQuery = client.calls.find(call => call.sql.startsWith("SELECT count(*) OVER()"));
    expect(updatedQuery?.params[4]).toBe("2026-10-29T07:00:00.000Z");
  });

  it("counts an empty selected scope as zero instead of all documents", async () => {
    const client = createClient({
      statsRows: [{ total: 0, ready: 0, error: 0, max_updated_at: null }],
      updatedRows: [],
    });
    transactionMock.mockImplementation(async fn => fn(client));

    const result = await attachKbDocStats({
      scope: { knowledgeBases: [{ kbId: "kb-1", mode: "selected", documentIds: [] }], webSearch: false },
      sessionId: "session-1",
      tenantId: "tenant-1",
    });

    expect(result.knowledgeBases[0].docStats?.total).toBe(0);
    const statsQuery = client.calls.find(call => call.sql.startsWith("SELECT count(*)::int AS total"));
    expect(statsQuery?.params).toEqual(["tenant-1", "kb-1", [], false]);
  });

  it("returns the original scope without docStats when statistics fail", async () => {
    const client = createClient({ failOnStats: true });
    let transactionError: unknown;
    transactionMock.mockImplementation(async fn => {
      try {
        return await fn(client);
      } catch (err) {
        transactionError = err;
        throw err;
      }
    });

    const scope = {
      knowledgeBases: [{ kbId: "kb-1", mode: "all" as const, documentIds: [] }],
      webSearch: false,
    };
    const result = await attachKbDocStats({ scope, sessionId: "session-1", tenantId: "tenant-1" });

    expect(result).toEqual(scope);
    expect(transactionError).toBeInstanceOf(Error);
    expect(client.calls.some(call => call.sql.startsWith("UPDATE sessions"))).toBe(false);
  });

  it("omits docStats for a knowledge base outside the tenant", async () => {
    const client = createClient({ kbExists: false });
    transactionMock.mockImplementation(async fn => fn(client));

    const result = await attachKbDocStats({
      scope: { knowledgeBases: [{ kbId: "kb-other", mode: "all", documentIds: [] }], webSearch: false },
      sessionId: "session-1",
      tenantId: "tenant-1",
    });

    expect(result.knowledgeBases[0].docStats).toBeUndefined();
    const existsQuery = client.calls.find(call => call.sql.startsWith("SELECT 1 FROM knowledge_bases"));
    expect(existsQuery?.params).toEqual(["kb-other", "tenant-1"]);
  });
});
