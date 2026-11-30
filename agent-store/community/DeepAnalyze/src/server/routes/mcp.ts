// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Phase 6.5: connect + status 改用 engine 统一委托；Phase 8: 落实 connect/status 的 engine 委托，配置 CRUD 保留 TS

// =============================================================================
// DeepAnalyze - MCP Server Configuration API Routes
// =============================================================================

import { Hono } from "hono";
import { getRepos } from "../../store/repos/index.js";

type McpType = "stdio" | "sse" | "streamable-http" | "websocket";
type StoredServer = Record<string, unknown> & {
  id: string;
  name: string;
  type: McpType;
  enabled: boolean;
};

const MCP_TYPES = new Set<McpType>(["stdio", "sse", "streamable-http", "websocket"]);
const MAX_CONFIG_BYTES = 128 * 1024;
const MAX_PARAMS_BYTES = 64 * 1024;
const MAX_SECRET_ENTRIES = 50;
const MAX_SECRET_KEY_LENGTH = 128;
const MAX_SECRET_VALUE_LENGTH = 8192;
const MAX_PARAMS_DEPTH = 10;

class McpValidationError extends Error {}

/** Resolve the active AgentEngine without importing the engine pipeline at module load. */
async function getEngine() {
  const { getAgentEngine } = await import(
    "../../services/agent/engine/agent-engine-factory.js"
  );
  return getAgentEngine();
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function assertJsonSize(value: unknown, maxBytes: number, field: string): void {
  if (Buffer.byteLength(JSON.stringify(value), "utf8") > maxBytes) {
    throw new McpValidationError(`${field} exceeds the ${maxBytes}-byte limit`);
  }
}

function assertParamsDepth(value: unknown): void {
  const pending: Array<{ value: unknown; depth: number }> = [{ value, depth: 0 }];
  while (pending.length > 0) {
    const current = pending.pop()!;
    if (current.depth > MAX_PARAMS_DEPTH) {
      throw new McpValidationError(`params exceeds the depth limit of ${MAX_PARAMS_DEPTH}`);
    }
    if (typeof current.value !== "object" || current.value === null) {
      continue;
    }
    for (const child of Object.values(current.value)) {
      pending.push({ value: child, depth: current.depth + 1 });
    }
  }
}

function requiredString(value: unknown, field: string, maxLength: number): string {
  if (typeof value !== "string" || !value.trim() || value.length > maxLength) {
    throw new McpValidationError(`${field} must be a non-empty string of at most ${maxLength} characters`);
  }
  return value.trim();
}

function optionalString(value: unknown, field: string, maxLength: number): string | undefined {
  if (value === undefined) {
    return undefined;
  }
  if (typeof value !== "string" || value.length > maxLength) {
    throw new McpValidationError(`${field} must be a string of at most ${maxLength} characters`);
  }
  const trimmed = value.trim();
  return trimmed || undefined;
}

function parseArgs(value: unknown): string[] | undefined {
  if (value === undefined) {
    return undefined;
  }
  if (!Array.isArray(value) || value.length > 100
    || value.some((item) => typeof item !== "string" || item.length > 4096)) {
    throw new McpValidationError("args must contain at most 100 strings of at most 4096 characters each");
  }
  return value;
}

/**
 * Empty values in an edit are masks for existing secrets. An omitted map keeps
 * the previous map, while an explicitly empty map clears it.
 */
function parseSecretMap(
  value: unknown,
  existingValue: unknown,
  field: "authHeaders" | "env",
): Record<string, string> | undefined {
  const existing = isRecord(existingValue) ? existingValue : {};
  if (value === undefined) {
    const preserved = Object.fromEntries(
      Object.entries(existing).filter((entry): entry is [string, string] => typeof entry[1] === "string"),
    );
    return Object.keys(preserved).length > 0 ? preserved : undefined;
  }
  if (!isRecord(value)) {
    throw new McpValidationError(`${field} must be an object of string values`);
  }
  const entries = Object.entries(value);
  if (entries.length > MAX_SECRET_ENTRIES) {
    throw new McpValidationError(`${field} exceeds the ${MAX_SECRET_ENTRIES}-entry limit`);
  }
  const parsed: Record<string, string> = {};
  for (const [key, secret] of entries) {
    if (!key.trim() || key.trim() !== key || key.length > MAX_SECRET_KEY_LENGTH) {
      throw new McpValidationError(`${field} contains an invalid key`);
    }
    if (typeof secret !== "string" || secret.length > MAX_SECRET_VALUE_LENGTH) {
      throw new McpValidationError(`${field}.${key} must be a string of at most ${MAX_SECRET_VALUE_LENGTH} characters`);
    }
    if (secret === "") {
      if (typeof existing[key] !== "string") {
        throw new McpValidationError(`${field}.${key} has no saved value to preserve`);
      }
      parsed[key] = existing[key];
    } else {
      parsed[key] = secret;
    }
  }
  return Object.keys(parsed).length > 0 ? parsed : undefined;
}

function parseParams(value: unknown): Record<string, unknown> | undefined {
  if (value === undefined) {
    return undefined;
  }
  if (!isRecord(value)) {
    throw new McpValidationError("params must be a JSON object");
  }
  if (Object.hasOwn(value, "env")) {
    throw new McpValidationError("params.env is not supported; use the top-level env secret map");
  }
  assertJsonSize(value, MAX_PARAMS_BYTES, "params");
  assertParamsDepth(value);
  return value;
}

function parseCallTimeout(value: unknown): number | undefined {
  if (value === undefined) {
    return undefined;
  }
  if (typeof value !== "number" || !Number.isFinite(value) || value <= 0 || value > 3600) {
    throw new McpValidationError("callTimeoutSeconds must be a finite number greater than 0 and at most 3600");
  }
  return value;
}

function parseServers(raw: string | null): StoredServer[] {
  if (!raw) {
    return [];
  }
  const parsed = JSON.parse(raw) as unknown;
  if (!Array.isArray(parsed)) {
    throw new Error("mcp_servers must be a JSON array");
  }
  return parsed as StoredServer[];
}

function maskedSecrets(value: unknown): Record<string, string> | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const keys = Object.keys(value);
  return keys.length > 0 ? Object.fromEntries(keys.map((key) => [key, ""])) : undefined;
}

