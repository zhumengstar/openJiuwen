// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import pg from 'pg';

// SEC-003 M3：RLS 租户收窄查询包装（042 policy 的应用侧入口）。
// - tenantId 空 → 直接 pool.query：系统/后台路径（cron 调度、播种、migration、
//   裸 SQL），连接默认 GUC '*'（pg.ts connect 钩子）→ policy 放行，none 模式
//   行为零变化。
// - tenantId 非空 → 借单条连接：BEGIN → set_config('app.current_org', $1, true)
//   （事务级，COMMIT/ROLLBACK 后还原会话默认 '*'）→ 业务 SQL → COMMIT；
//   异常 ROLLBACK（ROLLBACK 自身失败吞掉，原样抛业务错误）；finally 释放连接。

export async function rlsQuery<T extends pg.QueryResultRow = pg.QueryResultRow>(
  pool: pg.Pool,
  tenantId: string | null | undefined,
  sql: string,
  params?: unknown[],
): Promise<pg.QueryResult<T>> {
  if (!tenantId) {
    return pool.query(sql, params);
  }
  const client = await pool.connect();
  try {
    await client.query('BEGIN');
    await client.query("SELECT set_config('app.current_org', $1, true)", [tenantId]);
    const result = await client.query(sql, params);
    await client.query('COMMIT');
    return result;
  } catch (err) {
    try {
      await client.query('ROLLBACK');
    } catch { /* ROLLBACK 失败吞掉：连接即将归还池，由池/服务端自行复位 */ }
    throw err;
  } finally {
    client.release();
  }
}
