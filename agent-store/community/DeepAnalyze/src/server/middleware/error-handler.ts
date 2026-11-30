// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：日志输出统一收口到 logger

// =============================================================================
// DeepAnalyze - Global Error Handler + Safe Helpers
// =============================================================================
// Addresses #232-#237, #49: unified pattern for 400/404/500 responses.
//
// Two layers:
// 1. Global errorHandler (Hono middleware) — catches all unhandled errors
// 2. Route-level helpers: safeJson(), wrapHandler(), requireResource()
//
// Usage in routes:
//   import { safeJson, wrapHandler, HttpError, requireResource } from "../middleware/error-handler.js";
//
//   // Option A: wrap entire handler
//   app.post("/", wrapHandler(async (c) => {
//     const body = await safeJson<{ name: string }>(c);
//     const item = await requireResource(repo.get(id), "Item");
//     return c.json({ item });
//   }));
//
//   // Option B: manual try/catch with helpers
//   try {
//     const body = await safeJson(c);
//   } catch (err) {
//     if (err instanceof HttpError) return c.json({ error: err.message }, err.status);
//     throw err; // global handler catches
//   }
// =============================================================================

import type { Context, ErrorHandler } from "hono";
import { logErrorOutput } from '../../utils/logger.js';


// ---------------------------------------------------------------------------
// Global Error Handler (Hono middleware)
// ---------------------------------------------------------------------------

export const errorHandler: ErrorHandler = (err, c) => {
  // HttpError carries the correct status code
  if (err instanceof HttpError) {
    return c.json({ error: err.message }, err.status as any);
  }

  // SyntaxError from c.req.json() = malformed/empty JSON body = client error
  if (err instanceof SyntaxError) {
    return c.json({ error: "Invalid or empty JSON body" }, 400);
  }

  // Everything else = server error (log full details, hide from client)
  logErrorOutput(
    `[Error] ${c.req.method} ${c.req.path}: ${err.message}`,
    err.stack,
  );

  return c.json(
    {
      error: "Internal server error",
      requestId: c.get("requestId") ?? undefined,
      timestamp: new Date().toISOString(),
    },
    500,
  );
};

// ---------------------------------------------------------------------------
// Route-level helpers
// ---------------------------------------------------------------------------

/** HTTP error with status code — throw in route handlers for non-500 responses. */
export class HttpError extends Error {
  constructor(public status: number, message: string) {
    super(message);
    this.name = "HttpError";
  }
}

/**
 * Safely parse JSON body. Returns parsed object or throws SyntaxError.
 * The global errorHandler catches SyntaxError and returns 400.
 * No need for try/catch in individual routes.
 */
export async function safeJson<T = Record<string, unknown>>(c: Context): Promise<T> {
  return await c.req.json<T>();
}

/**
 * Wrap a Hono route handler with explicit error handling.
 * HttpError → its status; SyntaxError → 400; other → 500.
 */
export function wrapHandler(
  handler: (c: Context) => Promise<Response>,
): (c: Context) => Promise<Response> {
  return async (c: Context) => {
    try {
      return await handler(c);
    } catch (err) {
      if (err instanceof HttpError) {
        return c.json({ error: err.message }, err.status as any);
      }
      if (err instanceof SyntaxError) {
        return c.json({ error: "Invalid or empty JSON body" }, 400);
      }
      logErrorOutput(
        `[Error] ${c.req.method} ${c.req.path}: ${err instanceof Error ? err.message : String(err)}`,
        err instanceof Error ? err.stack : undefined,
      );
      return c.json({ error: "Internal server error" }, 500);
    }
  };
}

/**
 * Helper to check if a resource exists, throw 404 if not.
 * Usage: `const item = await requireResource(repo.get(id), "Item");`
 */
export async function requireResource<T>(
  promise: Promise<T | null | undefined>,
  name: string,
): Promise<T> {
  const result = await promise;
  if (result === null || result === undefined) {
    throw new HttpError(404, `${name} not found`);
  }
  return result;
}
