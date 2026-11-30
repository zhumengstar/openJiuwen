// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0

import { randomUUID } from "node:crypto";
import pg from "pg";
import type { AuditLogRepo, AuditLogEntry } from "./interfaces.js";

export class PgAuditLogRepo implements AuditLogRepo {
  constructor(private pool: pg.Pool) {}

  async insert(entry: AuditLogEntry): Promise<AuditLogEntry> {
    const id = entry.id ?? randomUUID();
    const { rows } = await this.pool.query(
      `INSERT INTO audit_log (id, user_id, actor_name, action, resource, details, org_id)
       VALUES ($1, $2, $3, $4, $5, $6, $7) RETURNING *`,
      [
        id,
        entry.userId,
        entry.actorName,
        entry.action,
        entry.target,
        JSON.stringify(entry.detail ?? {}),
        entry.orgId ?? null,
      ],
    );
    return this.mapRow(rows[0]);
  }

  async listRecent(limit = 100, orgId?: string): Promise<AuditLogEntry[]> {
    // SEC-002 M2：orgId 给定时按组织过滤（admin 审计列表）；缺省全量。
    const { rows } = await this.pool.query(
      orgId
        ? "SELECT * FROM audit_log WHERE org_id = $1 ORDER BY created_at DESC LIMIT $2"
        : "SELECT * FROM audit_log ORDER BY created_at DESC LIMIT $1",
      orgId ? [orgId, limit] : [limit],
    );
    return rows.map((r) => this.mapRow(r));
  }

  private mapRow(row: Record<string, unknown>): AuditLogEntry {
    return {
      id: row.id as string,
      userId: (row.user_id as string) ?? "",
      actorName: (row.actor_name as string) ?? "",
      action: row.action as string,
      target: (row.resource as string) ?? "",
      detail: (row.details as Record<string, unknown>) ?? {},
      orgId: (row.org_id as string | null) ?? null,
      createdAt:
        row.created_at instanceof Date
          ? (row.created_at as Date).toISOString()
          : String(row.created_at),
    };
  }
}
