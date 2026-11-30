import axios, { AxiosError } from 'axios';
import { message } from 'antd';
import { getSession, clearSession } from './auth';

/**
 * 统一 HTTP 客户端。
 * vite.config.ts proxy: /api /registry /admin → http://localhost:8080 (lead-agent)
 *
 * 后端管理 API（/api/skills, /admin/* 等）部分尚未实现，404 时由 service 层 mock 兜底。
 */
export const request = axios.create({ timeout: 15000 });

// 请求拦截器：注入 Authorization: Bearer <token>（统一登录 JWT 凭证）
request.interceptors.request.use((config) => {
  const s = getSession();
  if (s?.token) config.headers.Authorization = `Bearer ${s.token}`;
  return config;
});

request.interceptors.response.use(
  (resp) => resp,
  (err: AxiosError) => {
    // 401 未认证/token 过期：清 session 跳登录页（不弹 toast，避免登录页噪音）
    if (err.response?.status === 401) {
      clearSession();
      if (!location.pathname.startsWith('/login')) window.location.href = '/login';
      return Promise.reject(new Error('UNAUTHORIZED'));
    }
    if (err.response?.status === 404) return Promise.reject(new Error('NOT_FOUND'));
    const msg = err.message || '网络异常';
    if (msg !== 'NOT_FOUND') message.error(`请求失败: ${msg}`);
    return Promise.reject(err);
  },
);

/** GET，404 时返回 fallback（后端管理 API 未实现时用 mock）。 */
export async function getOrFallback<T>(url: string, fallback: T): Promise<T> {
  try {
    const { data } = await request.get<T>(url);
    return data ?? fallback;
  } catch {
    return fallback;
  }
}

/** POST/PUT/DELETE，失败时返回 null（调用方处理），错误细节打到 console + message。 */
export async function mutate<T>(method: 'post' | 'put' | 'delete', url: string, body?: unknown): Promise<T | null> {
  try {
    const { data } = await request.request<T>({ method, url, data: body });
    return data;
  } catch (e: any) {
    const status = e?.response?.status;
    const detail = e?.response?.data?.message || e?.response?.data?.error || e?.message;
    console.error(`[mutate ${method.toUpperCase()} ${url}]`, status, detail, e?.response?.data);
    if (status && status !== 404) message.error(`保存失败（${status}）：${typeof detail === 'string' ? detail.slice(0, 80) : '请求异常'}`);
    return null;
  }
}
