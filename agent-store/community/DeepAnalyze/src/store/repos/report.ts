// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { randomUUID } from 'node:crypto';
import pg from 'pg';
import type { ReportRepo, Report, ReportReference, ReportWithReferences, CreateReportData } from './interfaces';
import { rlsQuery } from './rls-query';

// SEC-003 M2：构造函数可选 tenantId 开启租户读过滤
// （get/getByMessageId/list/listBySession 追加 tenant_id 谓词）。
// 写侧（create/delete）不动：report 表尚无 create 调用方，行由既有链路落
// default-user。缺省 tenantId 时保持无作用域语义（系统/后台路径）。
// SEC-003 M3：get/getByMessageId/list/listBySession 的 reports 主查询经
// rlsQuery 在事务内设 app.current_org 收窄（042 RLS 第二道闸）；
// report_references 子表查询保持 pool.query（非六租户表，按 report_id
// 取已通过租户校验的报告之子行）。create/delete 保持不动（系统路径）。
export class PgReportRepo implements ReportRepo {
  constructor(private pool: pg.Pool, private tenantId?: string) {}

  async create(data: CreateReportData): Promise<ReportWithReferences> {
    const id = randomUUID();
    const client = await this.pool.connect();
    try {
      await client.query('BEGIN');
      await client.query(
        `INSERT INTO reports (id, session_id, message_id, title, clean_content, raw_content, entities) VALUES ($1, $2, $3, $4, $5, $6, $7)`,
        [id, data.sessionId, data.messageId, data.title, data.cleanContent, data.rawContent, JSON.stringify(data.entities ?? [])],
      );
      const refs: ReportReference[] = [];
      if (data.references) {
        for (const ref of data.references) {
          const { rows } = await client.query(
            `INSERT INTO report_references (report_id, ref_index, doc_id, page_id, title, level, snippet, highlight) VALUES ($1, $2, $3, $4, $5, $6, $7, $8) RETURNING id`,
            [id, ref.refIndex, ref.docId, ref.pageId, ref.title, ref.level, ref.snippet, ref.highlight],
          );
          refs.push({ ...ref, id: rows[0].id, reportId: id });
        }
      }
      await client.query('COMMIT');
      const report = await this.get(id);
      return report!;
    } catch (e) {
      await client.query('ROLLBACK');
      throw e;
    } finally {
      client.release();
    }
  }

  async get(id: string): Promise<ReportWithReferences | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM reports WHERE id = $1 AND tenant_id = $2'
        : 'SELECT * FROM reports WHERE id = $1',
      this.tenantId ? [id, this.tenantId] : [id],
    );
    if (!rows[0]) { return undefined; }
    const report = this.mapReport(rows[0]);
    const { rows: refRows } = await this.pool.query(
      'SELECT * FROM report_references WHERE report_id = $1 ORDER BY ref_index', [id],
    );
    return { ...report, references: refRows.map(this.mapRef) };
  }

  async getByMessageId(messageId: string): Promise<ReportWithReferences | undefined> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM reports WHERE message_id = $1 AND tenant_id = $2'
        : 'SELECT * FROM reports WHERE message_id = $1',
      this.tenantId ? [messageId, this.tenantId] : [messageId],
    );
    if (!rows[0]) { return undefined; }
    return this.get(rows[0].id);
  }

  async list(limit: number = 20, offset: number = 0): Promise<Report[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM reports WHERE tenant_id = $3 ORDER BY created_at DESC LIMIT $1 OFFSET $2'
        : 'SELECT * FROM reports ORDER BY created_at DESC LIMIT $1 OFFSET $2',
      this.tenantId ? [limit, offset, this.tenantId] : [limit, offset],
    );
    return rows.map(r => this.mapReport(r));
  }

  async listBySession(sessionId: string): Promise<Report[]> {
    const { rows } = await rlsQuery(this.pool, this.tenantId,
      this.tenantId
        ? 'SELECT * FROM reports WHERE session_id = $1 AND tenant_id = $2 ORDER BY created_at DESC'
        : 'SELECT * FROM reports WHERE session_id = $1 ORDER BY created_at DESC',
      this.tenantId ? [sessionId, this.tenantId] : [sessionId],
    );
    return rows.map(r => this.mapReport(r));
  }

  async delete(id: string): Promise<boolean> {
    const { rowCount } = await this.pool.query('DELETE FROM reports WHERE id = $1', [id]);
    return (rowCount ?? 0) > 0;
  }

  private mapReport(row: any): Report {
    let entities: string[] = [];
    try {
      const parsed = typeof row.entities === 'string' ? JSON.parse(row.entities) : row.entities;
      entities = Array.isArray(parsed) ? parsed : [];
    } catch {}
    return {
      id: row.id, sessionId: row.session_id, messageId: row.message_id,
      title: row.title, cleanContent: row.clean_content, rawContent: row.raw_content,
      entities, createdAt: row.created_at instanceof Date ? row.created_at.toISOString() : String(row.created_at),
    };
  }

  private mapRef(row: any): ReportReference {
    return {
      id: row.id, reportId: row.report_id, refIndex: row.ref_index,
      docId: row.doc_id, pageId: row.page_id, title: row.title,
      level: row.level, snippet: row.snippet, highlight: row.highlight,
    };
  }
}
