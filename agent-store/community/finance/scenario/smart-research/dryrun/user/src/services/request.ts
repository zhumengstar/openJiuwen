import axios, { AxiosError } from 'axios';
import { message } from 'antd';
import { getSession, clearSession } from './auth';

// 模块增强：纯增强类请求的静默标记（axios config 自定义键）——携带者失败不弹全局 toast
declare module 'axios' {
  export interface AxiosRequestConfig {
    skipErrorToast?: boolean;
  }
}

/**
 * 统一 HTTP 客户端（与管理后台同构）。
 * vite.config.ts proxy: /api → __YOUR_BASE_URL__ (example.internal)
 * 生产同源部署在 static/user/，/api 直达 lead-agent。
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
    // 401 未认证/token 过期：清 session 跳登录页（不弹 toast，避免登录页 preflight 噪音）
    if (err.response?.status === 401) {
      clearSession();
      if (!location.hash.includes('/login')) location.hash = '#/login';
      return Promise.reject(new Error('UNAUTHORIZED'));
    }
    if (err.response?.status === 404) return Promise.reject(new Error('NOT_FOUND'));
    const msg = err.message || '网络异常';
    // skipErrorToast：纯增强请求（如闲时联想）自带静默语义，失败由调用方 catch 兜底，
    // 不弹全局 toast 打扰主流程（LLM 慢/挂时用户须零感知）
    if (msg !== 'NOT_FOUND' && err.config?.skipErrorToast !== true) message.error(`请求失败: ${msg}`);
    return Promise.reject(err);
  },
);

/** GET，404 或错误时返回 fallback。 */
export async function getOrFallback<T>(url: string, fallback: T): Promise<T> {
  try {
    const { data } = await request.get<T>(url);
    return data ?? fallback;
  } catch {
    return fallback;
  }
}

/** POST/PUT/DELETE，失败返回 null。 */
export async function mutate<T>(method: 'post' | 'put' | 'delete', url: string, body?: unknown): Promise<T | null> {
  try {
    const { data } = await request.request<T>({ method, url, data: body });
    return data;
  } catch (e: any) {
    const status = e?.response?.status;
    const detail = e?.response?.data?.message || e?.response?.data?.error || e?.message;
    console.error(`[mutate ${method.toUpperCase()} ${url}]`, status, detail, e?.response?.data);
    if (status && status !== 404) message.error(`操作失败（${status}）：${typeof detail === 'string' ? detail.slice(0, 80) : '请求异常'}`);
    return null;
  }
}
