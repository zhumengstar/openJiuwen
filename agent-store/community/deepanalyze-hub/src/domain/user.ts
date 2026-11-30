// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// =============================================================================
// DeepAnalyze Hub - User Domain
// =============================================================================
// 用户 CRUD + bcrypt 密码 + 权限展开。
// =============================================================================

import bcrypt from "bcryptjs";
import { query } from "../store/pg.js";

export interface UserRecord {
  id: string;
  username: string;
  email: string | null;
  display_name: string | null;
  password_hash: string | null;
  role: string;
  auth_source: string;
  is_super_admin: boolean;
  is_org_admin: boolean;
  organization_id: string | null;
  assigned_worker_id: string | null;
  status: string;
  last_login_at: Date | null;
  created_at: Date;
  updated_at: Date;
}

const BCRYPT_ROUNDS = 10;

export async function hashPassword(plain: string): Promise<string> {
  return bcrypt.hash(plain, BCRYPT_ROUNDS);
}

export async function verifyPassword(
  plain: string,
  hash: string,
): Promise<boolean> {
  return bcrypt.compare(plain, hash);
}

/** 创建用户 */
export async function createUser(params: {
  username: string;
  email?: string;
  display_name?: string;
  password: string;
  organization_id?: string;
  is_org_admin?: boolean;
}): Promise<UserRecord> {
  const {
    username,
    email,
    display_name,
    password,
    organization_id,
    is_org_admin = false,
  } = params;

  const existing = await query(`SELECT id FROM users WHERE username = $1`, [
    username,
  ]);
  if (existing.rows.length > 0) {
    throw new Error(`Username '${username}' already exists`);
  }

  const id = `usr_${crypto.randomUUID().replace(/-/g, "")}`;
  const passwordHash = await hashPassword(password);

  const result = await query<UserRecord>(
    `INSERT INTO users (id, username, email, display_name, password_hash, auth_source, organization_id, is_org_admin)
     VALUES ($1, $2, $3, $4, $5, 'local', $6, $7)
     RETURNING *`,
    [
      id,
      username,
      email ?? null,
      display_name ?? null,
      passwordHash,
      organization_id ?? null,
      is_org_admin,
    ],
  );

  // 默认赋予 user 角色（仅当角色存在时；seed 数据可能使用 UUID 而非 'role_user'）
  await query(
    `INSERT INTO user_roles (user_id, role_id)
     SELECT $1, id FROM roles WHERE id = 'role_user' OR name = 'user'
     ON CONFLICT DO NOTHING`,
    [id],
  );

  if (is_org_admin) {
    await query(
      `INSERT INTO user_roles (user_id, role_id)
       SELECT $1, id FROM roles WHERE id = 'role_org_admin' OR name = 'org_admin'
       ON CONFLICT DO NOTHING`,
      [id],
    );
  }

  return result.rows[0];
}

/** 按用户名查找（用于登录） */
export async function getUserByUsername(
  username: string,
): Promise<UserRecord | null> {
  const rows = await query<UserRecord>(
    `SELECT * FROM users WHERE username = $1 AND status = 'active'`,
    [username],
  );
  return rows.rows[0] ?? null;
}

/** 按 ID 查找 */
export async function getUserById(id: string): Promise<UserRecord | null> {
  const rows = await query<UserRecord>(`SELECT * FROM users WHERE id = $1`, [
    id,
  ]);
  return rows.rows[0] ?? null;
}

/** 获取用户的角色 ID 列表 */
export async function getUserRoleIds(userId: string): Promise<string[]> {
  const rows = await query<{ role_id: string }>(
    `SELECT role_id FROM user_roles WHERE user_id = $1`,
    [userId],
  );
  return rows.rows.map((r) => r.role_id);
}

/** 获取用户的权限码列表（展开角色 → 权限） */
export async function getUserPermissions(
  userId: string,
): Promise<string[]> {
  const rows = await query<{ code: string }>(
    `SELECT DISTINCT p.code
     FROM user_roles ur
     JOIN role_permissions rp ON rp.role_id = ur.role_id
     JOIN permissions p ON p.id = rp.permission_id
     WHERE ur.user_id = $1`,
    [userId],
  );
  return rows.rows.map((r) => r.code);
}

