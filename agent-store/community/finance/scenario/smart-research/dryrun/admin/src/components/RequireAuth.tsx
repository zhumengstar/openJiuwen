import { type ReactNode } from 'react';
import { getSession } from '../services/auth';

/**
 * admin 路由守卫。未登录不再跳 admin 自带登录页（已废弃），
 * 而是整页跳转到 user 端登录页（统一登录入口）：/user/#/login。
 * user 端登录后 admin 角色会跳回管理后台根 /。
 */
export default function RequireAuth({ children }: { children: ReactNode }) {
  const session = getSession();
  if (!session) {
    // 跨 SPA 跳转：admin(BrowserRouter) → user(HashRouter)
    window.location.href = '/user/#/login';
    return null;
  }
  // 非管理员不应进管理后台 → 跳 user 端
  if (session.roleId !== 'admin' && !(session.roleIds || []).includes('admin')) {
    window.location.href = '/user/';
    return null;
  }
  return <>{children}</>;
}
