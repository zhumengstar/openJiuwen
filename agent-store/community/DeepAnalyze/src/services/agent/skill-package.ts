// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 合入 923 技能多文件包围栏与目录归类支撑（保留上游 Apache-2.0 版权声明）

// =============================================================================
// DeepAnalyze - Skill Package Helpers (Skill packages M1, #365b)
// =============================================================================
// 技能多文件包（scripts/ assets/ references/）的纯函数工具集。
// 全部函数不 import config（dataDir 由调用方传入），便于单测。
// 围栏语义（同 #375 containment）：条目名拒绝绝对路径 / ".." 段 / 反斜杠
// / NUL；resolve 后必须落在包根内。机制非策略：buildPackageNote 只陈述
// 事实（文件在哪、多少、脚本可执行），不规定用哪个工具读、何时执行。
// =============================================================================

import { existsSync, readdirSync, realpathSync, statSync } from "node:fs";
import { extname, join, relative, resolve, sep } from "node:path";

/** 归入 scripts/ 且标记 executable 的扩展名 */
export const SCRIPT_EXTENSIONS = new Set([
  ".py", ".sh", ".js", ".mjs", ".cjs", ".ts", ".rb", ".pl", ".lua", ".bat",
]);

// Skill packages M3（Task 3）：归类规则前后端统一 —— .md/.markdown/.txt 一律
// references/（此前 .txt 落 assets/，与前端 classifyFile 不一致）。
export function classifyTarget(fileName: string): "scripts" | "references" | "assets" {
  const ext = extname(fileName).toLowerCase();
  if (ext === ".md" || ext === ".markdown" || ext === ".txt") return "references";
  if (SCRIPT_EXTENSIONS.has(ext)) return "scripts";
  return "assets";
}

export function isExecutableFile(fileName: string): boolean {
  return SCRIPT_EXTENSIONS.has(extname(fileName).toLowerCase());
}

/**
 * 净化上传条目名：返回正斜杠相对路径；非法（绝对路径 / ".." / 反斜杠
 * 分隔 / NUL / 空）返回 null。
 */
export function sanitizeEntryName(name: string): string | null {
  // 反斜杠一律拒绝（Windows 分隔符歧义）；正斜杠子目录（sub/dir/x.md）合法
  if (!name || name.includes("\0") || name.includes("\\")) return null;
  if (name.startsWith("/") || /^[A-Za-z]:/.test(name)) return null;
  const segments = name.split("/").map((s) => s.trim()).filter((s) => s.length > 0);
  if (segments.length === 0) return null;
  for (const seg of segments) {
    if (seg === "." || seg === "..") return null;
  }
  return segments.join("/");
}

/**
 * realpath 包含校验（Skill packages M3，PR #398 硬性跟进）：target 与 root 都
 * realpath 化（解析全部符号链接）后判断 target === root 或在 root+sep 之下。
 * root 不存在抛错（调用方已确保存在）；target 不存在抛错（调用方按 404 处理）。
 * lexical resolve 围栏挡不住「中间目录是指向包外的符号链接」—— realpath 在此现形。
 */
export function realPathContained(rootLexical: string, target: string): boolean {
  const realRoot = realpathSync(rootLexical);
  const realTarget = realpathSync(target);
  return realTarget === realRoot || realTarget.startsWith(realRoot + sep);
}

export interface PackageFileInfo {
  /** packageDir 相对路径（正斜杠分隔） */
  path: string;
  size: number;
  executable: boolean;
}

/** 单包文件数硬上限（walk 截断阈值；路由据此做上传前计数校验，导出供路由/测试引用）。 */
export const WALK_LIMIT = 500;

/** 递归列包内文件；超过 WALK_LIMIT 条停止并置 truncated（防恶意超深目录撑爆响应）。 */
export function walkPackageFiles(
  dataDir: string,
  packageDir: string,
): { files: PackageFileInfo[]; truncated: boolean } {
  const root = resolve(join(dataDir, packageDir));
  const files: PackageFileInfo[] = [];
  let truncated = false;
  const visit = (dir: string) => {
    if (files.length >= WALK_LIMIT) {
      truncated = true;
      return;
    }
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const e of entries) {
      if (files.length >= WALK_LIMIT) {
        truncated = true;
        return;
      }
      const full = join(dir, e.name);
      if (e.isDirectory()) visit(full);
      else if (e.isFile()) {
        files.push({
          path: relative(root, full).split(sep).join("/"),
          size: statSync(full).size,
          executable: isExecutableFile(e.name),
        });
      }
    }
  };
  if (existsSync(root)) visit(root);
  return { files, truncated };
}

export function sumPackageBytes(dataDir: string, packageDir: string): number {
  return walkPackageFiles(dataDir, packageDir).files.reduce((n, f) => n + f.size, 0);
}

/** MB 值 env 解析为字节上限（SEC-003 M3 Task 5 起供 upload-limits 复用）。 */
export function parseMbEnv(raw: string | undefined, fallbackMb: number): number {
  // 空串按未设置处理（回缺省）：Number("") === 0 会把 "DA_SKILL_PKG_MAX_*_MB=" 解析成 0 字节上限
  const n = raw !== undefined && raw !== "" ? Number(raw) : NaN;
  const mb = Number.isFinite(n) && n >= 0 ? n : fallbackMb;
  return Math.floor(mb * 1024 * 1024);
}

/** 单文件 / 包总量上限（字节）。env 缺省 10MB / 50MB；显式 0 合法（=0 字节）。 */
export function getPackageLimits(): { maxFileBytes: number; maxTotalBytes: number } {
  return {
    maxFileBytes: parseMbEnv(process.env.DA_SKILL_PKG_MAX_FILE_MB, 10),
    maxTotalBytes: parseMbEnv(process.env.DA_SKILL_PKG_MAX_TOTAL_MB, 50),
  };
}

/** 注入到技能 prompt 末尾的一行事实说明（机制：只说文件在哪，不说怎么用）。 */
export function buildPackageNote(
  packageDir: string,
  fileCount: number,
  executableCount: number,
): string {
  const scriptHint = executableCount > 0 ? `（含 ${executableCount} 个可执行脚本）` : "";
  return (
    `\n（该技能附带文件包，位于数据目录下 ${packageDir}/，共 ${fileCount} 个文件${scriptHint}；` +
    `可用文件工具读取，脚本可用 bash 执行。）`
  );
}

/**
 * skill_invoke 注入点：有包且目录存在 → prompt 追加事实说明 + workspacePath；
 * 否则原样返回（opt-in：无包技能 prompt 零变化）。
 */
export function appendPackageNote(
  skill: { prompt: string; packageDir?: string | null },
  dataDir: string,
): { prompt: string; workspacePath?: string } {
  if (!skill.packageDir || !existsSync(join(dataDir, skill.packageDir))) {
    return { prompt: skill.prompt };
  }
  const { files } = walkPackageFiles(dataDir, skill.packageDir);
  const executableCount = files.filter((f) => f.executable).length;
  return {
    prompt: skill.prompt + buildPackageNote(skill.packageDir, files.length, executableCount),
    workspacePath: skill.packageDir,
  };
}