/** 列出组织内用户 */
export async function listUsersByOrg(
  orgId: string,
): Promise<UserRecord[]> {
  const rows = await query<UserRecord>(
    `SELECT * FROM users WHERE organization_id = $1 ORDER BY created_at DESC`,
    [orgId],
  );
  return rows.rows;
}

/** 列出所有用户 */
export async function listAllUsers(
  limit = 100,
  offset = 0,
): Promise<UserRecord[]> {
  const rows = await query<UserRecord>(
    `SELECT * FROM users ORDER BY created_at DESC LIMIT $1 OFFSET $2`,
    [limit, offset],
  );
  return rows.rows;
}

/** 更新用户 */
export async function updateUser(
  id: string,
  updates: {
    email?: string;
    display_name?: string;
    organization_id?: string | null;
    is_org_admin?: boolean;
    status?: string;
    password?: string;
  },
): Promise<UserRecord | null> {
  const sets: string[] = [];
  const values: unknown[] = [];
  let idx = 1;

  if (updates.email !== undefined) {
    sets.push(`email = $${idx++}`);
    values.push(updates.email);
  }
  if (updates.display_name !== undefined) {
    sets.push(`display_name = $${idx++}`);
    values.push(updates.display_name);
  }
  if (updates.organization_id !== undefined) {
    sets.push(`organization_id = $${idx++}`);
    values.push(updates.organization_id);
  }
  if (updates.is_org_admin !== undefined) {
    sets.push(`is_org_admin = $${idx++}`);
    values.push(updates.is_org_admin);
  }
  if (updates.status !== undefined) {
    sets.push(`status = $${idx++}`);
    values.push(updates.status);
  }
  if (updates.password !== undefined) {
    const hash = await hashPassword(updates.password);
    sets.push(`password_hash = $${idx++}`);
    values.push(hash);
  }

  if (sets.length === 0) return getUserById(id);

  sets.push(`updated_at = NOW()`);
  values.push(id);
  const result = await query<UserRecord>(
    `UPDATE users SET ${sets.join(", ")} WHERE id = $${idx} RETURNING *`,
    values,
  );
  return result.rows[0] ?? null;
}

/** Soft-delete user (set status='deleted'). System users (admin/system) cannot be deleted. */
export async function deleteUser(id: string): Promise<{ success: boolean; error?: string }> {
  const user = await getUserById(id);
  if (!user) return { success: false, error: 'user not found' };
  if (user.username === 'admin' || user.username === 'system') {
    return { success: false, error: 'cannot delete system users' };
  }
  await query(`UPDATE users SET status = 'deleted', updated_at = NOW() WHERE id = $1`, [id]);
  return { success: true };
}

/**
 * Set user status to 'suspended' (disabled). The user can no longer log in
 * but their data is preserved. Protects admin/system users from self-lockout.
 */
export async function disableUser(id: string): Promise<{ success: boolean; error?: string }> {
  const user = await getUserById(id);
  if (!user) return { success: false, error: 'user not found' };
  if (user.username === 'admin' || user.username === 'system') {
    return { success: false, error: 'cannot disable system users' };
  }
  if (user.is_super_admin) {
    // Refuse to disable if this is the last super admin
    const { rows } = await query<{ count: string }>(
      `SELECT COUNT(*) as count FROM users WHERE is_super_admin = true AND status = 'active'`,
    );
    if (parseInt(rows[0]?.count ?? '0', 10) <= 1) {
      return { success: false, error: 'cannot disable the last active super admin' };
    }
  }
  await query(`UPDATE users SET status = 'suspended', updated_at = NOW() WHERE id = $1`, [id]);
  return { success: true };
}

/** Re-enable a previously disabled/suspended user. */
export async function enableUser(id: string): Promise<{ success: boolean; error?: string }> {
  const user = await getUserById(id);
  if (!user) return { success: false, error: 'user not found' };
  await query(`UPDATE users SET status = 'active', updated_at = NOW() WHERE id = $1`, [id]);
  return { success: true };
}

/**
 * Physically delete a user and cascade-clean related rows (sessions, skills,
 * configs). Protects system users and the last active super admin.
 *
 * Unlike soft-delete (status='deleted'), this permanently removes the row
 * and all associated data. Use with caution.
 */
