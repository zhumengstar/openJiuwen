// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 版本子应用认证桥接中间件

// =============================================================================
// DeepAnalyze - Auth Bridge Middleware (SEC-002 M1 终审 C1)
// =============================================================================
// 跨 fetch 派发边界还原认证上下文。app.ts 的 /api/plugins/* 派发器把外层
// Hono context 的 user 无条件写入 x-da-auth-user 头（有 user 总是覆盖、无
// user 总是删除——派发器是子应用唯一入口，客户端伪造的同名头无法穿透）；
// 子应用收到的是全新 context，由本中间件从头还原 user。
// 纯机制（非策略）：不判断角色/模式，仅在 c.get("user") 为空时还原；头
// 缺失或损坏时 no-op，保持未认证，交由子应用内层网关（requireAdmin）兜底。
// =============================================================================

import type { Context, MiddlewareHandler } from "hono";

/** Only the authenticated parent context may supply identity to a sub-app. */
export function delegationHeaders(c: Context): Headers {
  const headers = new Headers(c.req.raw.headers);
  headers.delete('x-da-auth-user');
  const user = c.get('user');
  if (user) { headers.set('x-da-auth-user', 'v1:' + encodeURIComponent(JSON.stringify(user))); }
  return headers;
}

export const authBridge: MiddlewareHandler = async (c, next) => {
  if (!c.get("user")) {
    const raw = c.req.header("x-da-auth-user");
    if (raw) {
      try {
        c.set("user", JSON.parse(raw.startsWith('v1:') ? decodeURIComponent(raw.slice(3)) : raw));
      } catch {
        // 损坏头：忽略，保持未认证
      }
    }
  }
  return next();
};
