// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Modified by 钟河东 — 合入 923 按租户上传配额策略支撑（保留上游 Apache-2.0 版权声明）

// =============================================================================
// DeepAnalyze - Upload Quota Policy (SEC-003 M3 / SEC-007)
// =============================================================================
// 按租户 / 按类型上传配额机制。机制与策略分离：本模块只提供机制
// （读取/解析/分桶），具体配额数值是部署策略，由 admin 经
// PUT /api/settings/upload-policy 下发，生产代码不含任何具体配额数。
//
// 默认（策略未配置）= 引入本模块前的行为，零变化：
//   - docTotalMbPerTenant 0 → 租户文档总量不限
//   - byTypeMb 空 → 单文件类型帽不限
//   - perTenantOverrideMb 空 → 无租户覆盖
// 配置损坏回退默认与「未配置策略」同语义（配额是 opt-in 加固，
// 损坏配置不应瘫痪上传能力）；负数/非法数值一律收敛为 0（不限）。
//
// TTL 缓存/解析模式同 Task 1 的 subprocess-policy（30s TTL +
// 动态 getRepos import + parse-on-read）。

/** 上传文件分桶（byTypeMb 的键空间）。 */
export type UploadBucket = "image" | "video" | "audio" | "document" | "other";

export interface UploadQuotaPolicy {
  docTotalMbPerTenant: number;                     // 0 = 不限（默认）
  byTypeMb: Partial<Record<UploadBucket, number>>; // 单文件按类型帽，0/缺 = 不限
  perTenantOverrideMb: Record<string, number>;     // tenantId → 覆盖总量
}

export const DEFAULT_UPLOAD_QUOTA_POLICY: UploadQuotaPolicy = {
  docTotalMbPerTenant: 0,
  byTypeMb: {},
  perTenantOverrideMb: {},
};

const POLICY_KEY = "upload_policy";
const POLICY_CACHE_TTL_MS = 30_000;
let cache: { policy: UploadQuotaPolicy; at: number } | null = null;

/** 深拷贝回退值 — 调用方对返回值的修改不得污染 DEFAULT。 */
function defaultPolicy(): UploadQuotaPolicy {
  return {
    docTotalMbPerTenant: 0,
    byTypeMb: {},
    perTenantOverrideMb: {},
  };
}

/** 数值净化：非有限数 / 负数 / 0 → 0（0 = 不限）。 */
function sanitizeMb(v: unknown): number {
  return typeof v === "number" && Number.isFinite(v) && v > 0 ? v : 0;
}

// ---------------------------------------------------------------------------
// 分桶：knowledge.ts detectFileType（:44-107）的实际返回值全集。
// detectFileType 返回短扩展名（"pdf"/"md"/"yaml"…，非 MIME），未命中
// typeMap 时原样返回扩展名。四组集合即 typeMap 的全部映射值；
// 其余一切（未知扩展名、无点文件名回退）→ "other"。
// ---------------------------------------------------------------------------

const IMAGE_TYPES = new Set([
  // detectFileType: png jpg jpeg gif bmp tiff tif webp svg
  "png", "jpg", "jpeg", "gif", "bmp", "tiff", "tif", "webp", "svg",
]);
const VIDEO_TYPES = new Set([
  // detectFileType: mp4 avi mov mkv webm
  "mp4", "avi", "mov", "mkv", "webm",
]);
const AUDIO_TYPES = new Set([
  // detectFileType: mp3 wav m4a flac ogg aac
  "mp3", "wav", "m4a", "flac", "ogg", "aac",
]);
const DOCUMENT_TYPES = new Set([
  // detectFileType: pdf docx doc xlsx xls xlsm pptx ppt txt md csv json
  //                html htm xml yaml toml ini rtf odt epub
  "pdf", "docx", "doc", "xlsx", "xls", "xlsm", "pptx", "ppt",
  "txt", "md", "csv", "json",
  "html", "htm", "xml", "yaml", "toml", "ini",
  "rtf", "odt", "epub",
]);

const UPLOAD_BUCKETS: readonly UploadBucket[] = [
  "image", "video", "audio", "document", "other",
];

/** 文件类型（detectFileType 输出）→ 五桶。未知类型一律 "other"。 */
export function bucketOf(fileType: string): UploadBucket {
  if (IMAGE_TYPES.has(fileType)) return "image";
  if (VIDEO_TYPES.has(fileType)) return "video";
  if (AUDIO_TYPES.has(fileType)) return "audio";
  if (DOCUMENT_TYPES.has(fileType)) return "document";
  return "other";
}

/**
 * 解析 settings 中存储的策略 JSON（逐字段 shape 校验，未知字段/未知键忽略）。
 * null / 非法 JSON / 非对象 → 整体返回 DEFAULT（深拷贝）；
 * 数值负数 / 类型错 → 收敛为 0（不限）。
 */
export function parseUploadQuotaPolicy(raw: string | null): UploadQuotaPolicy {
  let parsed: unknown;
  try {
    parsed = JSON.parse(raw ?? "null");
  } catch {
    return defaultPolicy();
  }
  if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) {
    return defaultPolicy();
  }
  const obj = parsed as Record<string, unknown>;

  const docTotalMbPerTenant = sanitizeMb(obj.docTotalMbPerTenant);

  const byTypeMb: Partial<Record<UploadBucket, number>> = {};
  if (isPlainObject(obj.byTypeMb)) {
    for (const k of UPLOAD_BUCKETS) {
      const mb = sanitizeMb((obj.byTypeMb as Record<string, unknown>)[k]);
      if (mb > 0) byTypeMb[k] = mb;
    }
  }

  const perTenantOverrideMb: Record<string, number> = {};
  if (isPlainObject(obj.perTenantOverrideMb)) {
    for (const [tenantId, v] of Object.entries(obj.perTenantOverrideMb)) {
      const mb = sanitizeMb(v);
      if (mb > 0) perTenantOverrideMb[tenantId] = mb;
    }
  }

  return { docTotalMbPerTenant, byTypeMb, perTenantOverrideMb };
}

/** 读取当前策略（settings key "upload_policy"，30s TTL 缓存）。 */
export async function getUploadQuotaPolicy(): Promise<UploadQuotaPolicy> {
  if (cache && Date.now() - cache.at < POLICY_CACHE_TTL_MS) return cache.policy;
  const { getRepos } = await import("../store/repos/index.js");
  const repos = await getRepos();
  const policy = parseUploadQuotaPolicy(await repos.settings.get(POLICY_KEY));
  cache = { policy, at: Date.now() };
  return policy;
}

/** 失效缓存：PUT 成功后调用 + 测试隔离用。 */
export function invalidateUploadQuotaCache(): void {
  cache = null;
}

function isPlainObject(v: unknown): v is Record<string, unknown> {
  return typeof v === "object" && v !== null && !Array.isArray(v);
}
