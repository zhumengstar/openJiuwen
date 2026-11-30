// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { randomUUID } from 'node:crypto';
import pg from 'pg';
import type { KnowledgeBaseRepo, KnowledgeBase } from './interfaces';
import { rlsQuery } from './rls-query';

// SEC-003 M2：构造函数可选 tenantId 开启租户读过滤（list/get/update/delete/
// getAnyId 均追加 tenant_id 谓词，跨租户 update 返回 undefined / delete false）；
// 缺省时保持无作用域语义（系统/后台路径）。
// SEC-003 M3：租户谓词方法经 rlsQuery 在事务内设 app.current_org 收窄
// （042 RLS policy 为 repo 谓词之外的第二道闸）；create 保持 pool.query。
// getDocumentBytes（Task 6 配额聚合）tenantId 是方法参数而非构造器值，
// 传方法参数。
export class PgKnowledgeBaseRepo implements KnowledgeBaseRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  async create(name: string, ownerId: string, description?: string, visibility?: string, tenantId?: string): Promise<KnowledgeBase> {
    const id = randomUUID();
    const { rows } = await this.pool.query(
      `INSERT INTO knowledge_bases (id, name, description, owner_id, visibility, tenant_id) VALUES ($1, $2, $3, $4, $5, $6) RETURNING *`,
      [id, name, description ?? null, ownerId, visibility ?? 'private', tenantId ?? 'default-user'],
    );
    return this.mapRow(rows[0]);
  }

  async get(id: string): Promise<KnowledgeBase | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM knowledge_bases WHERE id = $1 AND tenant_id = $2'
        : 'SELECT * FROM knowledge_bases WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async list(): Promise<KnowledgeBase[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM knowledge_bases WHERE tenant_id = $1 ORDER BY created_at DESC'
        : 'SELECT * FROM knowledge_bases ORDER BY created_at DESC',
      this.tenantId ? [this.tenantId] : [],
    );
    return rows.map(r => this.mapRow(r));
  }

  async update(id: string, fields: { name?: string; description?: string; visibility?: string; lastPreprocessedAt?: Date | null; lastPreprocessStatus?: 'success' | 'failed' | null; lastPreprocessError?: string | null }): Promise<KnowledgeBase | undefined> {
    const sets: string[] = [];
    const values: any[] = [];
    let idx = 1;
    if (fields.name !== undefined) { sets.push(`name = $${idx++}`); values.push(fields.name); }
    if (fields.description !== undefined) { sets.push(`description = $${idx++}`); values.push(fields.description); }
    if (fields.visibility !== undefined) { sets.push(`visibility = $${idx++}`); values.push(fields.visibility); }
    if (fields.lastPreprocessedAt !== undefined) { sets.push(`last_preprocessed_at = $${idx++}`); values.push(fields.lastPreprocessedAt); }
    if (fields.lastPreprocessStatus !== undefined) { sets.push(`last_preprocess_status = $${idx++}`); values.push(fields.lastPreprocessStatus); }
    if (fields.lastPreprocessError !== undefined) { sets.push(`last_preprocess_error = $${idx++}`); values.push(fields.lastPreprocessError); }
    if (sets.length === 0) { return this.get(id); }
    sets.push(`updated_at = now()`);
    values.push(id);
    // SEC-003 M2：租户作用域下跨租户行不匹配 → rowCount 0 → undefined
    const tenantPred = this.tenantId ? ` AND tenant_id = $${idx + 1}` : '';
    if (this.tenantId) { values.push(this.tenantId); }
    const { rowCount } = await rlsQuery(this.pool, this.tenantId,
      `UPDATE knowledge_bases SET ${sets.join(', ')} WHERE id = $${idx}${tenantPred}`,
      values,
    );
    if ((rowCount ?? 0) === 0) { return undefined; }
    return this.get(id);
  }

  async delete(id: string): Promise<boolean> {
    const { rowCount } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'DELETE FROM knowledge_bases WHERE id = $1 AND tenant_id = $2'
        : 'DELETE FROM knowledge_bases WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return (rowCount ?? 0) > 0;
  }

  async getAnyId(): Promise<string | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT id FROM knowledge_bases WHERE tenant_id = $1 LIMIT 1'
        : 'SELECT id FROM knowledge_bases LIMIT 1',
      this.tenantId ? [this.tenantId] : [],
    );
    return rows[0]?.id;
  }

  // SEC-003 M3：租户文档总量（字节）。documents 经 kb_id JOIN
  // knowledge_bases 取租户血缘聚合；file_size BIGINT（Task 5/041）→
  // ::bigint + Number() 防 pg 把大整数串成字符串。
  async getDocumentBytes(tenantId: string): Promise<number> {
    const { rows } = await rlsQuery(this.pool, tenantId,
      `SELECT COALESCE(SUM(d.file_size), 0)::bigint AS total
       FROM documents d JOIN knowledge_bases k ON d.kb_id = k.id WHERE k.tenant_id = $1`,
      [tenantId],
    );
    return Number(rows[0]?.total ?? 0);
  }

  private mapRow(row: any): KnowledgeBase {
    return {
      id: row.id,
      name: row.name,
      description: row.description,
      ownerId: row.owner_id,
      visibility: row.visibility,
      tenantId: (row.tenant_id as string) ?? 'default-user',
      createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
      updatedAt: row.updated_at instanceof Date ? row.updated_at.toISOString() : String(row.updated_at),
      lastPreprocessedAt: row.last_preprocessed_at instanceof Date ? row.last_preprocessed_at.toISOString() : (row.last_preprocessed_at ? String(row.last_preprocessed_at) : undefined),
      lastPreprocessStatus: row.last_preprocess_status ?? undefined,
      lastPreprocessError: row.last_preprocess_error ?? undefined,
    };
  }
}
