import { attachmentByteLimits } from "../services/session/shared-media-path.js";
import { createHash } from "node:crypto";
// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0

import type { Hono, MiddlewareHandler } from "hono";
import { tenantOf } from "./utils/tenant.js";
import type { WsServerMessage } from "./ws.js";
import { logWarn } from "../utils/logger.js";
import { attachmentCapability, ATTACHMENT_CAPABILITY_HEADER, knowledgeServiceHeaders } from "./knowledge-service-auth.js";

const LOCAL_REPORT_PATHS = new Set([
  "/api/reports",
  "/api/reports/pushed-by-kb",
]);
const SESSION_REPORT_PATTERN = /^\/api\/reports\/sessions\/[^/]+\/reports$/;

export interface SessionAttachmentKnowledgeBaseResult {
  kbId: string;
  created: boolean;
  documentIds: string[];
}

export interface KnowledgeServiceEvent {
  kbId: string;
  message: WsServerMessage;
}

export interface KnowledgeEventsRelay {
  stop: () => void;
}

interface KnowledgeEventsRelayOptions {
  onEvent?: (event: KnowledgeServiceEvent) => void;
  wait?: (delayMs: number) => Promise<void>;
}

function joinServiceUrl(serviceUrl: string, path: string, search: string): string {
  const normalizedBase = serviceUrl.endsWith("/") ? serviceUrl : `${serviceUrl}/`;
  return `${normalizedBase}${path.replace(/^\//, "")}${search}`;
}

function shouldKeepReportRouteLocal(method: string, path: string): boolean {
  if (method !== "GET") {
    return false;
  }
  return LOCAL_REPORT_PATHS.has(path) || SESSION_REPORT_PATTERN.test(path);
}

function buildProxyHandler(serviceUrl: string): MiddlewareHandler {
  return async (c, next) => {
    // This operation is only callable after the BFF has authorized session/media.
    if (decodeURIComponent(c.req.path).replace(/\/+$/, "") === "/api/knowledge/session-attachments") {
      return c.json({ error: "Not found" }, 404);
    }
    if (/^\/api\/knowledge\/kbs\/[^/]+\/preprocess(?:\/(?:status|cancel|report))?$/.test(c.req.path) || shouldKeepReportRouteLocal(c.req.method, c.req.path)) {
      return next();
    }

    if (!serviceUrl) return c.json({ error: "Knowledge service is not configured", retryable: true }, 503);
    const requestUrl = new URL(c.req.url);
    requestUrl.searchParams.delete("token");
    const targetUrl = joinServiceUrl(serviceUrl, c.req.path, requestUrl.search);
    const user = c.get("user") as { id?: string } | undefined;
    let headers: Headers;
    try {
      headers = knowledgeServiceHeaders(tenantOf(c), user?.id ?? "default-user", c.req.raw.headers);
    } catch {
      return c.json({ error: "Knowledge service authentication is not configured" }, 503);
    }

    const hasRequestBody = c.req.method !== "GET" && c.req.method !== "HEAD";
    const requestBody = hasRequestBody ? c.req.raw.clone().body : undefined;
    const requestInit: RequestInit = {
      method: c.req.method,
      headers,
      body: requestBody,
      redirect: "manual",
    };
    if (requestBody) {
      (requestInit as RequestInit & { duplex: "half" }).duplex = "half";
    }

    try {
      const response = await fetch(targetUrl, requestInit);
      return new Response(response.body, {
        status: response.status,
        statusText: response.statusText,
        headers: new Headers(response.headers),
      });
    } catch (err) {
      logWarn(
        "[KnowledgeService] Proxy request failed:",
        err instanceof Error ? err.message : String(err),
      );
      return c.json({ error: "Knowledge service unavailable" }, 502);
    }
  };
}

export function mountKnowledgeServiceProxy(app: Hono, serviceUrl: string): void {
  const proxyHandler = buildProxyHandler(serviceUrl);
  app.all("/api/search", proxyHandler);
  app.all("/api/search/*", proxyHandler);
  app.all("/api/search-test/*", proxyHandler);
  app.all("/api/knowledge", proxyHandler);
  app.all("/api/knowledge/*", proxyHandler);
  app.all("/api/files/*", proxyHandler);
  app.all("/api/preview/*", proxyHandler);
  app.all("/api/reports", proxyHandler);
  app.all("/api/reports/*", proxyHandler);
}

