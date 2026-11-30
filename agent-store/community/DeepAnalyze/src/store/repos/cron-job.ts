// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { randomUUID } from 'node:crypto';
import pg from 'pg';
import type { CronJobRepo, CronJob, NewCronJob } from './interfaces';
import { rlsQuery } from './rls-query';

// SEC-003 M2：构造函数可选 tenantId 开启租户读过滤（list/get/update/delete
// 追加 tenant_id 谓词）。getDueJobs/markCompleted/markFailed 不加——系统调度
// 器恒走无作用域实例扫全表。缺省 tenantId 时保持无作用域语义（系统/后台路径）。
// SEC-003 M3：list/get/update/delete 经 rlsQuery 在事务内设 app.current_org
// 收窄（042 RLS 第二道闸）；create 与调度路径（getDueJobs/markCompleted/
// markFailed）保持 pool.query —— GUC 默认 '*' 放行，none 模式零变化。
export class PgCronJobRepo implements CronJobRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  async create(job: NewCronJob): Promise<CronJob> {
    const id = randomUUID();
    const { rows } = await this.pool.query(
      `INSERT INTO cron_jobs (id, name, schedule, message, action, enabled, channel, chat_id, deliver_response, next_run, kb_id, agent_type, session_id, tenant_id) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14) RETURNING *`,
      [id, job.name, job.schedule, job.message ?? "", job.action ?? null, job.enabled ?? true, job.channel ?? null, job.chatId ?? null, job.deliverResponse ?? false, job.nextRun ?? null, job.kbId ?? null, job.agentType ?? null, job.sessionId ?? null, job.tenantId ?? 'default-user'],
    );
    return this.mapRow(rows[0]);
  }

  async get(id: string): Promise<CronJob | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM cron_jobs WHERE id = $1 AND tenant_id = $2'
        : 'SELECT * FROM cron_jobs WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return rows[0] ? this.mapRow(rows[0]) : undefined;
  }

  async list(): Promise<CronJob[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM cron_jobs WHERE tenant_id = $1 ORDER BY created_at DESC'
        : 'SELECT * FROM cron_jobs ORDER BY created_at DESC',
      this.tenantId ? [this.tenantId] : [],
    );
    return rows.map(r => this.mapRow(r));
  }

  async update(id: string, fields: Partial<CronJob>): Promise<void> {
    const sets: string[] = [];
    const vals: any[] = [];
    let i = 1;
    const allowedKeys: Record<string, string> = { name: 'name', schedule: 'schedule', message: 'message', action: 'action', enabled: 'enabled', channel: 'channel', chatId: 'chat_id', deliverResponse: 'deliver_response', kbId: 'kb_id', agentType: 'agent_type', tenantId: 'tenant_id' };
    for (const [camelKey, pgCol] of Object.entries(allowedKeys)) {
      if (fields[camelKey as keyof CronJob] !== undefined) { sets.push(`${pgCol} = $${i++}`); vals.push(fields[camelKey as keyof CronJob]); }
    }
    if (fields.nextRun !== undefined) { sets.push(`next_run = $${i++}`); vals.push(fields.nextRun); }
    sets.push(`updated_at = now()`);
    vals.push(id);
    // SEC-003 M2：租户作用域下跨租户行不匹配 → no-op
    const tenantPred = this.tenantId ? ` AND tenant_id = $${i + 1}` : '';
    if (this.tenantId) { vals.push(this.tenantId); }
    if (sets.length > 1) { await rlsQuery(this.pool, this.tenantId, `UPDATE cron_jobs SET ${sets.join(', ')} WHERE id = $${i}${tenantPred}`, vals); }
  }

  async delete(id: string): Promise<boolean> {
    const { rowCount } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'DELETE FROM cron_jobs WHERE id = $1 AND tenant_id = $2'
        : 'DELETE FROM cron_jobs WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    return (rowCount ?? 0) > 0;
  }

  // 系统调度路径（SEC-003 M2 明确不加租户谓词）：调度器持有无作用域实例扫全表。
  async getDueJobs(now: Date): Promise<CronJob[]> {
    const { rows } = await this.pool.query('SELECT * FROM cron_jobs WHERE enabled = true AND next_run <= $1', [now.toISOString()]);
    return rows.map(r => this.mapRow(r));
  }

  async markCompleted(id: string, nextRun: Date): Promise<void> {
    await this.pool.query(
      `UPDATE cron_jobs SET last_run = now(), last_status = 'success', last_error = NULL, run_count = run_count + 1, next_run = $2, updated_at = now() WHERE id = $1`,
      [id, nextRun.toISOString()],
    );
  }

  async markFailed(id: string, error: string, nextRun: Date): Promise<void> {
    await this.pool.query(
      `UPDATE cron_jobs SET last_run = now(), last_status = 'failed', last_error = $2, run_count = run_count + 1, error_count = error_count + 1, next_run = $3, updated_at = now() WHERE id = $1`,
      [id, error, nextRun.toISOString()],
    );
  }

  private mapRow(row: any): CronJob {
    return {
      id: row.id, name: row.name, schedule: row.schedule, message: row.message,
      action: row.action ?? null,
      enabled: row.enabled, channel: row.channel ?? null, chatId: row.chat_id ?? null,
      deliverResponse: row.deliver_response ?? false, lastRun: row.last_run?.toISOString?.() ?? row.last_run ?? null,
      nextRun: row.next_run?.toISOString?.() ?? row.next_run ?? null,
      lastStatus: row.last_status ?? null, lastError: row.last_error ?? null,
      runCount: row.run_count ?? 0, errorCount: row.error_count ?? 0,
      createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
      updatedAt: row.updated_at instanceof Date ? row.updated_at.toISOString() : String(row.updated_at),
      kbId: row.kb_id ?? null,
      agentType: row.agent_type ?? null,
      sessionId: row.session_id ?? null,
      tenantId: (row.tenant_id as string) ?? 'default-user',
    };
  }
}
