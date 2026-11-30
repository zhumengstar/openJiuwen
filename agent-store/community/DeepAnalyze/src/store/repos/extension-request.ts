// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0

import { randomUUID } from "node:crypto";
import pg from "pg";
import type { ExtensionRequestRepo, ExtensionRequest, NewExtensionRequest } from "./interfaces.js";

/**
 * R5（Task 7）扩展申请仓库。仿 audit-log.ts 直查模式（无 RLS 需求）：
 * 管理员侧跨租户读（get/listAll/decide）；用户侧 listForTenant 带
 * WHERE tenant_id = $1 做租户隔离。
 */
export class PgExtensionRequestRepo implements ExtensionRequestRepo {
  constructor(private pool: pg.Pool) {}

  async create(r: NewExtensionRequest): Promise<ExtensionRequest> {
    const { rows } = await this.pool.query(
      `INSERT INTO extension_requests
         (id, kind, payload, tenant_id, requested_by, requested_by_name)
       VALUES ($1, $2, $3, $4, $5, $6) RETURNING *`,
      [randomUUID(), r.kind, JSON.stringify(r.payload ?? {}), r.tenantId, r.requestedBy, r.requestedByName ?? null],
    );
    return this.mapRow(rows[0]);
  }

  async listForTenant(tenantId: string): Promise<ExtensionRequest[]> {
    const { rows } = await this.pool.query(
      "SELECT * FROM extension_requests WHERE tenant_id = $1 ORDER BY created_at DESC",
      [tenantId],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async listAll(status?: "pending" | "approved" | "denied"): Promise<ExtensionRequest[]> {
    const { rows } = await this.pool.query(
      status
        ? "SELECT * FROM extension_requests WHERE status = $1 ORDER BY created_at DESC"
        : "SELECT * FROM extension_requests ORDER BY created_at DESC",
      status ? [status] : [],
    );
    return rows.map((r) => this.mapRow(r));
  }

  async get(id: string): Promise<ExtensionRequest | null> {
    const { rows } = await this.pool.query(
      "SELECT * FROM extension_requests WHERE id = $1",
      [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : null;
  }

  async decide(
    id: string,
    status: "approved" | "denied",
    decidedBy: string,
  ): Promise<ExtensionRequest | null> {
    // 原子 pending-only：并发 decide 只有一方生效，封死 get→decide 间隙的 TOCTOU 覆盖
    const { rows } = await this.pool.query(
      `UPDATE extension_requests
         SET status = $2, decided_by = $3, decided_at = now()
       WHERE id = $1 AND status = 'pending' RETURNING *`,
      [id, status, decidedBy],
    );
    return rows[0] ? this.mapRow(rows[0]) : null;
  }

  async reset(id: string): Promise<ExtensionRequest | null> {
    const { rows } = await this.pool.query(
      `UPDATE extension_requests
         SET status = 'pending', decided_by = NULL, decided_at = NULL
       WHERE id = $1 RETURNING *`,
      [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : null;
  }

  private mapRow(row: Record<string, unknown>): ExtensionRequest {
    const ts = (v: unknown): string | null =>
      v instanceof Date ? v.toISOString() : ((v as string | null) ?? null);
    return {
      id: row.id as string,
      kind: row.kind as "mcp_stdio" | "plugin",
      payload: row.payload,
      status: row.status as "pending" | "approved" | "denied",
      tenantId: row.tenant_id as string,
      requestedBy: row.requested_by as string,
      requestedByName: (row.requested_by_name as string | null) ?? null,
      decidedBy: (row.decided_by as string | null) ?? null,
      decidedAt: ts(row.decided_at),
      createdAt:
        row.created_at instanceof Date
          ? (row.created_at as Date).toISOString()
          : String(row.created_at),
    };
  }
}
