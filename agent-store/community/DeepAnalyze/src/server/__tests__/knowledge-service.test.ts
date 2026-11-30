// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0

import { Hono } from "hono";
import type { Context } from "hono";
import { cors } from "hono/cors";
import { randomBytes } from "node:crypto";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import {
  createSessionAttachmentKnowledgeBase,
  mountKnowledgeServiceProxy,
  parseKnowledgeEventLine,
  startKnowledgeEventsRelay,
} from "../knowledge-service.js";

const fixture = vi.hoisted(() => ({ sessionGet: vi.fn(), mediaGet: vi.fn(), mediaRead: vi.fn() }));
vi.mock("../../store/repos/index.js", () => ({ getRepos: async () => ({ forTenant: () => ({ session: { get: fixture.sessionGet } }) }) }));
vi.mock("../../services/session/media-store.js", () => ({ MediaStore: { getMeta: fixture.mediaGet, readOriginalBounded: fixture.mediaRead, originalSize: () => Buffer.byteLength("synthetic-document") } }));
beforeEach(() => {
  vi.clearAllMocks();
  vi.stubEnv("KNOWLEDGE_SERVICE_SECRET", randomBytes(32).toString("hex"));
  fixture.sessionGet.mockResolvedValue({ id: "session-1" });
  fixture.mediaGet.mockResolvedValue({ mediaId: "media-1" });
  fixture.mediaRead.mockResolvedValue({ data: Buffer.from("synthetic-document"), fileName: "sample.txt", mimeType: "text/plain" });
});
afterEach(() => vi.unstubAllEnvs());

type UserContext = Context<{
  Variables: {
    user: { orgId?: string };
  };
}, string, Record<string, never>>;

function setUserContext(c: Context, next: () => Promise<void>): Promise<void> {
  (c as unknown as UserContext).set("user", { orgId: "tenant-a" });
  return next();
}

function createProxyApp(): Hono {
  const app = new Hono();
  app.use("*", cors());
  app.use("*", setUserContext);
  mountKnowledgeServiceProxy(app, "http://knowledge:8082/");
  app.get("/api/reports", (c) => c.json({ local: "reports" }));
  app.get("/api/reports/pushed-by-kb", (c) => c.json({ local: "pushed" }));
  app.get("/api/reports/sessions/:sessionId/reports", (c) => c.json({ local: "session" }));
  return app;
}

function requestHeaders(requestInit: RequestInit): Headers {
  return requestInit.headers instanceof Headers
    ? requestInit.headers
    : new Headers(requestInit.headers);
}

function requestBody(requestInit: RequestInit): string {
  return requestInit.body as string;
}

describe("knowledge service proxy", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("forwards method, path, query, body, and identity headers", async () => {
    const fetchMock = vi.fn(async (
      _targetUrl: RequestInfo | URL,
      _requestInit?: RequestInit,
    ) => new Response(JSON.stringify({ proxied: true }), {
      status: 201,
      headers: { "Content-Type": "application/json" },
    }));
    vi.stubGlobal("fetch", fetchMock);

    const response = await createProxyApp().request(
      "/api/files/upload?part=1",
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "X-Request-Id": "request-1",
          "X-User-Id": "spoofed-user",
          "X-Tenant-Id": "spoofed-tenant",
          "Authorization": "Bearer synthetic-browser-value",
          "Cookie": "synthetic=value",
        },
        body: JSON.stringify({ filename: "a.pdf" }),
      },
    );

    expect(response.status).toBe(201);
    expect(await response.json()).toEqual({ proxied: true });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    const [targetUrl, requestInit] = fetchMock.mock.calls[0] as [string, RequestInit & { duplex: string }];
    expect(String(targetUrl)).toBe("http://knowledge:8082/api/files/upload?part=1");
    expect(requestInit.method).toBe("POST");
    expect(requestHeaders(requestInit).get("X-Tenant-Id")).toBe("tenant-a");
    expect(requestHeaders(requestInit).get("X-Request-Id")).not.toBe("request-1");
    expect(requestHeaders(requestInit).get("X-User-Id")).toBe("default-user");
    expect(requestHeaders(requestInit).has("X-Knowledge-Service-Secret")).toBe(true);
    expect(requestHeaders(requestInit).has("Authorization")).toBe(false);
    expect(requestHeaders(requestInit).has("Cookie")).toBe(false);
    expect(requestInit.duplex).toBe("half");
  });

  it("keeps local report routes local", async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    const app = createProxyApp();

    const reports = await app.request("/api/reports");
    const pushed = await app.request("/api/reports/pushed-by-kb");
    const session = await app.request("/api/reports/sessions/session-1/reports");

    expect(await reports.json()).toEqual({ local: "reports" });
    expect(await pushed.json()).toEqual({ local: "pushed" });
    expect(await session.json()).toEqual({ local: "session" });
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("rejects the internal attachment operation through the generic proxy", async () => {
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    expect((await createProxyApp().request("/api/knowledge/session-attachments", { method: "POST" })).status).toBe(404);
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it("fails closed when service authentication is unconfigured", async () => {
    vi.stubEnv("KNOWLEDGE_SERVICE_SECRET", "");
    expect((await createProxyApp().request("/api/knowledge/kbs")).status).toBe(503);
  });

  it("returns 502 when the knowledge service is unavailable", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => {
      throw new Error("connection refused");
    }));

    const response = await createProxyApp().request("/api/knowledge");
    expect(response.status).toBe(502);
    expect(await response.json()).toEqual({ error: "Knowledge service unavailable" });
  });
});