export async function createSessionAttachmentKnowledgeBase(
  serviceUrl: string,
  sessionId: string,
  mediaIds: string[],
  tenantId: string,
): Promise<SessionAttachmentKnowledgeBaseResult> {
  if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(sessionId)) {
    throw new Error("Session not found");
  }
  const { getRepos } = await import("../store/repos/index.js");
  const repos = await getRepos();
  if (!await repos.forTenant(tenantId).session.get(sessionId)) {
    throw new Error("Session not found");
  }
  const { MediaStore } = await import("../services/session/media-store.js");
  const { DEEPANALYZE_CONFIG } = await import("../core/config.js");
  if (mediaIds.length > 50 || new Set(mediaIds).size !== mediaIds.length) throw new Error("Invalid session media references");
  const mediaManifest: import("./knowledge-service-auth.js").AttachmentManifestEntry[] = [];
  const originals: Array<{ mediaId: string; fileBytes: number }> = [];
  const { maxFileBytes, maxTotalBytes } = attachmentByteLimits();
  let totalBytes = 0;
  for (const mediaId of mediaIds) {
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(mediaId)
      || !await MediaStore.getMeta(DEEPANALYZE_CONFIG.dataDir, sessionId, mediaId)) {
      throw new Error("Session media not found");
    }
    const fileBytes = MediaStore.originalSize(DEEPANALYZE_CONFIG.dataDir, sessionId, mediaId);
    if (fileBytes === null || fileBytes > maxFileBytes || fileBytes > maxTotalBytes - totalBytes) throw new Error("Attachment byte limit exceeded");
    totalBytes += fileBytes;
    originals.push({ mediaId, fileBytes });
  }
  for (const { mediaId, fileBytes } of originals) {
    const original = await MediaStore.readOriginalBounded(DEEPANALYZE_CONFIG.dataDir, sessionId, mediaId, fileBytes);
    if (!original) throw new Error("Session media original not found");
    if (original.data.byteLength !== fileBytes) throw new Error("Attachment changed during reading");
    mediaManifest.push({ mediaId, fileName: original.fileName, mimeType: original.mimeType, size: original.data.byteLength, sha256: createHash("sha256").update(original.data).digest("hex") });
  }
  const targetUrl = joinServiceUrl(
    serviceUrl,
    "/api/knowledge/session-attachments",
    "",
  );
  const headers = knowledgeServiceHeaders(tenantId);
  headers.set("Content-Type", "application/json");
  headers.set(ATTACHMENT_CAPABILITY_HEADER, attachmentCapability(tenantId, sessionId, mediaIds, Date.now(), mediaManifest));
  const response = await fetch(targetUrl, {
    method: "POST",
    headers,
    body: JSON.stringify({ sessionId, mediaIds, mediaManifest }),
    redirect: "error",
    signal: AbortSignal.timeout(30_000),
  });

  if (!response.ok) {
    throw new Error(
      `Knowledge service rejected session attachments: ${response.status}`,
    );
  }

  const result = await response.json() as Partial<SessionAttachmentKnowledgeBaseResult>;
  if (typeof result.kbId !== "string" || !result.kbId) {
    throw new Error("Knowledge service returned no kbId for session attachments");
  }
  return {
    kbId: result.kbId,
    created: result.created === true,
    documentIds: Array.isArray(result.documentIds) ? result.documentIds : [],
  };
}

export function parseKnowledgeEventLine(line: string): KnowledgeServiceEvent | null {
  if (!line.startsWith("data:")) {
    return null;
  }

  const payload = line.slice("data:".length).trim();
  if (!payload) {
    return null;
  }

  try {
    const event = JSON.parse(payload) as Partial<KnowledgeServiceEvent>;
    if (typeof event.kbId !== "string" || !event.kbId || !event.message) {
      return null;
    }
    return event as KnowledgeServiceEvent;
  } catch {
    return null;
  }
}

async function relayKnowledgeEvents(
  serviceUrl: string,
  signal: AbortSignal,
  onEvent: (event: KnowledgeServiceEvent) => void,
): Promise<void> {
  const response = await fetch(joinServiceUrl(serviceUrl, "/api/knowledge/events", ""), {
    headers: (() => {
      const headers = knowledgeServiceHeaders("*", "system");
      headers.delete("X-Tenant-Id"); // Authenticated service-wide stream; browser filtering happens at WS subscriptions.
      headers.set("Accept", "text/event-stream");
      return headers;
    })(),
    signal,
  });
  if (!response.ok || !response.body) {
    await response.body?.cancel();
    throw new Error(`Knowledge events endpoint returned ${response.status}`);
  }

  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let pendingLine = "";

  const handleLine = (line: string): void => {
    const event = parseKnowledgeEventLine(line);
    if (event) {
      onEvent(event);
    }
  };

  while (true) {
    const { done, value } = await reader.read();
    if (done) {
      break;
    }

    pendingLine += decoder.decode(value, { stream: true });
    const lines = pendingLine.split(/\r?\n/);
    pendingLine = lines.pop() ?? "";
    for (const line of lines) {
      handleLine(line);
    }
  }

  pendingLine += decoder.decode();
  if (pendingLine) {
    handleLine(pendingLine);
  }
}

export function startKnowledgeEventsRelay(
  serviceUrl: string,
  options: KnowledgeEventsRelayOptions = {},
): KnowledgeEventsRelay {
  const controller = new AbortController();
  const onEvent = options.onEvent ?? (() => {});
  const wait = options.wait ?? ((delayMs: number) => new Promise<void>((resolve) => {
    setTimeout(resolve, delayMs);
  }));
  let stopped = false;

  const run = async (): Promise<void> => {
    let attempt = 0;
    while (!stopped) {
      try {
        await relayKnowledgeEvents(serviceUrl, controller.signal, onEvent);
      } catch (err) {
        if (!stopped) {
          logWarn(
            "[KnowledgeService] Events relay disconnected:",
            err instanceof Error ? err.message : String(err),
          );
        }
      }

      if (stopped) {
        break;
      }

      const delayMs = Math.min(1_000 * 2 ** attempt, 30_000);
      attempt += 1;
      await wait(delayMs);
    }
  };

  void run();
  return {
    stop: () => {
      stopped = true;
      controller.abort();
    },
  };
}
