import { request } from './request';
import type { Session, Role } from '../types';

const SESSION_KEY = 'fin-user-session';

/** 读取 localStorage session。 */
export function getSession(): Session | null {
  try {
    return JSON.parse(localStorage.getItem(SESSION_KEY) || 'null');
  } catch {
    return null;
  }
}

export function setSession(s: Session) {
  localStorage.setItem(SESSION_KEY, JSON.stringify(s));
}

export function clearSession() {
  localStorage.removeItem(SESSION_KEY);
}

/** 登录结果判别联合：已认证（含 session）或多岗位待选（无 token）。 */
export type LoginResult =
  | { type: 'authenticated'; session: Session }
  | { type: 'selectRole'; roleIds: string[]; roles: Role[] };

/**
 * 登录（POST /api/user/login）。可选 roleId：多岗位时第二步选定岗位重登。
 * @returns 判别联合：authenticated（含 session）或 selectRole（多岗位待选，前端弹选择）。
 * @throws Error（message 为用户可读文案）
 */
export async function login(username: string, password: string, roleId?: string): Promise<LoginResult> {
  let resp;
  try {
    resp = await request.post('/api/user/login', { username, password, roleId });
  } catch (e: any) {
    const status = e?.response?.status;
    if (status === 401) throw new Error('用户名或密码错误');
    if (status === 404) throw new Error('用户不存在');
    if (status === 403) throw new Error(e?.response?.data?.message || '登录被拒绝，请联系管理员');
    throw new Error(e?.response?.data?.message || '登录失败');
  }
  const data = resp.data;
  // 多岗位未选：后端返回 selectRoleRequired（无 token），前端弹岗位选择
  if (data.selectRoleRequired) {
    return { type: 'selectRole', roleIds: data.roleIds, roles: data.roles };
  }
  const session: Session = {
    id: data.id,
    username: data.username,
    roleId: data.roleId,
    roleIds: data.roleIds || [],
    role: data.role,
    token: data.token,
    ts: Date.now(),
  };
  setSession(session);
  return { type: 'authenticated', session };
}

/**
 * 切换活动岗位（免重登）。POST /api/user/switch-role，后端重签 JWT。
 * 保留现有 roleIds（切换不改变分配岗位），仅更新活动 roleId + token。
 * @returns 新 Session（已 setSession 到 localStorage）
 */
export async function switchRole(roleId: string): Promise<Session> {
  let resp;
  try {
    resp = await request.post('/api/user/switch-role', { roleId });
  } catch (e: any) {
    const status = e?.response?.status;
    if (status === 403) throw new Error('无权切换到该岗位');
    if (status === 401) throw new Error('登录已过期，请重新登录');
    throw new Error(e?.response?.data?.message || '切换岗位失败');
  }
  const data = resp.data;
  const cur = getSession();
  const session: Session = {
    id: cur?.id || '',
    username: cur?.username || '',
    roleIds: cur?.roleIds || [],
    roleId: data.roleId,
    role: data.role,
    token: data.token,
    ts: Date.now(),
  };
  setSession(session);
  return session;
}

export function logout() {
  clearSession();
  location.hash = '#/login';
}
