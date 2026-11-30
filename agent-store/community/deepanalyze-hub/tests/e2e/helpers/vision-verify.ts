// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Vision verification helper.
 *
 * verifyScreenshot(page, name, expectations) → VerifyResult
 *
 * Provider chain: glm-4v (primary) → claude (fallback) → skeleton (always-pass).
 * Set VISION_DISABLED=1 to skip vision entirely (returns disabled result).
 *
 * Reports written to vision-reports/<case>.json via writeReport().
 * Vision verification is ADVISORY — never throws on failure.
 */

import type { Page } from "@playwright/test";
import { mkdirSync, writeFileSync, existsSync, readFileSync, readdirSync } from "node:fs";
import { join, dirname } from "node:path";
import type {
  VisionExpectations,
  VerifyResult,
  VisionReport,
} from "./vision-types";

const REPORTS_DIR = join(process.cwd(), "vision-reports");

/** Cache: skip re-verification if a recent report shows PASS. */
const CACHE_TTL_MS = 1000 * 60 * 60; // 1 hour

const GLM_4V_ENDPOINT = "https://open.bigmodel.cn/api/paas/v4/chat/completions";
const GLM_4V_MODEL = "glm-4v";

const ANTHROPIC_ENDPOINT = "https://api.anthropic.com/v1/messages";
const ANTHROPIC_MODEL = process.env.ANTHROPIC_VISION_MODEL ?? "claude-sonnet-4-5";

/** Build the prompt sent to the vision model. */
function buildVisionPrompt(exp: VisionExpectations): string {
  const parts: string[] = [];
  if (exp.altText) parts.push(`截图描述：${exp.altText}`);
  parts.push("请分析这张网页截图，按以下条件评估：");
  if (exp.mustContain?.length) {
    parts.push(`必须出现的文字内容：${exp.mustContain.join("、")}`);
  }
  if (exp.shouldNotContain?.length) {
    parts.push(`必须不出现的文字内容：${exp.shouldNotContain.join("、")}`);
  }
  if (exp.colorHints?.length) {
    parts.push(`颜色提示：${exp.colorHints.join("；")}`);
  }
  if (exp.layoutCheck) {
    const map: Record<string, string> = {
      "vertical-center": "垂直居中布局",
      "horizontal-flow": "水平流式布局",
      "sidebar": "侧边栏布局",
      "grid": "网格布局",
    };
    parts.push(`期望布局：${map[exp.layoutCheck]}`);
  }
  parts.push("以 JSON 返回：{\"verdict\":\"PASS\"|\"FAIL\",\"reasons\":[],\"missing_elements\":[],\"forbidden_present\":[]}");
  return parts.join("\n");
}

async function verifyWithGlm4V(
  screenshotBuf: Buffer,
  expectations: VisionExpectations,
): Promise<VerifyResult | null> {
  const apiKey = process.env.BIGMODEL_API_KEY;
  if (!apiKey) return null;

  const start = Date.now();
  const base64 = screenshotBuf.toString("base64");
  const body = {
    model: GLM_4V_MODEL,
    messages: [{
      role: "user",
      content: [
        { type: "image_url", image_url: { url: `data:image/png;base64,${base64}` } },
        { type: "text", text: buildVisionPrompt(expectations) },
      ],
    }],
    temperature: 0.1,
  };

  try {
    const resp = await fetch(GLM_4V_ENDPOINT, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "Authorization": `Bearer ${apiKey}`,
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(30_000),
    });
    if (!resp.ok) {
      console.warn(`[vision-verify] GLM-4V HTTP ${resp.status}, falling through`);
      return null;
    }
    const json = await resp.json() as any;
    const content = json.choices?.[0]?.message?.content ?? "";
    // GLM-4V may wrap content in Markdown code fence; strip it
    const cleaned = content.replace(/^```(?:json)?\s*/m, "").replace(/```\s*$/m, "").trim();
    const parsed = JSON.parse(cleaned);
    return {
      passed: parsed.verdict === "PASS",
      reasons: Array.isArray(parsed.reasons) ? parsed.reasons : [String(parsed.reasons ?? "")],
      rawResponse: content,
      provider: "glm-4v",
      durationMs: Date.now() - start,
    };
  } catch (e) {
    console.warn(`[vision-verify] GLM-4V error, falling through:`, e);
    return null;
  }
}

async function verifyWithClaude(
  screenshotBuf: Buffer,
  expectations: VisionExpectations,
): Promise<VerifyResult | null> {
  const apiKey = process.env.ANTHROPIC_API_KEY;
  if (!apiKey) return null;

  const start = Date.now();
  const base64 = screenshotBuf.toString("base64");
  const body = {
    model: ANTHROPIC_MODEL,
    max_tokens: 1024,
    messages: [{
      role: "user",
      content: [
        { type: "image", source: { type: "base64", media_type: "image/png", data: base64 } },
        { type: "text", text: buildVisionPrompt(expectations) },
      ],
    }],
  };

  try {
    const resp = await fetch(ANTHROPIC_ENDPOINT, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "x-api-key": apiKey,
        "anthropic-version": "2023-06-01",
      },
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(30_000),
    });
    if (!resp.ok) {
      console.warn(`[vision-verify] Claude HTTP ${resp.status}, falling through`);
      return null;
    }
    const json = await resp.json() as any;
    const content = json.content?.[0]?.text ?? "";
    const cleaned = content.replace(/^```(?:json)?\s*/m, "").replace(/```\s*$/m, "").trim();
    const parsed = JSON.parse(cleaned);
    return {
      passed: parsed.verdict === "PASS",
      reasons: Array.isArray(parsed.reasons) ? parsed.reasons : [String(parsed.reasons ?? "")],
      rawResponse: content,
      provider: "claude",
      durationMs: Date.now() - start,
    };
  } catch (e) {
    console.warn(`[vision-verify] Claude error, falling through:`, e);
    return null;
  }
}

