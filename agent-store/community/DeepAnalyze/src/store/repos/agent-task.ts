// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：空值判断统一使用严格等值；为单语句分支补充花括号

import { randomUUID } from 'node:crypto';
import pg from 'pg';
import type { AgentTaskRepo, AgentTask, NewAgentTask } from './interfaces';
import { rlsQuery } from './rls-query';

/** Strip PostgreSQL-incompatible characters before JSON serialization.
 *  See message.ts for full rationale — must use replacer to catch lone surrogates. */
const LONE_SURROGATE_RE = /[\uD800-\uDBFF](?![\uDC00-\uDFFF])|(?<![\uD800-\uDBFF])[\uDC00-\uDFFF]/g;
function sanitizeJsonForPg(obj: unknown): string {
  return JSON.stringify(obj, (_key, value) => {
    if (typeof value === 'string') {
      return value
        .replace(/\u0000/g, '')
        .replace(LONE_SURROGATE_RE, '\ufffd');
    }
    return value;
  });
}

// SEC-003 M2：构造函数可选 tenantId 开启租户读过滤（get/listBySession 追加
// tenant_id 谓词）。updateStatus 不加——fire-and-forget 系统回调按 id 定位，
// 恒走无作用域实例。缺省 tenantId 时保持无作用域语义（系统/后台路径）。
// SEC-003 M3：get/listBySession 经 rlsQuery 在事务内设 app.current_org 收窄
// （042 RLS 第二道闸）；create/updateStatus 保持 pool.query（系统路径）。
export class PgAgentTaskRepo implements AgentTaskRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  async create(data: NewAgentTask): Promise<AgentTask> {
    // If an ID was provided, use it; otherwise generate one
    const id = data.id ?? randomUUID();
    const { rows } = await this.pool.query(
      `INSERT INTO agent_tasks (id, parent_task_id, session_id, agent_type, status, input, tenant_id) VALUES ($1, $2, $3, $4, 'pending', $5, $6) RETURNING *`,
      [id, data.parentTaskId ?? null, data.sessionId ?? null, data.agentType, data.input ? sanitizeJsonForPg(data.input) : null, data.tenantId ?? 'default-user'],
    );
    return this.mapRow(rows[0]);
  }

  // fire-and-forget 系统回调（SEC-003 M2 明确不加租户谓词）：按 id 幂等写。
  async bindEngineTaskId(id: string, engineTaskId: string): Promise<void> {
    const result = await this.pool.query(
      'UPDATE agent_tasks SET engine_task_id = $2 WHERE id = $1 AND (engine_task_id IS NULL OR engine_task_id = $2)',
      [id, engineTaskId],
    );
    if (result.rowCount !== 1) { throw new Error('Task missing or already bound to a different remote task'); }
  }

  async rebindEngineTaskId(id: string, previousEngineTaskId: string, engineTaskId: string): Promise<void> {
    const result = await this.pool.query(
      'UPDATE agent_tasks SET engine_task_id = $3 WHERE id = $1 AND (engine_task_id = $2 OR engine_task_id = $3)',
      [id, previousEngineTaskId, engineTaskId],
    );
    if (result.rowCount !== 1) { throw new Error('Task missing or remote task identity changed'); }
  }

  async updateStatus(id: string, status: string, output?: unknown, error?: string): Promise<void> {
    if (status === 'completed' || status === 'failed' || status === 'cancelled') {
      await this.pool.query(
        `UPDATE agent_tasks SET status = $1, output = COALESCE($2, output), error = COALESCE($3, error), completed_at = COALESCE(completed_at, now())
         WHERE id = $4 AND status NOT IN ('completed', 'failed', 'cancelled')`,
        [status, output !== undefined ? sanitizeJsonForPg(output) : null, error ?? null, id],
      );
    } else {
      await this.pool.query(`UPDATE agent_tasks SET status = $1, completed_at = NULL WHERE id = $2
        AND status NOT IN ('completed', 'failed', 'cancelled')`, [status, id]);
    }
  }

  async get(id: string): Promise<AgentTask | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM agent_tasks WHERE id = $1 AND tenant_id = $2'
        : 'SELECT * FROM agent_tasks WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async listBySession(sessionId: string): Promise<AgentTask[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM agent_tasks WHERE session_id = $1 AND tenant_id = $2 ORDER BY created_at DESC'
        : 'SELECT * FROM agent_tasks WHERE session_id = $1 ORDER BY created_at DESC',
      this.tenantId ? [sessionId, this.tenantId] : [sessionId],
    );
    return rows.map(r => this.mapRow(r));
  }

  private mapRow(row: any): AgentTask {
    return {
      id: row.id, engineTaskId: row.engine_task_id, parentTaskId: row.parent_task_id, sessionId: row.session_id,
      agentType: row.agent_type, status: row.status,
      input: this.safeParse(row.input),
      output: this.safeParse(row.output),
      error: row.error,
      createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
      completedAt: row.completed_at?.toISOString?.() ?? row.completed_at ?? null,
      tenantId: (row.tenant_id as string) ?? 'default-user',
    };
  }

  /** Parse JSON if possible, otherwise return the raw value. */
  private safeParse(value: any): unknown {
    if (value === null || value === undefined) { return null; }
    if (typeof value !== 'string') { return value; }
    try {
      return JSON.parse(value);
    } catch {
      return value;
    }
  }
}
