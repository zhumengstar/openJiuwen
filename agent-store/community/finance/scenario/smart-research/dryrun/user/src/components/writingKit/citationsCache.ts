import type { BackendSource } from '@/components/trace/backendSources';

/**
 * writingKit 溯源取数的缓存/状态纯逻辑层(与 React/axios 解耦,node 单测面)。
 *
 * 2026-09-23 根治:池拉取失败被静默缓存——原 getOrFallback 吞异常回落空池 +
 * hook 把失败的空结果 respCache.set 缓存 8s → 渲染期内 matchInline pool 空 →
 * 全部来源注记原样裸显。修复语义:**失败结果不进缓存**(后续渲染/重挂自动重拉),
 * 成功与否由调用方用 status 呈现(池空/失败 → 占位角标「点不开的溯源」)。
 */

export interface CitationsResp {
  traceabilityKeys?: string[];
  sources?: BackendSource[];
}

export type CitationStatus = 'loading' | 'ready' | 'empty' | 'failed';

export interface FetchResult {
  ok: boolean;
  data?: CitationsResp;
}

/** 兜底空响应(后端缺字段/成功但 0 条时的统一回落值) */
export const DEFAULT_EMPTY: CitationsResp = { traceabilityKeys: [], sources: [] };

/** 请求收敛 TTL:8s 内同 URL 复用响应,生成期间超时自动重拉 */
export const CACHE_TTL = 8000;
/** failed 自动重试上限(组件内轻量定时器,无 UI) */
export const MAX_FETCH_RETRIES = 3;
/** 重试间隔 */
export const RETRY_INTERVAL = 5000;

/** 模块级 TTL 缓存(url → 响应 + 落点时间);仅存**成功**结果 */
const respCache = new Map<string, { at: number; data: CitationsResp }>();

/** 读缓存:TTL 内命中返回数据,过期/缺失返回 null */
export function cachedGet(url: string): CitationsResp | null {
  const c = respCache.get(url);
  if (!c) return null;
  if (Date.now() - c.at >= CACHE_TTL) {
    respCache.delete(url);
    return null;
  }
  return c.data;
}

/** 写缓存(成功结果专用) */
export function cachedSet(url: string, data: CitationsResp): void {
  respCache.set(url, { at: Date.now(), data });
}

/**
 * 成功才写缓存(核心语义)。失败结果绝不 respCache.set——否则渲染期内
 * 空池被缓存,后续重挂也拿不到真数据,注记只能一直裸显。
 * @returns true=已入缓存(调用方应 apply 数据并切 ready/empty);false=失败(调用方走 failed 分支)
 */
export function cacheIfSucceeded(url: string, result: FetchResult): boolean {
  if (!result.ok) return false;
  cachedSet(url, result.data ?? DEFAULT_EMPTY);
  return true;
}

/** 由拉取结果推导渲染状态:成功且 sources 非空 → ready(真角标);
 *  成功 0 条 → empty;失败 → failed。 */
export function statusOf(result: FetchResult): CitationStatus {
  if (!result.ok) return 'failed';
  const sources = Array.isArray(result.data?.sources) ? result.data!.sources! : [];
  return sources.length > 0 ? 'ready' : 'empty';
}