function publicParams(value: unknown): Record<string, unknown> | undefined {
  if (!isRecord(value)) {
    return undefined;
  }
  const publicEntries = Object.entries(value).filter(([key]) => key !== "env");
  return publicEntries.length > 0 ? Object.fromEntries(publicEntries) : undefined;
}

/** Only public fields leave the server; credentials remain in the settings snapshot. */
function publicServer(server: StoredServer): Record<string, unknown> {
  const result: Record<string, unknown> = {
    id: server.id,
    name: server.name,
    type: server.type,
    enabled: server.enabled !== false,
  };
  for (const field of ["command", "args", "url", "callTimeoutSeconds"] as const) {
    if (server[field] !== undefined) {
      result[field] = server[field];
    }
  }
  const params = publicParams(server.params);
  if (params) {
    result.params = params;
  }
  const authHeaders = maskedSecrets(server.authHeaders);
  const env = maskedSecrets(server.env);
  if (authHeaders) {
    result.authHeaders = authHeaders;
  }
  if (env) {
    result.env = env;
  }
  return result;
}

export const mcpRoutes = new Hono();

// GET / - List MCP server configurations without exposing credentials.
mcpRoutes.get("/", async (c) => {
  const repos = await getRepos();
  const servers = parseServers(await repos.settings.get("mcp_servers"));
  return c.json(servers.map(publicServer));
});

// POST / - Add or update an MCP server configuration.
mcpRoutes.post("/", async (c) => {
  try {
    const body: unknown = await c.req.json().catch(() => {
      throw new McpValidationError("request body must be valid JSON");
    });
    if (!isRecord(body)) {
      throw new McpValidationError("request body must be a JSON object");
    }
    assertJsonSize(body, MAX_CONFIG_BYTES, "request body");

    const id = requiredString(body.id, "id", 128);
    const name = requiredString(body.name, "name", 256);
    if (typeof body.type !== "string" || !MCP_TYPES.has(body.type as McpType)) {
      throw new McpValidationError("type must be stdio, sse, streamable-http, or websocket");
    }
    const type = body.type as McpType;
    const command = optionalString(body.command, "command", 4096);
    const url = optionalString(body.url, "url", 2048);
    if (type === "stdio" && !command) {
      throw new McpValidationError("command is required for stdio servers");
    }
    if (type !== "stdio" && !url) {
      throw new McpValidationError("url is required for remote MCP servers");
    }
    if (body.enabled !== undefined && typeof body.enabled !== "boolean") {
      throw new McpValidationError("enabled must be a boolean");
    }

    const repos = await getRepos();
    const servers = parseServers(await repos.settings.get("mcp_servers"));
    const idx = servers.findIndex((server) => server.id === id);
    const existing = idx >= 0 ? servers[idx] : undefined;
    const serverConfig: StoredServer = {
      id,
      name,
      type,
      command: type === "stdio" ? command : undefined,
      args: type === "stdio" ? parseArgs(body.args) : undefined,
      env: parseSecretMap(body.env, existing?.env, "env"),
      url: type !== "stdio" ? url : undefined,
      enabled: body.enabled !== false,
      authHeaders: parseSecretMap(body.authHeaders, existing?.authHeaders, "authHeaders"),
      callTimeoutSeconds: parseCallTimeout(body.callTimeoutSeconds),
      params: parseParams(body.params),
    };

    if (idx >= 0) {
      servers[idx] = serverConfig;
    } else {
      servers.push(serverConfig);
    }

    await repos.settings.set("mcp_servers", JSON.stringify(servers));
    return c.json(publicServer(serverConfig));
  } catch (error) {
    if (error instanceof McpValidationError) {
      return c.json({ error: error.message }, 400);
    }
    throw error;
  }
});

// DELETE /:id - Remove an MCP server configuration
mcpRoutes.delete("/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const servers = parseServers(await repos.settings.get("mcp_servers"));
  const filtered = servers.filter((server) => server.id !== id);

  if (filtered.length === servers.length) {
    return c.json({ error: "Server not found" }, 404);
  }

  await repos.settings.set("mcp_servers", JSON.stringify(filtered));
  return c.json({ success: true });
});

// POST /connect/:id - Confirm a saved MCP configuration without a live probe
mcpRoutes.post("/connect/:id", async (c) => {
  const id = c.req.param("id");
  const repos = await getRepos();
  const servers = parseServers(await repos.settings.get("mcp_servers"));
  const server = servers.find((item) => item.id === id);

  if (!server) {
    return c.json({ error: "Server not found" }, 404);
  }

  try {
    const engine = await getEngine();
    const result = await engine.connectMcp(id);
    return c.json({ success: result.success, status: result.status });
  } catch (err) {
    return c.json({
      error: `Connection failed: ${err instanceof Error ? err.message : String(err)}`,
    }, 500);
  }
});

// GET /status - Get connection status for all servers
mcpRoutes.get("/status", async (c) => {
  try {
    const engine = await getEngine();
    return c.json(await engine.getMcpStatus());
  } catch (error) {
    return c.json({
      error: `Failed to query MCP status: ${error instanceof Error ? error.message : String(error)}`,
    }, 500);
  }
});
