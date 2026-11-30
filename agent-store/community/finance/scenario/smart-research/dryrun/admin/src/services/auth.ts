import { request } from './request';
import type { Session, RoleItem } from '../types';

/**
 * admin 端认证服务（与 user 端同 localStorage key `fin-user-session`，同源共享 session）。
 * 登录调 POST /api/user/login，存含 token 的 Session。
 */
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

export type LoginResult =
  | { type: 'authenticated'; session: Session }
  | { type: 'selectRole'; roles: RoleItem[] };

/**
 * 登录（POST /api/user/login）。admin 用户后端直接签 token；非 admin 多岗用户返回 selectRoleRequired。
 * @returns authenticated（含 session）或 selectRole（多岗待选，admin 端交 user 端处理）。
 */
export async function login(username: string, password: string): Promise<LoginResult> {
  let resp;
  try {
    resp = await request.post('/api/user/login', { username, password });
  } catch (e: any) {
    const status = e?.response?.status;
    if (status === 401) throw new Error('用户名或密码错误');
    if (status === 404) throw new Error('用户不存在');
    // 403 原因多样（真正被禁用 / 未绑定岗位 / 无权选岗…），用后端 message 区分；
    // 拿不到 message 时不再笼统报"用户已禁用"，改为中性"登录被拒绝"。
    if (status === 403) throw new Error(e?.response?.data?.message || '登录被拒绝，请联系管理员');
    throw new Error(e?.response?.data?.message || '登录失败');
  }
  const data = resp.data;
  if (data.selectRoleRequired) {
    return { type: 'selectRole', roles: data.roles };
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

/** 登出：清 session，跳 user 端登录页（统一登录入口）。 */
export function logout() {
  clearSession();
  window.location.href = '/user/#/login';
}