describe("knowledge service session attachments", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("sends session and media ids with tenant identity", async () => {
    const fetchMock = vi.fn(async (
      _targetUrl: RequestInfo | URL,
      _requestInit?: RequestInit,
    ) => new Response(JSON.stringify({
      kbId: "kb-1",
      created: true,
      documentIds: ["doc-1"],
    }), { headers: { "Content-Type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);

    const result = await createSessionAttachmentKnowledgeBase(
      "http://knowledge:8082",
      "session-1",
      ["media-1", "media-2"],
      "tenant-a",
    );

    expect(result).toEqual({
      kbId: "kb-1",
      created: true,
      documentIds: ["doc-1"],
    });
    const [targetUrl, requestInit] = fetchMock.mock.calls[0] as [string, RequestInit];
    expect(String(targetUrl)).toBe("http://knowledge:8082/api/knowledge/session-attachments");
    expect(requestInit.method).toBe("POST");
    expect(requestHeaders(requestInit).get("Content-Type")).toBe("application/json");
    expect(requestHeaders(requestInit).get("X-Tenant-Id")).toBe("tenant-a");
    expect(JSON.parse(requestBody(requestInit))).toMatchObject({
      sessionId: "session-1",
      mediaIds: ["media-1", "media-2"],
    });
  });

  it("rejects responses without a kb id", async () => {
    vi.stubGlobal("fetch", vi.fn(async () => new Response(JSON.stringify({}), {
      headers: { "Content-Type": "application/json" },
    })));

    await expect(createSessionAttachmentKnowledgeBase(
      "http://knowledge:8082",
      "session-1",
      ["media-1"],
      "tenant-a",
    )).rejects.toThrow("Knowledge service returned no kbId for session attachments");
  });

  it("rejects attachment sizes before reading any file bytes or calling the service", async () => {
    vi.stubEnv("DA_UPLOAD_MAX_MEDIA_MB", "0");
    const remote = vi.fn(); vi.stubGlobal("fetch", remote);
    await expect(createSessionAttachmentKnowledgeBase("http://knowledge:8082", "session-1", ["media-1"], "tenant-a")).rejects.toThrow("Attachment byte limit exceeded");
    expect(fixture.mediaRead).not.toHaveBeenCalled();
    expect(remote).not.toHaveBeenCalled();
  });

  it("rejects foreign sessions before any media read or remote side effects", async () => {
    fixture.sessionGet.mockResolvedValue(undefined);
    fixture.mediaGet.mockClear();
    const fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    await expect(createSessionAttachmentKnowledgeBase("http://knowledge.example.com", "foreign-session", ["media-1"], "tenant-a")).rejects.toThrow("Session not found");
    expect(fixture.mediaGet).not.toHaveBeenCalled();
    expect(fetchMock).not.toHaveBeenCalled();
  });
});

describe("knowledge service events", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("parses data events and ignores keepalive lines", () => {
    const message = { type: "document_status", status: "ready" };
    expect(parseKnowledgeEventLine(`data:${JSON.stringify({ kbId: "kb-1", message })}`))
      .toEqual({ kbId: "kb-1", message });
    expect(parseKnowledgeEventLine(": keepalive")).toBeNull();
    expect(parseKnowledgeEventLine("data: not-json")).toBeNull();
    expect(parseKnowledgeEventLine("data:{\"kbId\":\"kb-1\"}")).toBeNull();
  });

  it("broadcasts events and stops before reconnecting", async () => {
    const events: Array<{ kbId: string; message: unknown }> = [];
    let relayRef: { stop: () => void } | null = null;
    vi.stubGlobal("fetch", vi.fn(async () => new Response(
      `data:${JSON.stringify({ kbId: "kb-1", message: { type: "ready" } })}\n\n`,
      { headers: { "Content-Type": "text/event-stream" } },
    )));

    const relay = startKnowledgeEventsRelay("http://knowledge:8082", {
      onEvent: (event) => {
        events.push(event);
      },
      wait: async () => {
        relayRef?.stop();
      },
    });
    relayRef = relay;

    await vi.waitFor(() => {
      expect(events).toEqual([{ kbId: "kb-1", message: { type: "ready" } }]);
    });
    relay.stop();
  });
});
