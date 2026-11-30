// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Modified by 钟河东 — 合入 923 版本上传大小限制

// =============================================================================
// DeepAnalyze - Upload size limits (SEC-003 M3 / SEC-007)
// =============================================================================
// 机制与策略分离：本模块只提供"MB env → 字节上限"的机制与缺省值；
// 具体数值是部署策略，全部来自 env（DA_UPLOAD_MAX_*_MB），不引入其他
// 魔法数。未设置任何 env（none 模式默认部署）时三键均取缺省：
//   文档 2048MB / 会话媒体 500MB / 转写音频 500MB（与网关 500m 原边界对齐，零收紧）。
// MB env 解析复用 skill-package 的 parseMbEnv（空串按未设置、显式 0
// 合法、非法/负数回缺省、floor 到整字节）。

import { parseMbEnv } from "./agent/skill-package.js";

export interface UploadLimits {
  maxDocFileBytes: number;      // DA_UPLOAD_MAX_DOC_MB，默认 2048
  maxMediaFileBytes: number;    // DA_UPLOAD_MAX_MEDIA_MB，默认 500
  maxTranscribeBytes: number;   // DA_UPLOAD_MAX_TRANSCRIBE_MB，默认 500
}

/** 三类上传端点的单文件硬上限（字节）。路由在读入 body 前据此 413。 */
export function getUploadLimits(): UploadLimits {
  return {
    maxDocFileBytes: parseMbEnv(process.env.DA_UPLOAD_MAX_DOC_MB, 2048),
    maxMediaFileBytes: parseMbEnv(process.env.DA_UPLOAD_MAX_MEDIA_MB, 500),
    maxTranscribeBytes: parseMbEnv(process.env.DA_UPLOAD_MAX_TRANSCRIBE_MB, 500),
  };
}
