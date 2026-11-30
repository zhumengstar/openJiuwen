# Batch 1: Test Infrastructure Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build the foundational test infrastructure (vision verification, seed fixtures, tier markers) that all subsequent batches depend on.

**Architecture:** Three independent tracks merged into one plan because they share design assumptions about test data conventions (seed-test-* prefix, idempotent cleanup) and CI integration shape. Each track produces an independently testable deliverable. No production code changes — all changes are under `tests/` and `scripts/`.

**Tech Stack:** Bun test runner (L1/L2), Playwright 1.61 (L3+), PostgreSQL 16 + pgvector, fetch API for vision calls (GLM-4V primary / Claude fallback), node:fs/node:crypto for fixtures.

**Spec reference:** `docs/superpowers/specs/2026-07-05-comprehensive-test-design.md` Modules D2.2, D3, D4.

## Global Constraints

- **Naming**: All seed/fixture identifiers use `seed-test-*` or `test-*` prefix for traceable cleanup (matches existing `tests/e2e/fixtures.ts` convention).
- **Idempotency**: Every seed/fixture script must be safe to run multiple times — wrap INSERT in `DELETE WHERE id LIKE 'seed-test-%'` first OR use `ON CONFLICT DO NOTHING`.
- **No production code changes**: This batch only touches `tests/`, `scripts/`, and root config files (`package.json`, `playwright.config.ts`).
- **Encryption**: Use existing `src/domain/worker-ssh.ts` `decryptSshKey` / host-server encryption helpers for any seed SSH keys — do NOT roll new crypto.
- **Backend endpoints**: Hub backend on `:22000`, frontend on `:5173`, DA on `:21000`, PG on `:5432`, Ollama on `:11434` — assume running at test time.
- **Vision API**: GLM-4V primary (`https://open.bigmodel.cn/api/paas/v4/chat/completions` with model `glm-4v`), Claude fallback (Anthropic API with model `claude-opus-4-6` or `claude-sonnet-4-5`). API keys from env: `BIGMODEL_API_KEY` (primary), `ANTHROPIC_API_KEY` (fallback).
- **Advisory**: Vision verification is advisory — failures MUST NOT throw or block test runs. They write to `vision-reports/` for human review.
- **Tier env vars**: Use `RUN_SLOW=1` and `RUN_E2E_TIER=1` env vars (bun doesn't accept custom CLI flags). Wrap in npm scripts: `test:slow`, `test:e2e-tier`.
- **TDD**: Every new function gets a failing test first. Use `bun:test` for unit/integration, `@playwright/test` for e2e.

---

## File Structure

| File | Purpose | Layer |
|------|---------|-------|
| `tests/helpers/tiers.ts` | Bun test tier markers (`slow`, `e2e`) | L1/L2 |
| `tests/e2e/helpers/tiers.ts` | Playwright tier markers | L3+ |
| `tests/helpers/tiers.test.ts` | Tier marker behavior tests | meta |
| `tests/e2e/helpers/vision-verify.ts` | Vision helper core (verifyScreenshot + report writer) | L3 infra |
| `tests/e2e/helpers/vision-verify.test.ts` | Vision helper unit tests (mocked HTTP) | L1 |
| `tests/e2e/helpers/vision-types.ts` | VisionExpectations + VerifyResult types | shared |
| `tests/fixtures/seed-backups.sql` | Historical worker_backups rows (5-10) | L2 fixture |
| `tests/fixtures/seed-modules.json` | 7 module_states rows | L2 fixture |
| `tests/fixtures/README.md` | Fixture documentation | docs |
| `scripts/seed-test-host-server.ts` | Seed host_server row for live B-mode tests (A5) | seed |
| `tests/e2e/global-teardown.ts` | EXTEND with new cleanup hooks | L3 infra |
| `tests/e2e/fixtures.ts` | EXTEND with vision cleanup helper | L3 infra |
| `package.json` | Add `test`, `test:slow`, `test:e2e-tier`, `test:all` scripts | config |
| `docs/superpowers/specs/2026-07-05-comprehensive-test/README.md` | Top-level test index | docs |

**Files NOT touched**: any `src/domain/*` or `src/server/*` (production code). The deferred Minors fix (D1) belongs to Batch 2.

---

## Task 1: Tier Markers for Bun Test Runner

**Files:**
- Create: `tests/helpers/tiers.ts`
- Create: `tests/helpers/tiers.test.ts`

**Interfaces:**
- Produces: `slow` (a `bun:test` TestFunction that auto-skips when `RUN_SLOW != "1"`), `e2e` (same for `RUN_E2E_TIER`), and re-exports `test`, `describe`, `expect` from `bun:test` so callers can import everything from one place.

- [ ] **Step 1: Write failing test for `slow` and `e2e` markers**

Create `tests/helpers/tiers.test.ts`:

```typescript
import { test, expect, describe } from "bun:test";
import { slow, e2e, __slowEnabled, __e2eEnabled } from "./tiers";

// Note: env vars were read at module load time. Tests in this file
// verify the loaded state — to test the gate predicate under different
// env vars, run this file twice via:
//   bun test tests/helpers/tiers.test.ts                    (expect skip)
//   RUN_SLOW=1 bun test tests/helpers/tiers.test.ts         (expect run)

describe("tier markers (shape)", () => {
  test("slow and e2e are functions", () => {
    expect(typeof slow).toBe("function");
    expect(typeof e2e).toBe("function");
  });

  test("slowEnabled flag matches RUN_SLOW env", () => {
    expect(__slowEnabled).toBe(process.env.RUN_SLOW === "1");
  });

  test("e2eEnabled flag matches RUN_E2E_TIER env", () => {
    expect(__e2eEnabled).toBe(process.env.RUN_E2E_TIER === "1");
  });
});

// This test ALWAYS runs (it's a regular `test`, not `slow`/`e2e`).
// It serves as a baseline — at least 1 test must run regardless of tier env.
test("baseline always runs", () => {
  expect(true).toBe(true);
});
```

- [ ] **Step 2: Run test to verify it fails**

```bash
bun test tests/helpers/tiers.test.ts
```
Expected: FAIL with "Cannot find module './tiers'" or similar.

- [ ] **Step 3: Implement `tests/helpers/tiers.ts`**

```typescript
/**
 * Bun test tier markers.
 *
 * Usage:
 *   import { slow, e2e, describe, expect } from "../helpers/tiers";
 *   describe("my slow suite", () => {
 *     slow("pulls docker image", async () => { ... });
 *   });
 *
 * Run modes:
 *   - bun test                      → fast tier (default; skips slow/e2e)
 *   - RUN_SLOW=1 bun test           → fast + slow
 *   - RUN_E2E_TIER=1 bun test       → fast + e2e
 *   - RUN_SLOW=1 RUN_E2E_TIER=1 bun test → all tiers
 */

import { test as baseTest, describe, expect } from "bun:test";

// Internal flags (exported with __ prefix for test access only)
export const __slowEnabled = process.env.RUN_SLOW === "1";
export const __e2eEnabled = process.env.RUN_E2E_TIER === "1";

/**
 * `slow` is `test` when RUN_SLOW=1, otherwise `test.skip`.
 * Use for tests that pull Docker images or hit slow external services.
 */
export const slow = __slowEnabled ? baseTest : baseTest.skip;

/**
 * `e2e` is `test` when RUN_E2E_TIER=1, otherwise `test.skip`.
 * Use for Playwright-style integration tests run under bun (rare).
 */
export const e2e = __e2eEnabled ? baseTest : baseTest.skip;

// Re-export for convenience
export { describe, expect };
```

- [ ] **Step 4: Run test to verify it passes**

```bash
bun test tests/helpers/tiers.test.ts
```
Expected: PASS (3 tests).

- [ ] **Step 5: Verify skip behavior in practice**

Run the file in two modes to confirm tier markers gate correctly.

**Default mode (no env)** — slow/e2e markers should result in skipped tests:
```bash
bun test tests/helpers/tiers.test.ts 2>&1 | tail -10
```
Expected: 4 tests pass (`slow and e2e are functions`, both flag-matches, `baseline always runs`). The `slow`/`e2e` exported functions themselves are not invoked here — their skip behavior is verified indirectly via the flag-match tests in Step 1 (which prove the gating predicate reads env correctly).

**With RUN_SLOW=1** — flag-matches still pass (now reading the env var as truthy):
```bash
RUN_SLOW=1 bun test tests/helpers/tiers.test.ts 2>&1 | tail -10
```
Expected: same 4 tests pass.

If the flag-match tests fail in either mode, fix the env var reading in `tests/helpers/tiers.ts`.

- [ ] **Step 6: Commit**

```bash
git add tests/helpers/tiers.ts tests/helpers/tiers.test.ts
git commit -m "$(cat <<'EOF'
test(infra): add tier markers for bun test runner

Adds tests/helpers/tiers.ts exporting slow/e2e (auto-skip via
RUN_SLOW / RUN_E2E_TIER env vars) plus re-exports of test/describe/expect.
Lets later batches tag slow Docker-pull tests and Playwright-style
integration tests under bun without affecting the default fast tier.

Refs spec 2026-07-05-comprehensive-test-design.md §D2.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 2: Tier Markers for Playwright

**Files:**
- Create: `tests/e2e/helpers/tiers.ts`
- Modify: `playwright.config.ts` (add grep-based filtering)

**Interfaces:**
- Produces: `slowTest` (wraps `@playwright/test`'s `test` with tag `@slow`), `e2eTest` (tag `@e2e`). Combined with `playwright.config.ts` grep patterns.

- [ ] **Step 1: Implement `tests/e2e/helpers/tiers.ts`**

```typescript
/**
 * Playwright tier markers for spec files.
 *
 * Usage:
 *   import { test as slowTest, expect } from "../helpers/tiers";
 *   slowTest("live B-mode smoke @slow", async ({ page }) => { ... });
 *
 * Run modes (see package.json scripts):
 *   - bun run test:e2e                   → fast e2e only (excludes @slow @e2e-tier)
 *   - RUN_SLOW=1 bun run test:e2e        → includes @slow specs
 *   - RUN_E2E_TIER=1 bun run test:e2e    → includes @e2e-tier specs
 *   - RUN_SLOW=1 RUN_E2E_TIER=1 bun run test:e2e  → all
 */

import { test as base, expect } from "@playwright/test";

// Tags appended to test titles so grep can filter them.
// Playwright matches against test.title and describe.title.
export const slowTest = Object.assign(
  Object.create(base),
  {
    ...base,
    // Wrap so the title gets @slow suffix automatically
  }
) as typeof base;

// Simpler: export a helper that adds the tag instead of monkey-patching
export function tagSlow(name: string): string {
  return `${name} @slow`;
}

export function tagE2E(name: string): string {
  return `${name} @e2e-tier`;
}

export { base as test, expect };
```

Note: the simpler "tag prefix" approach is preferred. Spec files use `test(tagSlow("..."), fn)` and the grep filter in `playwright.config.ts` handles inclusion.

- [ ] **Step 2: Update `playwright.config.ts` to apply grep based on env**

Read current `playwright.config.ts`, locate `defineConfig({` and add a `grep` derived from env vars:

```typescript
// At top, after imports:
const slowOn = process.env.RUN_SLOW === "1";
const e2eTierOn = process.env.RUN_E2E_TIER === "1";

// Build grep regex. Default (no env): exclude @slow @e2e-tier.
// With RUN_SLOW=1: include @slow. With RUN_E2E_TIER=1: include @e2e-tier.
// Both: include everything.
let grep: RegExp | undefined;
if (!slowOn && !e2eTierOn) {
  // Negative lookahead: any title that does NOT contain @slow or @e2e-tier
  grep = /^(?!.*(?:@slow|@e2e-tier))/i;
}
// When either is on, leave grep undefined (run everything).
// (Refinement: be more selective — slow only adds @slow, not @e2e-tier. But
// simpler to run everything when opt-in; CI cost is the concern, handled by
// workflow_dispatch tier.)

// Inside defineConfig({...}):
//   grep,
```

Concretely, the edit replaces `export default defineConfig({` body to include `grep,` near the top.

- [ ] **Step 3: Write a smoke spec verifying grep filter works**

Create `tests/e2e/tier-grep-sanity.spec.ts`:

```typescript
import { test, expect } from "@playwright/test";

test("fast-tier sanity @fast", async ({ page }) => {
  // Always runs (no exclusion tag)
  expect(1 + 1).toBe(2);
});

test("slow sanity @slow", async ({ page }) => {
  // Runs only when RUN_SLOW=1
  expect(2 + 2).toBe(4);
});

test("e2e-tier sanity @e2e-tier", async ({ page }) => {
  // Runs only when RUN_E2E_TIER=1
  expect(3 + 3).toBe(6);
});
```

- [ ] **Step 4: Verify default (fast) mode skips tagged tests**

```bash
bun run test:e2e -- tests/e2e/tier-grep-sanity.spec.ts 2>&1 | tail -10
```
Expected: 1 test ran (`@fast`), 2 skipped.

If `@slow` or `@e2e-tier` ran, fix the grep regex in `playwright.config.ts`.

- [ ] **Step 5: Verify RUN_SLOW=1 includes @slow**

```bash
RUN_SLOW=1 bun run test:e2e -- tests/e2e/tier-grep-sanity.spec.ts 2>&1 | tail -10
```
Expected: 2 tests ran (`@fast` + `@slow`), 1 skipped.

- [ ] **Step 6: Commit**

```bash
git add tests/e2e/helpers/tiers.ts tests/e2e/tier-grep-sanity.spec.ts playwright.config.ts
git commit -m "$(cat <<'EOF'
test(infra): add Playwright tier markers and grep filter

Adds tests/e2e/helpers/tiers.ts with tagSlow/tagE2E helpers and
updates playwright.config.ts to apply grep based on RUN_SLOW /
RUN_E2E_TIER env vars. Default mode excludes @slow @e2e-tier; opt-in
via env vars includes them.

Includes sanity spec verifying grep behavior across all three modes.

Refs spec 2026-07-05-comprehensive-test-design.md §D2.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 3: Vision Types and Helper Skeleton

**Files:**
- Create: `tests/e2e/helpers/vision-types.ts`
- Create: `tests/e2e/helpers/vision-verify.ts` (skeleton, no real API call yet)
- Create: `tests/e2e/helpers/vision-verify.test.ts`

**Interfaces:**
- Produces:
  - `interface VisionExpectations` (defined below — exact shape)
  - `interface VerifyResult` (defined below)
  - `async function verifyScreenshot(page: Page, name: string, expectations: VisionExpectations): Promise<VerifyResult>`
  - The skeleton returns `{ passed: true, reasons: ["skeleton-no-api"], rawResponse: "" }` always — providers added in Task 4.

- [ ] **Step 1: Define types in `tests/e2e/helpers/vision-types.ts`**

```typescript
/**
 * Vision verification types shared across provider implementations.
 */

export interface VisionExpectations {
  /** Text content the screenshot MUST contain (vision-extracted). */
  mustContain?: string[];
  /** Text content the screenshot MUST NOT contain. */
  shouldNotContain?: string[];
  /** Layout heuristic checks. */
  layoutCheck?: "vertical-center" | "horizontal-flow" | "sidebar" | "grid";
  /** Freeform color hints, e.g. "绿色状态点表示 online". */
  colorHints?: string[];
  /** Human-readable description for the vision prompt. */
  altText?: string;
}

export interface VerifyResult {
  passed: boolean;
  reasons: string[];
  rawResponse: string;
  provider: "glm-4v" | "claude" | "skeleton" | "disabled";
  durationMs: number;
}

/** Report written to vision-reports/<module>/<case>.json */
export interface VisionReport {
  name: string;
  expectations: VisionExpectations;
  result: VerifyResult;
  screenshotPath: string;
  timestamp: string;
}
```

- [ ] **Step 2: Write failing test for skeleton**

Create `tests/e2e/helpers/vision-verify.test.ts`:

```typescript
import { test, expect, describe } from "bun:test";
import { verifyScreenshot } from "./vision-verify";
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
```

- [ ] **Step 3: Run test to verify it fails**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: FAIL — module not found.

- [ ] **Step 4: Implement skeleton `tests/e2e/helpers/vision-verify.ts`**

```typescript
/**
 * Vision verification helper.
 *
 * verifyScreenshot(page, name, expectations) → VerifyResult
 *
 * Provider chain: glm-4v (primary) → claude (fallback) → skeleton (always-pass).
 * Set VISION_DISABLED=1 to skip vision entirely (returns disabled result).
 *
 * Reports written to vision-reports/<module>/<case>.json via writeReport().
 * Vision verification is ADVISORY — never throws on failure.
 */

import type { Page } from "@playwright/test";
import { mkdirSync, writeFileSync, existsSync, readFileSync } from "node:fs";
import { join, dirname } from "node:path";
import type {
  VisionExpectations,
  VerifyResult,
  VisionReport,
} from "./vision-types";

const REPORTS_DIR = join(process.cwd(), "vision-reports");

/** Cache: skip re-verification if a recent report shows PASS. */
const CACHE_TTL_MS = 1000 * 60 * 60; // 1 hour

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

  // Skeleton (Task 4 replaces this with real provider chain)
  const result: VerifyResult = {
    passed: true,
    reasons: ["skeleton: vision provider not yet wired"],
    rawResponse: "",
    provider: "skeleton",
    durationMs: Date.now() - start,
  };

  // Capture screenshot for later provider use (and report)
  try {
    const screenshotPath = join(REPORTS_DIR, "screenshots", `${name}.png`);
    mkdirSync(dirname(screenshotPath), { recursive: true });
    const buf = await page.screenshot({ fullPage: true });
    writeFileSync(screenshotPath, buf);
    await writeReport(name, expectations, result, screenshotPath);
  } catch (e) {
    // Screenshot/report failure is non-fatal — return result anyway
    console.warn(`[vision-verify] screenshot/report write failed for ${name}:`, e);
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
```

- [ ] **Step 5: Run test to verify it passes**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: PASS (2 tests).

- [ ] **Step 6: Commit**

```bash
git add tests/e2e/helpers/vision-types.ts tests/e2e/helpers/vision-verify.ts tests/e2e/helpers/vision-verify.test.ts
git commit -m "$(cat <<'EOF'
test(infra): add vision verify helper skeleton + types

Adds vision-verify.ts with verifyScreenshot(page, name, expectations)
returning VerifyResult, plus VisionExpectations/VisionReport types.
Skeleton always passes (provider chain added in next commit).
Includes VISION_DISABLED=1 short-circuit and 1h PASS cache.

Reports written to vision-reports/<case>.json. Advisory — never throws.

Refs spec 2026-07-05-comprehensive-test-design.md §D3.1-D3.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 4: GLM-4V Provider Implementation

**Files:**
- Modify: `tests/e2e/helpers/vision-verify.ts` (add `verifyWithGlm4V` and call chain)
- Modify: `tests/e2e/helpers/vision-verify.test.ts` (add GLM-4V tests with mocked fetch)

**Interfaces:**
- Consumes: `BIGMODEL_API_KEY` env var (skip provider if unset).
- Produces: real GLM-4V HTTP call when key present, otherwise falls through to skeleton.

- [ ] **Step 1: Write failing test for GLM-4V path with mocked fetch**

Add to `tests/e2e/helpers/vision-verify.test.ts`:

```typescript
import { describe, test, expect, beforeEach, afterEach, mock } from "bun:test";
import { verifyScreenshot } from "./vision-verify";

// We need to mock global fetch. bun:test provides mock().
const originalFetch = globalThis.fetch;

beforeEach(() => {
  process.env.BIGMODEL_API_KEY = "test-key";
});

afterEach(() => {
  globalThis.fetch = originalFetch;
  delete process.env.BIGMODEL_API_KEY;
});

describe("verifyScreenshot GLM-4V", () => {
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
```

- [ ] **Step 2: Run test to verify it fails**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: FAIL — provider still "skeleton" because no real implementation.

- [ ] **Step 3: Add GLM-4V provider to `vision-verify.ts`**

Insert before the skeleton fallback:

```typescript
// Add near top with other constants:
const GLM_4V_ENDPOINT = "https://open.bigmodel.cn/api/paas/v4/chat/completions";
const GLM_4V_MODEL = "glm-4v";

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
```

Then **rewrite** the body of `verifyScreenshot` (replacing the screenshot-and-write block from Task 3 Step 4) to call `verifyWithGlm4V` before the skeleton:

```typescript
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

  // Provider chain: GLM-4V → (Claude added in Task 5) → skeleton
  const glmResult = await verifyWithGlm4V(screenshotBuf, expectations);
  const result: VerifyResult = glmResult ?? {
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
```

This replaces the entire body of `verifyScreenshot` from Task 3 Step 4.

- [ ] **Step 4: Run test to verify GLM-4V tests pass**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: PASS (6 tests: 2 skeleton + 4 GLM-4V).

- [ ] **Step 5: Commit**

```bash
git add tests/e2e/helpers/vision-verify.ts tests/e2e/helpers/vision-verify.test.ts
git commit -m "$(cat <<'EOF'
test(infra): add GLM-4V provider to vision verify helper

verifyScreenshot now calls GLM-4V (open.bigmodel.cn) when
BIGMODEL_API_KEY is set, parsing JSON verdict/reasons. On API error
or missing key, falls through to skeleton (advisory non-fatal).
Includes 4 mocked tests: PASS verdict, FAIL verdict, missing key,
API error fallback.

Refs spec 2026-07-05-comprehensive-test-design.md §D3.1, §D3.5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 5: Claude Fallback Provider + Index Aggregator

**Files:**
- Modify: `tests/e2e/helpers/vision-verify.ts` (add `verifyWithClaude` between GLM-4V and skeleton, plus `aggregateReports()` writer)
- Modify: `tests/e2e/helpers/vision-verify.test.ts` (Claude fallback tests)

- [ ] **Step 1: Write failing test for Claude fallback**

Add to `vision-verify.test.ts`:

```typescript
describe("verifyScreenshot Claude fallback", () => {
  test("uses Claude when GLM-4V unavailable", async () => {
    process.env.BIGMODEL_API_KEY = ""; // GLM-4V disabled
    process.env.ANTHROPIC_API_KEY = "claude-test-key";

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

    delete process.env.ANTHROPIC_API_KEY;
  });

  test("skeleton when both providers unavailable", async () => {
    process.env.BIGMODEL_API_KEY = "";
    delete process.env.ANTHROPIC_API_KEY;
    const result = await verifyScreenshot(mockPage, "both-down", {});
    expect(result.provider).toBe("skeleton");
  });
});
```

- [ ] **Step 2: Run test to verify it fails**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: FAIL — Claude path not implemented.

- [ ] **Step 3: Add Claude provider and chain it**

In `vision-verify.ts` add (and ensure `readdirSync` is added to the existing `node:fs` import):

```typescript
import { readdirSync } from "node:fs";  // add to existing import block

const ANTHROPIC_ENDPOINT = "https://api.anthropic.com/v1/messages";
const ANTHROPIC_MODEL = process.env.ANTHROPIC_VISION_MODEL ?? "claude-sonnet-4-5";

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
```

Update the chain in `verifyScreenshot` — replace the GLM-4V-only assignment with the chain:

```typescript
// Replace the existing assignment:
//   const glmResult = await verifyWithGlm4V(screenshotBuf, expectations);
//   const result: VerifyResult = glmResult ?? { ... skeleton ... };
// With:
const glmResult = await verifyWithGlm4V(screenshotBuf, expectations);
const claudeResult = glmResult ?? await verifyWithClaude(screenshotBuf, expectations);
const result: VerifyResult = claudeResult ?? {
  passed: true,
  reasons: ["skeleton: no vision provider succeeded"],
  rawResponse: "",
  provider: "skeleton",
  durationMs: Date.now() - start,
};
```

- [ ] **Step 4: Run tests**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: PASS (8 tests).

- [ ] **Step 5: Add aggregator test**

Append to `tests/e2e/helpers/vision-verify.test.ts` (imports merged with existing top-of-file imports):

```typescript
// Add to existing imports at top of file:
// import { aggregateReports } from "./vision-verify";
// import { writeFileSync, mkdirSync, rmSync, readFileSync } from "node:fs";
// import { join } from "node:path";
// (REPORTS_DIR is not exported — use process.cwd()-relative path)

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
```

(The `readFileSync` import goes at the top with other imports.)

- [ ] **Step 6: Run all vision-verify tests**

```bash
bun test tests/e2e/helpers/vision-verify.test.ts
```
Expected: PASS (9 tests).

- [ ] **Step 7: Commit**

```bash
git add tests/e2e/helpers/vision-verify.ts tests/e2e/helpers/vision-verify.test.ts
git commit -m "$(cat <<'EOF'
test(infra): add Claude fallback provider + report aggregator

verifyScreenshot chain now: GLM-4V → Claude → skeleton. Claude uses
api.anthropic.com/v1/messages with image base64 content blocks.

aggregateReports() walks vision-reports/*.json and writes index.md +
index.json with PASS/FAIL counts and >30% fail-rate alarm flag.

Includes 3 new tests: Claude happy path, both-providers-down skeleton
fallback, aggregator output format.

Refs spec 2026-07-05-comprehensive-test-design.md §D3.3-D3.5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 6: seed-backups.sql Fixture

**Files:**
- Create: `tests/fixtures/seed-backups.sql`
- Create: `tests/fixtures/README.md`

**Interfaces:**
- Produces: SQL script that inserts 8 `worker_backups` rows covering all 6 statuses (`created`, `verified`, `restored`, `failed`, `expired`, `deletion_failed`), idempotent.
- Convention: IDs prefixed `seed-test-bk-`, worker_id `seed-test-wk-01` (which must be inserted first if it doesn't exist — see Step 1).

- [ ] **Step 1: Verify worker_backups schema and constraints**

Run this against the dev DB to confirm accepted values:

```bash
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
SELECT con.conname, pg_get_constraintdef(con.oid)
FROM pg_constraint con
JOIN pg_class rel ON rel.oid = con.conrelid
WHERE rel.relname = 'worker_backups';
"
```
Expected output includes constraint `worker_backups_status_check` with allowed values `(created, verified, restored, failed, expired, deletion_failed)` and `worker_backups_backup_type_check` with `(pre_upgrade, manual, scheduled)`.

If constraint missing, the migration 039 may not have run — run `bun run db:migrate` first.

- [ ] **Step 2: Write the SQL fixture**

Create `tests/fixtures/seed-backups.sql`:

```sql
-- Seed worker_backups rows for backup cleanup tests (A1.5) and backup
-- lifecycle tests (A1.1-A1.7).
--
-- Idempotent: deletes seed-test-* rows first, then inserts.
-- Requires: a worker with id='seed-test-wk-01' to exist (created by the
-- test itself or by another fixture). We use ON DELETE CASCADE so cleanup
-- is automatic when the worker is deleted.
--
-- Run with:
--   psql -h localhost -U deepanalyze -d deepanalyze_hub -f tests/fixtures/seed-backups.sql
-- Or from tests:
--   await sqlExec(readFileSync('tests/fixtures/seed-backups.sql', 'utf8'));

BEGIN;

-- Cleanup previous seed
DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%';

-- Insert 8 rows covering all 6 statuses
INSERT INTO worker_backups (
  id, worker_id, backup_type, from_tag, to_tag,
  pg_dump_path, data_archive_path, manifest_path, size_bytes, pg_version,
  status, created_by, expires_at
) VALUES
  -- 1. verified (newest, not expired)
  ('seed-test-bk-01', 'seed-test-wk-01', 'pre_upgrade', '0.7.6', '0.7.7',
   '/data/backups/seed-test-bk-01.dump', '/data/backups/seed-test-bk-01.tar.gz',
   '/data/backups/seed-test-bk-01/manifest.json', 1048576, '16.4',
   'verified', 'system', NOW() + INTERVAL '25 days'),

  -- 2. verified but EXPIRED (cleanup target)
  ('seed-test-bk-02', 'seed-test-wk-01', 'pre_upgrade', '0.7.5', '0.7.6',
   '/data/backups/seed-test-bk-02.dump', NULL,
   '/data/backups/seed-test-bk-02/manifest.json', 524288, '16.4',
   'verified', 'system', NOW() - INTERVAL '5 days'),

  -- 3. failed (cleanup target)
  ('seed-test-bk-03', 'seed-test-wk-01', 'manual', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'failed', 'system', NOW() - INTERVAL '2 days'),

  -- 4. failed EXPIRED (cleanup target)
  ('seed-test-bk-04', 'seed-test-wk-01', 'scheduled', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'failed', 'system', NOW() - INTERVAL '40 days'),

  -- 5. deletion_failed (retry target)
  ('seed-test-bk-05', 'seed-test-wk-01', 'pre_upgrade', '0.7.4', '0.7.5',
   '/data/backups/seed-test-bk-05.dump', '/data/backups/seed-test-bk-05.tar.gz',
   '/data/backups/seed-test-bk-05/manifest.json', 2097152, '16.3',
   'deletion_failed', 'system', NOW() - INTERVAL '10 days'),

  -- 6. expired (already-cleaned row, no files)
  ('seed-test-bk-06', 'seed-test-wk-01', 'pre_upgrade', '0.7.3', '0.7.4',
   NULL, NULL, NULL, NULL, NULL,
   'expired', 'system', NOW() - INTERVAL '15 days'),

  -- 7. created (in-progress, NOT a cleanup target even if expires_at passed)
  ('seed-test-bk-07', 'seed-test-wk-01', 'manual', NULL, NULL,
   NULL, NULL, NULL, NULL, NULL,
   'created', 'system', NOW() + INTERVAL '30 days'),

  -- 8. restored (kept for audit, NOT a cleanup target)
  ('seed-test-bk-08', 'seed-test-wk-01', 'pre_upgrade', '0.7.2', '0.7.3',
   '/data/backups/seed-test-bk-08.dump', NULL,
   '/data/backups/seed-test-bk-08/manifest.json', 1572864, '16.2',
   'restored', 'system', NOW() - INTERVAL '60 days');

COMMIT;

-- Verification (run separately):
-- SELECT id, status, expires_at < NOW() AS expired FROM worker_backups
--   WHERE id LIKE 'seed-test-bk-%' ORDER BY id;
```

- [ ] **Step 3: Write `tests/fixtures/README.md`**

```markdown
# Test Fixtures

SQL/JSON fixtures for tests that need pre-seeded DB state.

## Files

| File | Purpose | Loaded by |
|------|---------|-----------|
| `seed-backups.sql` | 8 worker_backups rows covering all 6 statuses | A1.5 backup cleanup tests |
| `seed-modules.json` | 7 module_states rows for DA module tests | B3/B4 tests |

## Conventions

- All fixture IDs use `seed-test-*` prefix for traceable cleanup.
- Idempotent: `DELETE WHERE id LIKE 'seed-test-%'` before INSERT.
- Wrapped in `BEGIN; ... COMMIT;` (SQL files).
- NEVER run against production DB — guarded by `NODE_ENV` check at caller side.

## Usage

From tests:

```typescript
import { readFileSync } from "node:fs";
import { sqlExec } from "../e2e/fixtures";

beforeEach(async () => {
  // Ensure worker exists first (foreign key). Column names match
  // migration 007: organization_id (not org_id), user_id (not owner_id).
  // registered_at replaces created_at.
  await sqlExec(`
    INSERT INTO workers (id, name, display_name, hostname, endpoint, version,
                         capabilities, status, worker_token, registered_at,
                         approved_at, approved_by, user_id, organization_id,
                         protocol_version, applied_at)
    VALUES ('seed-test-wk-01', 'Seed Test Worker', 'Seed Test Worker',
            'test.local', 'http://test:21000', '0.0.0',
            '{}', 'online', 'seed-test-token', NOW(),
            NOW(), 'u_admin', 'u_admin', 'org_dsi',
            1, NOW())
    ON CONFLICT (id) DO NOTHING
  `);
  // Then load backups
  const sql = readFileSync("tests/fixtures/seed-backups.sql", "utf8");
  await sqlExec(sql);
});

afterEach(async () => {
  await sqlExec(`DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%'`);
  await sqlExec(`DELETE FROM workers WHERE id = 'seed-test-wk-01'`);
});
```
```

- [ ] **Step 4: Verify the SQL runs cleanly**

```bash
# First ensure the test worker exists. Column names match migration 007:
# organization_id (not org_id), user_id (not owner_id), registered_at
# (not created_at).
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
INSERT INTO workers (id, name, display_name, hostname, endpoint, version,
                     capabilities, status, worker_token, registered_at,
                     approved_at, approved_by, user_id, organization_id,
                     protocol_version, applied_at)
VALUES ('seed-test-wk-01', 'Seed Test Worker', 'Seed Test Worker',
        'test.local', 'http://test:21000', '0.0.0',
        '{}', 'online', 'seed-test-token', NOW(),
        NOW(), 'u_admin', 'u_admin', 'org_dsi',
        1, NOW())
ON CONFLICT (id) DO NOTHING;
"

# Then run the fixture
psql -h localhost -U deepanalyze -d deepanalyze_hub -f tests/fixtures/seed-backups.sql

# Verify
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
SELECT id, status, expires_at < NOW() AS expired FROM worker_backups
  WHERE id LIKE 'seed-test-bk-%' ORDER BY id;
"
```
Expected: 8 rows, mixed statuses.

If any INSERT fails (constraint violation, missing column), check migrations are up-to-date: `bun run db:migrate`.

- [ ] **Step 5: Cleanup test data**

```bash
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%';
DELETE FROM workers WHERE id = 'seed-test-wk-01';
"
```

- [ ] **Step 6: Commit**

```bash
git add tests/fixtures/seed-backups.sql tests/fixtures/README.md
git commit -m "$(cat <<'EOF'
test(infra): add seed-backups.sql fixture with 8 status variants

8 worker_backups rows covering all 6 statuses (created, verified,
restored, failed, expired, deletion_failed), including:
- verified-not-expired (keep)
- verified-expired (cleanup target)
- failed-expired (cleanup target)
- deletion_failed (retry target)
- expired (already cleaned)
- created (not cleanup target regardless of expiry)
- restored (audit retention)

Idempotent via DELETE WHERE id LIKE 'seed-test-bk-%' + BEGIN/COMMIT.
Includes tests/fixtures/README.md documenting usage and conventions.

Refs spec 2026-07-05-comprehensive-test-design.md §D4.2

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 7: seed-modules.json Fixture

**Files:**
- Create: `tests/fixtures/seed-modules.json`

**Interfaces:**
- Produces: JSON fixture with 7 module states for DA T21 tests. Loaded by B3/B4 tests (cross-repo, but the fixture lives in Hub because the test orchestration lives there).

- [ ] **Step 1: Confirm DA module shape**

Inspect existing DA module code to learn the JSON shape:

```bash
grep -rn "module_states\|probeType" /mnt/d/code/deepanalyze/deepanalyze/src/services/modules/ 2>/dev/null | head -20
```

If you find a TypeScript interface, use its exact shape. Otherwise use this canonical schema (which matches the spec):

```typescript
interface ModuleState {
  moduleId: string;        // e.g. "ollama-local"
  displayName: string;     // "Ollama Local"
  category: "llm" | "asr" | "ocr" | "parsing" | "vlm";
  state: "not_installed" | "installing" | "installed" | "error";
  probeType: "ollama" | "minerU-local" | "minerU-remote" | "glm-ocr" | "docling" | "whisper" | "paddle-ocr-vl";
  lastProbeAt: string | null;       // ISO timestamp
  lastProbeHealthy: boolean | null;
  endpoint?: string;
  version?: string;
  errorMessage?: string;
}
```

- [ ] **Step 2: Write the fixture**

Create `tests/fixtures/seed-modules.json`:

```json
[
  {
    "moduleId": "ollama-local",
    "displayName": "Ollama Local",
    "category": "llm",
    "state": "installed",
    "probeType": "ollama",
    "lastProbeAt": "2026-07-05T10:00:00.000Z",
    "lastProbeHealthy": true,
    "endpoint": "http://localhost:11434",
    "version": "0.1.30"
  },
  {
    "moduleId": "mineru-local",
    "displayName": "MinerU Local",
    "category": "parsing",
    "state": "installed",
    "probeType": "minerU-local",
    "lastProbeAt": "2026-07-05T10:00:00.000Z",
    "lastProbeHealthy": true,
    "endpoint": "http://localhost:8501",
    "version": "0.1.0"
  },
  {
    "moduleId": "mineru-remote",
    "displayName": "MinerU Remote",
    "category": "parsing",
    "state": "installed",
    "probeType": "minerU-remote",
    "lastProbeAt": "2026-07-05T10:00:00.000Z",
    "lastProbeHealthy": false,
    "endpoint": "https://mineru.example.com",
    "errorMessage": "connection timeout"
  },
  {
    "moduleId": "glm-ocr",
    "displayName": "GLM-OCR",
    "category": "ocr",
    "state": "installing",
    "probeType": "glm-ocr",
    "lastProbeAt": null,
    "lastProbeHealthy": null,
    "endpoint": null
  },
  {
    "moduleId": "docling-remote",
    "displayName": "Docling Remote",
    "category": "parsing",
    "state": "installed",
    "probeType": "docling",
    "lastProbeAt": "2026-07-05T10:00:00.000Z",
    "lastProbeHealthy": true,
    "endpoint": "https://docling.example.com"
  },
  {
    "moduleId": "whisper-local",
    "displayName": "Whisper Local",
    "category": "asr",
    "state": "not_installed",
    "probeType": "whisper",
    "lastProbeAt": null,
    "lastProbeHealthy": null
  },
  {
    "moduleId": "paddle-ocr-vl",
    "displayName": "PaddleOCR-VL",
    "category": "vlm",
    "state": "error",
    "probeType": "paddle-ocr-vl",
    "lastProbeAt": "2026-07-05T09:00:00.000Z",
    "lastProbeHealthy": false,
    "errorMessage": "missing GPU"
  }
]
```

- [ ] **Step 3: Validate JSON syntax**

```bash
node -e "console.log(require('./tests/fixtures/seed-modules.json').length + ' modules')"
```
Expected: `7 modules`.

If syntax error, fix the JSON.

- [ ] **Step 4: Update README**

Append to `tests/fixtures/README.md` under "Files" table — the row is already there from Task 6. Add a "Schema" subsection:

```markdown
## seed-modules.json Schema

Each row represents a DA module state. Used by B3 (probe) and B4 (lifecycle) tests via:

```typescript
import modules from "../../tests/fixtures/seed-modules.json";
// Mock the DA /api/modules endpoint to return this shape
```

Fields: `moduleId`, `displayName`, `category` (llm/asr/ocr/parsing/vlm), `state`
(not_installed/installing/installed/error), `probeType` (matches B3.2 list),
`lastProbeAt`, `lastProbeHealthy`, optional `endpoint`/`version`/`errorMessage`.
```

- [ ] **Step 5: Commit**

```bash
git add tests/fixtures/seed-modules.json tests/fixtures/README.md
git commit -m "$(cat <<'EOF'
test(infra): add seed-modules.json fixture for DA module states

7 module_state rows covering: ollama (installed), mineru-local
(installed), mineru-remote (installed-unhealthy), glm-ocr (installing),
docling-remote (installed), whisper (not_installed), paddle-ocr-vl
(error). Used by B3/B4 tests when mocking DA /api/modules endpoint.

Refs spec 2026-07-05-comprehensive-test-design.md §D4.3

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 8: seed-test-host-server Script

**Files:**
- Create: `scripts/seed-test-host-server.ts`

**Interfaces:**
- Produces: A standalone script that inserts a `host_servers` row pointing to the local machine (`ssh_target_host=localhost`, port 22) for use by A5 live B-mode smoke tests.
- Reads: `~/.ssh/id_ed25519` (or env `TEST_SSH_PRIVATE_KEY_PATH`) for the private key, encrypts via the existing `src/core/crypto.ts` `encryptString()` helper (matches what `routes/workers.ts:438` uses for `ssh_key_encrypted`).
- Idempotent: deletes `seed-test-host-local` first.

- [ ] **Step 1: Inspect encryption helper**

```bash
grep -nE "export function encrypt" src/core/crypto.ts
```
Expected: `export function encryptString(plaintext: string): string` — single-arg, single-string return. Format is `base64(iv[12] | authTag[16] | ciphertext)` — no separate salt.

Confirm by reading `src/core/crypto.ts` — the salt column in `host_servers` is unused (always NULL).

- [ ] **Step 2: Confirm the production INSERT pattern**

```bash
grep -A 8 "INSERT INTO host_servers" src/domain/host-server.ts | head -15
```
Note: production passes `ssh_key_salt ?? null` — we will pass `null` explicitly.

- [ ] **Step 3: Write the seed script**

Create `scripts/seed-test-host-server.ts`:

```typescript
/**
 * Seed a host_servers row pointing to the local machine, for use by
 * A5 live B-mode smoke tests.
 *
 * Idempotent: deletes seed-test-host-local first.
 * Requires: ~/.ssh/id_ed25519 (or TEST_SSH_PRIVATE_KEY_PATH) readable,
 *           and sshd running on localhost:22.
 *
 * Usage:
 *   bun run scripts/seed-test-host-server.ts
 *
 * Env:
 *   TEST_SSH_PRIVATE_KEY_PATH  override path to private key
 *                              (default: ~/.ssh/id_ed25519)
 *   HUB_DATA_KEY               encryption key (must match runtime;
 *                              falls back to HUB_CONFIG.auth.jwtSecret)
 */

import { query, closePool } from "../src/store/pg.ts";
import { encryptString } from "../src/core/crypto.ts";
import { readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";

const HOST_ID = "seed-test-host-local";
const HOSTNAME = "test-host-local";

async function main(): Promise<void> {
  if (process.env.NODE_ENV === "production") {
    console.error("❌ seed script refused in production environment");
    process.exit(1);
  }

  const keyPath = process.env.TEST_SSH_PRIVATE_KEY_PATH
    ?? join(homedir(), ".ssh", "id_ed25519");

  let privateKeyPem: string;
  try {
    privateKeyPem = readFileSync(keyPath, "utf8");
  } catch (e) {
    console.error(`❌ Cannot read SSH private key at ${keyPath}`);
    console.error(`   Set TEST_SSH_PRIVATE_KEY_PATH to override.`);
    process.exit(2);
  }

  console.log(`🔐 Encrypting private key from ${keyPath}...`);
  // encryptString returns base64(iv[12] | authTag[16] | ciphertext) — matches
  // what production routes/workers.ts:438 stores in ssh_key_encrypted.
  const encrypted = encryptString(privateKeyPem);

  console.log(`🗑  Cleaning up old ${HOST_ID}...`);
  await query(`DELETE FROM host_servers WHERE id = $1`, [HOST_ID]);

  console.log(`🌱 Inserting ${HOST_ID}...`);
  await query(
    `INSERT INTO host_servers (
      id, hostname, ssh_target_host, ssh_target_port, ssh_user,
      ssh_key_encrypted, ssh_key_salt,
      port_range_start, port_range_end, port_block_size,
      cpu_cores, memory_gb, gpu_count, status, labels, notes
    ) VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14, $15, $16)`,
    [
      HOST_ID,
      HOSTNAME,
      "localhost",
      22,
      process.env.USER ?? "root",
      encrypted,
      null,  // ssh_key_salt — unused in current crypto.ts impl (iv bundled in ciphertext)
      22000, // Use port range 22000-22099 to avoid clashing with prod 21000-21099
      22099,
      10,
      8,    // cpu_cores
      32,   // memory_gb
      0,    // gpu_count
      "active",
      JSON.stringify({ "test-source": "seed-test-host-server", "purpose": "live-b-mode-smoke" }),
      "Test host pointing at localhost for A5 smoke tests. Auto-seeded.",
    ],
  );

  console.log(`✅ Inserted ${HOST_ID} (port range 22000-22099)`);
  console.log(`   To verify: psql -c "SELECT id, hostname, status FROM host_servers WHERE id='${HOST_ID}'"`);

  await closePool();
}

main().catch((e) => {
  console.error("❌ seed-test-host-server failed:", e);
  process.exit(3);
});
```

- [ ] **Step 4: Verify the script runs**

```bash
# Verify sshd is reachable
ssh -o BatchMode=yes -o ConnectTimeout=3 localhost echo ok || echo "ssh not reachable — will skip Step 5 verification"

# Run the seed
bun run scripts/seed-test-host-server.ts
```
Expected: `✅ Inserted seed-test-host-local (port range 22000-22099)`.

If `encryptString` import fails or signature mismatches, fix the import in the script (expected signature: `encryptString(plaintext: string): string` from `src/core/crypto.ts`).

- [ ] **Step 5: Verify the row works**

```bash
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
SELECT id, hostname, ssh_target_host, ssh_target_port, ssh_user, status
FROM host_servers WHERE id = 'seed-test-host-local';
"
```
Expected: 1 row with `localhost:22`, status `active`.

If `encryptString` requires `HUB_DATA_KEY` env var, set it before running and document in the script's header comment (it falls back to `HUB_CONFIG.auth.jwtSecret` if unset).

- [ ] **Step 6: Cleanup test (optional verification of idempotency)**

```bash
# Run twice — should succeed both times
bun run scripts/seed-test-host-server.ts
bun run scripts/seed-test-host-server.ts

# Confirm only 1 row
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
SELECT COUNT(*) FROM host_servers WHERE id = 'seed-test-host-local';
"
```
Expected: count = 1.

- [ ] **Step 7: Commit**

```bash
git add scripts/seed-test-host-server.ts
git commit -m "$(cat <<'EOF'
test(infra): add seed-test-host-server script for A5 live B-mode

Inserts host_servers row 'seed-test-host-local' pointing at localhost:22
with the user's ~/.ssh/id_ed25519 encrypted and stored. Uses port range
22000-22099 to avoid clashing with production 21000-21099.

Idempotent via DELETE-then-INSERT. Used by A5 live B-mode smoke tests
(A5 deployWorkerStack full lifecycle) and A4.4 host servers screenshots.

Refs spec 2026-07-05-comprehensive-test-design.md §D4.1, §A5

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 9: Extend global-teardown.ts with Cleanup Hooks

**Files:**
- Modify: `tests/e2e/global-teardown.ts`
- Modify: `tests/e2e/fixtures.ts` (add `cleanupSeedTestData` helper)

**Interfaces:**
- Produces: extended teardown that sweeps `seed-test-*` rows from `worker_backups`, `workers`, `host_servers`, plus any leftover `da-app-test-*` / `da-pg-test-*` / `da-net-test-*` Docker resources (defensive; only attempts if Docker socket accessible).

- [ ] **Step 1: Add `cleanupSeedTestData` to `fixtures.ts`**

Open `tests/e2e/fixtures.ts` and add this near other cleanup helpers (after `cleanupTestSkillPackages`):

```typescript
// ─── Cleanup: seed-test-* rows across tables ────────────────────────
export async function cleanupSeedTestData(): Promise<{ rows: number; docker: string[] }> {
  // Delete in dependency order (worker_backups → workers → host_servers)
  const bkRows = await sqlExec(
    `DELETE FROM worker_backups WHERE id LIKE 'seed-test-bk-%' RETURNING id`
  );
  const wRows = await sqlExec(
    `DELETE FROM workers WHERE id LIKE 'seed-test-%' RETURNING id`
  );
  const hRows = await sqlExec(
    `DELETE FROM host_servers WHERE id LIKE 'seed-test-%' RETURNING id`
  );

  // Defensive Docker cleanup — only if docker CLI available and socket accessible
  const dockerErrors: string[] = [];
  try {
    const { execSync } = await import("node:child_process");
    // Quick reachability check (suppresses stderr)
    execSync("docker info >/dev/null 2>&1", { stdio: "ignore" });

    // Remove any leftover test containers (best-effort)
    for (const pattern of ["da-app-test-", "da-pg-test-"]) {
      try {
        const list = execSync(
          `docker ps -a --filter "name=${pattern}" --format "{{.Names}}"`,
          { encoding: "utf8", stdio: ["pipe", "pipe", "ignore"] },
        ).trim();
        if (list) {
          execSync(`docker rm -f ${list.split("\n").join(" ")}`, { stdio: "ignore" });
        }
      } catch (e) {
        dockerErrors.push(`${pattern}: ${(e as Error).message}`);
      }
    }
    // Remove test networks
    try {
      const nets = execSync(
        `docker network ls --filter "name=da-net-test-" --format "{{.Name}}"`,
        { encoding: "utf8", stdio: ["pipe", "pipe", "ignore"] },
      ).trim();
      if (nets) {
        execSync(`docker network rm ${nets.split("\n").join(" ")}`, { stdio: "ignore" });
      }
    } catch (e) {
      dockerErrors.push(`network: ${(e as Error).message}`);
    }
  } catch {
    // Docker not available — skip silently
  }

  return { rows: bkRows.length + wRows.length + hRows.length, docker: dockerErrors };
}
```

- [ ] **Step 2: Update `global-teardown.ts` to call new cleanup**

In `tests/e2e/global-teardown.ts`, add import and call:

```typescript
import {
  sqlExec,
  cleanupTestSkills,
  cleanupTestSkillPackages,
  cleanupSeedTestData,  // NEW
  closePool,
} from "./fixtures.js";

// ... existing cleanup ...

// NEW: sweep seed-test-* rows from all tables + Docker test resources
const seedCleanup = await cleanupSeedTestData();
console.log(
  `[e2e global-teardown] removed ${seedCleanup.rows} seed-test-* row(s)`
);
if (seedCleanup.docker.length > 0) {
  console.log(
    `[e2e global-teardown] docker cleanup errors (non-fatal): ${seedCleanup.docker.length}`
  );
}
```

- [ ] **Step 3: Verify teardown still runs cleanly**

```bash
# Run any e2e spec to trigger global-teardown
bun run test:e2e -- tests/e2e/navigation.spec.ts 2>&1 | tail -20
```
Expected: global-teardown logs show `removed N seed-test-* row(s)` (N likely 0 if no prior seed run).

No errors. If errors, fix the cleanup helper.

- [ ] **Step 4: Test the helper directly**

```bash
# Manually insert some seed-test rows, run teardown, verify cleanup
psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
INSERT INTO host_servers (id, hostname, ssh_target_host, ssh_user, status)
VALUES ('seed-test-cleanup-verify', 'verify', 'localhost', 'root', 'active')
ON CONFLICT (id) DO NOTHING;
"

bun run test:e2e -- tests/e2e/navigation.spec.ts 2>&1 | grep "seed-test"

psql -h localhost -U deepanalyze -d deepanalyze_hub -c "
SELECT id FROM host_servers WHERE id = 'seed-test-cleanup-verify';
"
```
Expected: final SELECT returns 0 rows.

- [ ] **Step 5: Commit**

```bash
git add tests/e2e/fixtures.ts tests/e2e/global-teardown.ts
git commit -m "$(cat <<'EOF'
test(infra): extend global-teardown with seed-test-* + Docker cleanup

cleanupSeedTestData() helper deletes seed-test-* rows from
worker_backups / workers / host_servers in dependency order, then
best-effort removes leftover da-app-test-* / da-pg-test-* containers
and da-net-test-* networks (silently skips if Docker unavailable).

global-teardown now invokes this after existing skill/package sweeps.

Refs spec 2026-07-05-comprehensive-test-design.md §D4.4

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Task 10: package.json Scripts + Spec README

**Files:**
- Modify: `package.json` (add `test`, `test:slow`, `test:e2e-tier`, `test:all`, `test:unit` scripts)
- Create: `docs/superpowers/specs/2026-07-05-comprehensive-test/README.md`

- [ ] **Step 1: Create small aggregate-vision entrypoint**

Create `scripts/aggregate-vision.ts`:

```typescript
/**
 * Regenerate vision-reports/index.md + index.json from per-case reports.
 *
 * Usage:
 *   bun run scripts/aggregate-vision.ts
 *   bun run vision:aggregate  (npm script wrapper)
 */

import { aggregateReports } from "../tests/e2e/helpers/vision-verify.ts";

aggregateReports()
  .then(() => {
    console.log("✅ vision-reports/index.{md,json} regenerated");
    process.exit(0);
  })
  .catch((e) => {
    console.error("❌ aggregateReports failed:", e);
    process.exit(1);
  });
```

- [ ] **Step 2: Update `package.json` scripts**

Edit the `"scripts"` block in `package.json` to add test tier scripts (keeping existing `test:e2e*`):

```json
"scripts": {
  "dev": "bun run --watch src/main.ts",
  "start": "bun run src/main.ts",
  "db:migrate": "bun run src/store/migrate.ts",
  "typecheck": "tsc --noEmit",

  "test": "bun test",
  "test:unit": "bun test tests/domain tests/migrations tests/routes tests/scripts tests/helpers",
  "test:slow": "RUN_SLOW=1 bun test",
  "test:e2e-tier": "RUN_E2E_TIER=1 bun test",
  "test:all": "RUN_SLOW=1 RUN_E2E_TIER=1 bun test",

  "test:e2e": "playwright test --reporter=list",
  "test:e2e:ui": "playwright test --ui",
  "test:e2e:headed": "playwright test --headed",
  "test:e2e:slow": "RUN_SLOW=1 playwright test --reporter=list",
  "test:e2e:all": "RUN_SLOW=1 RUN_E2E_TIER=1 playwright test --reporter=list",

  "vision:aggregate": "bun run scripts/aggregate-vision.ts"
}
```

- [ ] **Step 3: Verify each script runs (smoke check)**

```bash
bun run test:unit 2>&1 | tail -3
bun run test -- tests/helpers/tiers.test.ts 2>&1 | tail -3
bun run typecheck 2>&1 | tail -3
```
Expected: each runs without "script not found" errors.

- [ ] **Step 4: Create the spec README**

Create `docs/superpowers/specs/2026-07-05-comprehensive-test/README.md`:

```markdown
# 综合 E2E 测试 — 入口文档

**Spec**: `docs/superpowers/specs/2026-07-05-comprehensive-test-design.md`
**Plan (Batch 1)**: `docs/superpowers/plans/2026-07-05-batch-1-test-infra.md`

## 测试层级

| 层级 | 触发方式 | 内容 |
|------|---------|------|
| Fast (L1+L2) | `bun test` | Hermetic unit + API integration (默认) |
| Slow (L4) | `bun run test:slow` | + Docker 镜像拉取 / 真实容器 lifecycle |
| E2E Tier (L1+L2 集成) | `bun run test:e2e-tier` | + 跨模块 bun 集成 |
| All | `bun run test:all` | 全部 bun 测试 |
| Playwright Fast | `bun run test:e2e` | 默认 e2e（排除 @slow @e2e-tier） |
| Playwright Slow | `bun run test:e2e:slow` | + @slow specs（live B-mode smoke） |
| Playwright All | `bun run test:e2e:all` | 全部 e2e |

## 模块索引

| Module | 内容 | 状态 |
|--------|------|------|
| A | Hub 多租户 + B-mode + 备份（58 cases + 18 shots） | Batch 3-4 |
| B | DA T21 多租户 + 模块化（50 cases + 25 shots） | Batch 5-6 |
| C | Hub↔DA 跨 repo 集成（30 cases + 10 shots） | Batch 8-9 |
| D | Cross-cutting（Minors + CI + 基础设施） | **Batch 1-2 (本批)** |

## 关键文件

- Tier markers: `tests/helpers/tiers.ts`、`tests/e2e/helpers/tiers.ts`
- Vision helper: `tests/e2e/helpers/vision-verify.ts` + `vision-types.ts`
- Fixtures: `tests/fixtures/seed-backups.sql`、`tests/fixtures/seed-modules.json`
- Seed scripts: `scripts/seed-realistic.ts`、`scripts/seed-test-host-server.ts`
- Cleanup: `tests/e2e/global-teardown.ts` (extends with seed-test-* sweep)

## Vision 验证

每个 L3+ 截图调用 `verifyScreenshot(page, name, expectations)`：
- 首选 GLM-4V（`BIGMODEL_API_KEY`）
- 备选 Claude（`ANTHROPIC_API_KEY`）
- 全部不可用 → skeleton（advisory pass）
- 报告：`vision-reports/<case>.json`、汇总 `vision-reports/index.md`
- 关闭：`VISION_DISABLED=1`

```bash
bun run vision:aggregate  # 重新生成 index.md / index.json
```

阈值：fail rate > 30% 触发 alarm flag（不阻塞 CI）。

## CI 集成（Batch 10 实现）

- `.github/workflows/regression.yml`:
  - push/PR：fast tier
  - `workflow_dispatch`：slow / e2e tier
  - artifact：`vision-reports/` + 失败截图

## 执行进度

参见 `.superpowers/sdd/progress.md` 的 Batch 进度记录。
```

- [ ] **Step 5: Commit**

```bash
git add package.json scripts/aggregate-vision.ts docs/superpowers/specs/2026-07-05-comprehensive-test/README.md
git commit -m "$(cat <<'EOF'
test(infra): add test tier npm scripts + comprehensive-test README

package.json adds: test, test:unit, test:slow, test:e2e-tier, test:all
(for bun tests) and test:e2e:slow, test:e2e:all (for Playwright). All
tier wrappers use RUN_SLOW / RUN_E2E_TIER env vars consumed by
tests/helpers/tiers.ts and playwright.config.ts grep filter.

vision:aggregate script regenerates vision-reports/index.{md,json}.

Spec README serves as entry point for the comprehensive-test effort:
layer table, module index, key files, vision verification usage.

Refs spec 2026-07-05-comprehensive-test-design.md §D2.2, §D5.4

Co-Authored-By: Claude Opus 4.6 <noreply@anthropic.com>
EOF
)"
```

---

## Self-Review Checklist (run after all tasks)

After completing Task 10, run this checklist inline (don't dispatch a subagent):

- [ ] **Spec coverage**: Every D2.2, D3.1, D3.2, D3.3, D3.4, D3.5, D4.1, D4.2, D4.3, D4.4 item from the spec maps to ≥1 task above. List any gap.
  - D2.2 tier markers → Task 1 (bun) + Task 2 (Playwright)
  - D3.1 vision helper → Task 3 (skeleton) + Task 4 (GLM-4V) + Task 5 (Claude + aggregator)
  - D3.2 expectations format → Task 3 types
  - D3.3 report generation → Task 5 aggregator
  - D3.4 threshold strategy → Task 5 alarm flag
  - D3.5 API choice → Task 4 + Task 5
  - D4.1 seed-test-host-server → Task 8
  - D4.2 seed-backups → Task 6
  - D4.3 seed-modules → Task 7
  - D4.4 cleanup hooks → Task 9

- [ ] **Placeholder scan**: Re-read every code block above. Any "TODO", "TBD", or "implement later"? Fix or remove.

- [ ] **Type consistency**: Verify `VerifyResult` shape matches across `vision-types.ts` (Task 3), `verifyWithGlm4V` (Task 4), and `verifyWithClaude` (Task 5) — `passed`, `reasons`, `rawResponse`, `provider`, `durationMs` fields all consistent.

- [ ] **Path consistency**: All paths use forward-slash (Linux), all imports use `.ts` extension matching bun conventions, all fixture IDs use `seed-test-*` prefix.

If any check fails, fix inline and re-run.

---

## Acceptance for Batch 1

1. `bun test tests/helpers tests/e2e/helpers` → all PASS
2. `bun run typecheck` → clean
3. `psql -h localhost -U deepanalyze -d deepanalyze_hub -f tests/fixtures/seed-backups.sql` → 8 rows inserted
4. `bun run scripts/seed-test-host-server.ts` → success, row visible in `host_servers`
5. `bun run test:e2e -- tests/e2e/tier-grep-sanity.spec.ts` → 1 ran, 2 skipped (default fast mode)
6. `RUN_SLOW=1 bun run test:e2e -- tests/e2e/tier-grep-sanity.spec.ts` → 2 ran, 1 skipped
7. After vision-verify tests run, `vision-reports/*.json` exists
8. `bun run vision:aggregate` produces `vision-reports/index.md` and `index.json`
9. No production code changes (only `tests/`, `scripts/`, `package.json`, `playwright.config.ts`)

If all pass, Batch 1 is complete and Batch 2 (deferred Minors fix) can start.
