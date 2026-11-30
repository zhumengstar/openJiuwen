export type MockGet = (url: string) => Promise<{ data: unknown }>;
let handler: MockGet | null = null;
export function __setRequestGet(h: MockGet | null) { handler = h; }
export const request = {
  get: async <T = unknown>(url: string): Promise<{ data: T }> => {
    if (!handler) throw new Error('request.get: no mock handler set');
    return (await handler(url)) as { data: T };
  },
  // 闲时联想（2026-10-13）：hook 直用 axios 实例的 post（不走 mutate——纯增强语义要零 toast/
  // 零 console，mutate 的错误分支会弹 message.error）。测试经 __setRequestPost 注入。
  // config（第三参）不透传给 handler，落 lastPost.config 供断言（skipErrorToast 等纯增强标记锁）。
  post: async <T = unknown>(url: string, _body?: unknown, config?: unknown): Promise<{ data: T }> => {
    lastPost.config = config;
    if (!postHandler) throw new Error('request.post: no mock handler set');
    return (await postHandler(url, _body)) as { data: T };
  },
};
/** 最近一次 post 的 axios config（每次调用覆写；测试断言 skipErrorToast/timeout 用）。 */
export const lastPost: { config?: unknown } = {};
export type MockPost = (url: string, body?: unknown) => Promise<{ data: unknown }>;
let postHandler: MockPost | null = null;
export function __setRequestPost(h: MockPost | null) { postHandler = h; }
// getOrFallback 同样吃 handler（GraphRiskBand 组件测试用：useExplainability/useRatingResult 走此通道）；
// 未设 handler 或 handler 返回空 → 回落 fb（既有 citations-ui 用例的组件只走 request.get，不受影响）
export const getOrFallback = async <T,>(url: string, fb: T): Promise<T> => {
  if (!handler) return fb;
  const r = (await handler(url)) as { data?: T } | undefined;
  return (r && r.data !== undefined ? r.data : fb);
};
export const mutate = async <T,>(..._a: unknown[]): Promise<T | null> => null;