export async function physicallyDeleteUser(id: string): Promise<{ success: boolean; error?: string }> {
  const user = await getUserById(id);
  if (!user) return { success: false, error: 'user not found' };
  if (user.username === 'admin' || user.username === 'system') {
    return { success: false, error: 'cannot delete system users' };
  }
  if (user.is_super_admin) {
    const { rows } = await query<{ count: string }>(
      `SELECT COUNT(*) as count FROM users WHERE is_super_admin = true AND status = 'active'`,
    );
    if (parseInt(rows[0]?.count ?? '0', 10) <= 1) {
      return { success: false, error: 'cannot delete the last active super admin' };
    }
  }

  // Cascade cleanup: remove all user-related rows before deleting the user.
  // Use individual try/catch blocks so a missing table doesn't block deletion.
  const cleanupTables = [
    { table: 'user_sessions', col: 'user_id' },
    { table: 'skill_packages', col: 'author_id' },
    { table: 'skill_subscriptions', col: 'subscriber_id' },
    { table: 'skill_approval_votes', col: 'voter_id' },
    { table: 'skill_usage', col: 'user_id' },
    { table: 'config_template_history', col: 'updated_by' },
    { table: 'audit_log', col: 'actor_id' },
    { table: 'refresh_tokens', col: 'user_id' },
  ];
  for (const { table, col } of cleanupTables) {
    try {
      await query(`DELETE FROM ${table} WHERE ${col} = $1`, [id]);
    } catch {
      // Table may not exist in all deployments; ignore.
    }
  }
  // user_roles + user_scopes use composite keys / specific shapes
  try { await query(`DELETE FROM user_roles WHERE user_id = $1`, [id]); } catch {}
  try { await query(`DELETE FROM user_scopes WHERE user_id = $1`, [id]); } catch {}

  // Finally, remove the user row itself
  await query(`DELETE FROM users WHERE id = $1`, [id]);
  return { success: true };
}

/** 更新最后登录时间 */
export async function touchLogin(userId: string): Promise<void> {
  await query(`UPDATE users SET last_login_at = NOW() WHERE id = $1`, [
    userId,
  ]);
}

// =============================================================================
// Deploy Search — for DeployWorkerModal user picker
// =============================================================================

export interface UserWithOrg {
  id: string;
  display_name: string | null;
  username: string;
  org_id: string | null;
  org_path: string | null;
}

/**
 * 按 username / display_name / email ILIKE 模糊搜索用户。
 * scope = 'all' 时无过滤（super_admin 用），scope = 'subtree:<orgPath>' 时
 * 只返回 org path 前缀匹配该 org 的用户（org_admin 子树范围）。
 *
 * JOIN organizations 带 org_path，供前端显示用户所属 org 路径。
 * LIMIT 20 避免超大结果集。
 */
export async function searchUsersForDeploy(
  queryString: string,
  scope: { kind: "all" } | { kind: "subtree"; orgPath: string },
  limit = 20,
): Promise<UserWithOrg[]> {
  const pattern = `%${queryString}%`;
  if (scope.kind === "all") {
    const r = await query<UserWithOrg>(
      `SELECT u.id, u.display_name, u.username, u.organization_id AS org_id, o.path AS org_path
       FROM users u LEFT JOIN organizations o ON u.organization_id = o.id
       WHERE (u.username ILIKE $1 OR u.display_name ILIKE $1 OR u.email ILIKE $1)
         AND u.status = 'active'
       ORDER BY u.display_name NULLS LAST
       LIMIT $2`,
      [pattern, limit],
    );
    return r.rows;
  }
  // subtree 模式 — INNER JOIN 保证 org_path 非空
  const r = await query<UserWithOrg>(
    `SELECT u.id, u.display_name, u.username, u.organization_id AS org_id, o.path AS org_path
     FROM users u JOIN organizations o ON u.organization_id = o.id
     WHERE (u.username ILIKE $1 OR u.display_name ILIKE $1 OR u.email ILIKE $1)
       AND u.status = 'active'
       AND (o.path = $2 OR o.path LIKE $2 || '/%')
     ORDER BY u.display_name NULLS LAST
     LIMIT $3`,
    [pattern, scope.orgPath, limit],
  );
  return r.rows;
}
