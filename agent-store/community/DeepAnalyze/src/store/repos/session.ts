// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范整改

import { randomUUID } from 'node:crypto';
import pg from 'pg';
import type { SessionRepo, Session } from './interfaces';
import { rlsQuery } from './rls-query';

// SEC-003 M2：构造函数可选 tenantId 开启租户读过滤（list/get/delete 及幂等写
// 均追加 tenant_id 谓词，跨租户 no-op）；缺省时保持无作用域语义（系统/后台路径）。
// SEC-003 M3：租户谓词方法经 rlsQuery 在事务内设 app.current_org 收窄
// （042 RLS policy 为 repo 谓词之外的第二道闸）；create 保持 pool.query
// （写侧行由调用方落库，GUC 默认 '*' 放行）。
export class PgSessionRepo implements SessionRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  async create(title?: string, kbScope?: Record<string, unknown>, tenantId?: string): Promise<Session> {
    const id = randomUUID();
    const { rows } = await this.pool.query(
      `INSERT INTO sessions (id, title, kb_scope, tenant_id) VALUES ($1, $2, $3, $4) RETURNING *`,
      [id, title ?? null, kbScope ? JSON.stringify(kbScope) : null, tenantId ?? 'default-user'],
    );
    return this.mapRow(rows[0]);
  }

  async list(): Promise<Session[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM sessions WHERE tenant_id = $1 ORDER BY updated_at DESC'
        : 'SELECT * FROM sessions ORDER BY updated_at DESC',
      this.tenantId ? [this.tenantId] : [],
    );
    return rows.map(r => this.mapRow(r));
  }

  async get(id: string): Promise<Session | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM sessions WHERE id = $1 AND tenant_id = $2'
        : 'SELECT * FROM sessions WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async delete(id: string): Promise<boolean> {
    const { rowCount } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'DELETE FROM sessions WHERE id = $1 AND tenant_id = $2'
        : 'DELETE FROM sessions WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return (rowCount ?? 0) > 0;
  }

  async updateTimestamp(id: string): Promise<void> {
    await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'UPDATE sessions SET updated_at = now() WHERE id = $1 AND tenant_id = $2'
        : 'UPDATE sessions SET updated_at = now() WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
  }

  async updateKbScope(id: string, kbScope: Record<string, unknown>): Promise<void> {
    await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'UPDATE sessions SET kb_scope = $2 WHERE id = $1 AND tenant_id = $3'
        : 'UPDATE sessions SET kb_scope = $2 WHERE id = $1',
      this.tenantId ? [id, JSON.stringify(kbScope), this.tenantId] : [id, JSON.stringify(kbScope)],
    );
  }

  async getKbDocStateSnapshot(id: string): Promise<Record<string, unknown> | null> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT kb_doc_state_snapshot FROM sessions WHERE id = $1 AND tenant_id = $2'
        : 'SELECT kb_doc_state_snapshot FROM sessions WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return parseSnapshot(rows[0]?.kb_doc_state_snapshot);
  }

  async updateKbDocStateSnapshot(id: string, snapshot: Record<string, unknown>): Promise<void> {
    await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'UPDATE sessions SET kb_doc_state_snapshot = $2, updated_at = now() WHERE id = $1 AND tenant_id = $3'
        : 'UPDATE sessions SET kb_doc_state_snapshot = $2, updated_at = now() WHERE id = $1',
      this.tenantId ? [id, JSON.stringify(snapshot), this.tenantId] : [id, JSON.stringify(snapshot)],
    );
  }

  async updateTitle(id: string, title: string): Promise<void> {
    await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'UPDATE sessions SET title = $2 WHERE id = $1 AND tenant_id = $3'
        : 'UPDATE sessions SET title = $2 WHERE id = $1',
      this.tenantId ? [id, title, this.tenantId] : [id, title],
    );
  }

  private mapRow(row: any): Session {
    return {
      id: row.id,
      title: row.title,
      kbScope: typeof row.kb_scope === 'string' ? row.kb_scope : row.kb_scope ? JSON.stringify(row.kb_scope) : null,
      kbDocStateSnapshot: parseSnapshot(row.kb_doc_state_snapshot),
      tenantId: (row.tenant_id as string) ?? 'default-user',
      createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
      updatedAt: row.updated_at instanceof Date ? row.updated_at.toISOString() : String(row.updated_at),
    };
  }
}

function parseSnapshot(value: unknown): Record<string, unknown> | null {
  if (!value) { return null; }
  try {
    const parsed = typeof value === 'string' ? JSON.parse(value) : value;
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? parsed as Record<string, unknown>
      : null;
  } catch {
    return null;
  }
}
