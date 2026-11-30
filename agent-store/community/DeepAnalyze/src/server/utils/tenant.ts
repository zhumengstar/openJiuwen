// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0

import type { Context } from "hono";

/** 从认证上下文取租户键（SEC-003 M2）。hub 模式 = orgId；none/local 回退 default-user。 */
export function tenantOf(c: Context): string {
  const user = (c as Context).get("user") as { orgId?: string } | undefined;
  return user?.orgId ?? "default-user";
}
