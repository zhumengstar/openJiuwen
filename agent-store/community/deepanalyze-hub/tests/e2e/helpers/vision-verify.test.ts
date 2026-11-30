// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { test, expect, describe, beforeEach, afterEach, mock } from "bun:test";
import { verifyScreenshot, aggregateReports } from "./vision-verify";
import { writeFileSync, mkdirSync, rmSync, readFileSync } from "node:fs";
import { join } from "node:path";
import type { VisionExpectations } from "./vision-types";

// Mock Page — we only call page.screenshot() on it.
const mockPage = {
  screenshot: async () => Buffer.from("fake-png-bytes"),
  url: () => "http://localhost:5173/test",
} as any;

describe("verifyScreenshot skeleton", () => {
  test("returns skeleton result when no provider configured", async () => {
    const result = await verifyScreenshot(
      mockPage,
      "test-skeleton",
      { altText: "test" },
    );
    expect(result.provider).toBe("skeleton");
    expect(result.passed).toBe(true);
    expect(Array.isArray(result.reasons)).toBe(true);
  });

  test("disabled when VISION_DISABLED=1", async () => {
    const original = process.env.VISION_DISABLED;
    process.env.VISION_DISABLED = "1";
    const result = await verifyScreenshot(mockPage, "x", {});
    expect(result.provider).toBe("disabled");
    process.env.VISION_DISABLED = original;
  });
});

// We need to mock global fetch. bun:test provides mock().
const originalFetch = globalThis.fetch;

describe("verifyScreenshot GLM-4V", () => {
  beforeEach(() => {
    process.env.BIGMODEL_API_KEY = "test-key";
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    delete process.env.BIGMODEL_API_KEY;
  });

  test("passes when GLM-4V returns PASS verdict", async () => {
    globalThis.fetch = mock(async (input: any) => {
      const url = typeof input === "string" ? input : input.url;
      if (url.includes("bigmodel.cn")) {
        return new Response(JSON.stringify({
          choices: [{
            message: {
              content: JSON.stringify({
                verdict: "PASS",
                reasons: ["all checks passed"],
                missing_elements: [],
                forbidden_present: [],
              }),
            },
          }],
        }), { status: 200 });
      }
      return new Response("not found", { status: 404 });
    }) as any;

    const result = await verifyScreenshot(mockPage, "glm-pass", {
      mustContain: ["Workers"],
      altText: "Workers list page",
    });
    expect(result.provider).toBe("glm-4v");
    expect(result.passed).toBe(true);
  });

  test("fails when GLM-4V detects missing text", async () => {
    globalThis.fetch = mock(async () => {
      return new Response(JSON.stringify({
        choices: [{
          message: {
            content: JSON.stringify({
              verdict: "FAIL",
              reasons: ["'Workers' text not found"],
              missing_elements: ["Workers"],
              forbidden_present: [],
            }),
          },
        }],
      }), { status: 200 });
    }) as any;

    const result = await verifyScreenshot(mockPage, "glm-fail", {
      mustContain: ["Workers"],
    });
    expect(result.passed).toBe(false);
    expect(result.reasons[0]).toContain("Workers");
  });

  test("falls through to skeleton when BIGMODEL_API_KEY unset", async () => {
    delete process.env.BIGMODEL_API_KEY;
    const result = await verifyScreenshot(mockPage, "nokey", {});
    expect(result.provider).toBe("skeleton");
  });

  test("falls through to skeleton on API error", async () => {
    globalThis.fetch = mock(async () => {
      return new Response("server error", { status: 500 });
    }) as any;
    const result = await verifyScreenshot(mockPage, "api-error", {
      altText: "test",
    });
    // Error is non-fatal — falls through to skeleton (advisory)
    expect(result.provider).toBe("skeleton");
  });
});

describe("verifyScreenshot Claude fallback", () => {
  beforeEach(() => {
    process.env.ANTHROPIC_API_KEY = "claude-test-key";
    // Ensure GLM-4V is disabled so Claude is the first available provider
    process.env.BIGMODEL_API_KEY = "";
  });

  afterEach(() => {
    globalThis.fetch = originalFetch;
    delete process.env.ANTHROPIC_API_KEY;
    delete process.env.BIGMODEL_API_KEY;
  });

  test("uses Claude when GLM-4V unavailable", async () => {
    globalThis.fetch = mock(async (input: any) => {
      const url = typeof input === "string" ? input : input.url;
      if (url.includes("anthropic.com")) {
        return new Response(JSON.stringify({
          content: [{
            type: "text",
            text: JSON.stringify({
              verdict: "PASS",
              reasons: ["layout matches"],
              missing_elements: [],
              forbidden_present: [],
            }),
          }],
        }), { status: 200 });
      }
      throw new Error(`unexpected fetch to ${url}`);
    }) as any;

    const result = await verifyScreenshot(mockPage, "claude-fallback", {
      altText: "settings page",
    });
    expect(result.provider).toBe("claude");
    expect(result.passed).toBe(true);
  });

  test("skeleton when both providers unavailable", async () => {
    process.env.BIGMODEL_API_KEY = "";
    delete process.env.ANTHROPIC_API_KEY;
    const result = await verifyScreenshot(mockPage, "both-down", {});
    expect(result.provider).toBe("skeleton");
  });
});

describe("aggregateReports", () => {
  test("writes index.md and index.json with PASS/FAIL counts", async () => {
    const reportsDir = join(process.cwd(), "vision-reports");
    mkdirSync(reportsDir, { recursive: true });

    // Write 2 fixture reports (1 pass, 1 fail) with unique names
    const passName = `agg-pass-${Date.now()}`;
    const failName = `agg-fail-${Date.now()}`;
    writeFileSync(join(reportsDir, `${passName}.json`), JSON.stringify({
      name: passName, expectations: {}, result: {
        passed: true, reasons: [], rawResponse: "", provider: "skeleton", durationMs: 0,
      }, screenshotPath: "", timestamp: new Date().toISOString(),
    }));
    writeFileSync(join(reportsDir, `${failName}.json`), JSON.stringify({
      name: failName, expectations: {}, result: {
        passed: false, reasons: ["x"], rawResponse: "", provider: "skeleton", durationMs: 0,
      }, screenshotPath: "", timestamp: new Date().toISOString(),
    }));

    try {
      await aggregateReports();
      const idx = readFileSync(join(reportsDir, "index.md"), "utf8");
      expect(idx).toContain("Total:");          // exact count varies by prior tests
      expect(idx).toContain("PASS:");
      expect(idx).toContain("FAIL:");
      expect(idx).toContain(passName);
      expect(idx).toContain(failName);

      const idxJson = JSON.parse(readFileSync(join(reportsDir, "index.json"), "utf8"));
      expect(idxJson.total).toBeGreaterThanOrEqual(2);
      expect(idxJson.passCount).toBeGreaterThanOrEqual(1);
      expect(idxJson.failCount).toBeGreaterThanOrEqual(1);
    } finally {
      // Cleanup only our fixtures + the generated index
      try { rmSync(join(reportsDir, `${passName}.json`)); } catch {}
      try { rmSync(join(reportsDir, `${failName}.json`)); } catch {}
      try { rmSync(join(reportsDir, "index.md")); } catch {}
      try { rmSync(join(reportsDir, "index.json")); } catch {}
    }
  });
});