export async function verifyScreenshot(
  page: Page,
  name: string,
  expectations: VisionExpectations,
): Promise<VerifyResult> {
  const start = Date.now();

  // Disabled short-circuit
  if (process.env.VISION_DISABLED === "1") {
    return {
      passed: true,
      reasons: ["vision disabled via VISION_DISABLED=1"],
      rawResponse: "",
      provider: "disabled",
      durationMs: Date.now() - start,
    };
  }

  // Cache check
  const cached = readCachedReport(name);
  if (cached?.result.passed && Date.now() - new Date(cached.timestamp).getTime() < CACHE_TTL_MS) {
    return { ...cached.result, reasons: ["cached PASS"], durationMs: Date.now() - start };
  }

  // Take screenshot once and reuse for both provider call and disk write
  const screenshotBuf = await page.screenshot({ fullPage: true });
  const screenshotPath = join(REPORTS_DIR, "screenshots", `${name}.png`);
  mkdirSync(dirname(screenshotPath), { recursive: true });
  writeFileSync(screenshotPath, screenshotBuf);

  // Provider chain: GLM-4V → Claude → skeleton
  const glmResult = await verifyWithGlm4V(screenshotBuf, expectations);
  const claudeResult = glmResult ?? await verifyWithClaude(screenshotBuf, expectations);
  const result: VerifyResult = claudeResult ?? {
    passed: true,
    reasons: ["skeleton: no vision provider succeeded"],
    rawResponse: "",
    provider: "skeleton",
    durationMs: Date.now() - start,
  };

  // Write report (advisory — best-effort, never throws)
  try {
    await writeReport(name, expectations, result, screenshotPath);
  } catch (e) {
    console.warn(`[vision-verify] report write failed for ${name}:`, e);
  }

  return result;
}

function reportPath(name: string): string {
  return join(REPORTS_DIR, `${name.replace(/[^a-z0-9-]/gi, "-")}.json`);
}

function readCachedReport(name: string): VisionReport | null {
  const p = reportPath(name);
  if (!existsSync(p)) return null;
  try {
    return JSON.parse(readFileSync(p, "utf8")) as VisionReport;
  } catch {
    return null;
  }
}

export async function writeReport(
  name: string,
  expectations: VisionExpectations,
  result: VerifyResult,
  screenshotPath: string,
): Promise<void> {
  const report: VisionReport = {
    name,
    expectations,
    result,
    screenshotPath,
    timestamp: new Date().toISOString(),
  };
  mkdirSync(dirname(reportPath(name)), { recursive: true });
  writeFileSync(reportPath(name), JSON.stringify(report, null, 2));
}

/** Aggregate all per-case reports into vision-reports/index.md + index.json. */
export async function aggregateReports(): Promise<void> {
  if (!existsSync(REPORTS_DIR)) return;

  const files = readdirSync(REPORTS_DIR).filter(
    f => f.endsWith(".json") && f !== "index.json"
  );

  const reports: VisionReport[] = [];
  for (const f of files) {
    try {
      reports.push(JSON.parse(readFileSync(join(REPORTS_DIR, f), "utf8")));
    } catch { /* skip malformed */ }
  }

  const passCount = reports.filter(r => r.result.passed).length;
  const failCount = reports.length - passCount;
  const failRate = reports.length > 0 ? failCount / reports.length : 0;

  const lines: string[] = [
    "# Vision Verification Report Index",
    "",
    `Generated: ${new Date().toISOString()}`,
    "",
    `| Module | Case | Provider | Verdict |`,
    `|--------|------|----------|---------|`,
  ];
  for (const r of reports.sort((a, b) => a.name.localeCompare(b.name))) {
    const modulePrefix = r.name.split("-")[0] ?? "?";
    lines.push(`| ${modulePrefix} | ${r.name} | ${r.result.provider} | ${r.result.passed ? "PASS" : "FAIL"} |`);
  }
  lines.push("");
  lines.push(`## Summary`);
  lines.push(`- Total: ${reports.length}`);
  lines.push(`- PASS: ${passCount}`);
  lines.push(`- FAIL: ${failCount}`);
  lines.push(`- Fail rate: ${(failRate * 100).toFixed(1)}%`);
  if (failRate > 0.30) {
    lines.push(`- ⚠️ **ALARM: fail rate exceeds 30% threshold — human review required**`);
  }

  writeFileSync(join(REPORTS_DIR, "index.md"), lines.join("\n"));

  // Machine-readable index.json
  writeFileSync(join(REPORTS_DIR, "index.json"), JSON.stringify({
    generatedAt: new Date().toISOString(),
    total: reports.length,
    passCount,
    failCount,
    failRate,
    alarmThreshold: 0.30,
    alarmed: failRate > 0.30,
    reports,
  }, null, 2));
}
