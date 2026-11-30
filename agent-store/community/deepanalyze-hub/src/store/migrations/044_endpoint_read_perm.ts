// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Migration 044: endpoint:read 权限
 *
 * 新增 endpoint:read 权限并授予 super_admin / org_admin / user 三角色。
 * 后续 Task 7 的 GET /api/v1/endpoints 通过 requirePermission("endpoint:read") 鉴权。
 *
 * 参考：028_host_server_perm.ts 的 INSERT permissions + role_permissions 写法。
 * role id 约定见 005_rbac_tables.ts。
 */
import type { QueryResultRow } from "pg";

type QueryFn = <T extends QueryResultRow = QueryResultRow>(
  text: string,
  params?: unknown[],
) => Promise<import("pg").QueryResult<T>>;

export async function up(query: QueryFn): Promise<void> {
  await query(
    `INSERT INTO permissions (id, code, resource, action, type, description)
     VALUES ('perm_endpoint_read', 'endpoint:read', 'endpoint', 'read', 'system',
             '查询端点目录')
     ON CONFLICT (id) DO NOTHING`,
  );

  // 授给 3 个角色（role id 约定见 005_rbac_tables.ts）
  for (const roleId of ["role_super_admin", "role_org_admin", "role_user"]) {
    await query(
      `INSERT INTO role_permissions (role_id, permission_id)
       SELECT $1, p.id FROM permissions p WHERE p.code = 'endpoint:read'
       ON CONFLICT (role_id, permission_id) DO NOTHING`,
      [roleId],
    );
  }
}

export async function down(query: QueryFn): Promise<void> {
  await query(
    `DELETE FROM role_permissions WHERE permission_id = 'perm_endpoint_read'`,
  );
  await query(
    `DELETE FROM permissions WHERE id = 'perm_endpoint_read'`,
  );
}
