import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const state = vi.hoisted(() => ({ query: vi.fn() }));

vi.mock("../../../store/pg.js", () => ({ getPool: async () => ({ query: state.query }) }));

import { CronExecutionJournal } from "../execution-journal.js";
import { reportPlatformCronJobResult } from "../platform-pull.js";
import { CRON_RESULT_MAX_CHARS } from "../limits.js";

describe("cron execution journal bounded result", () => {
  beforeEach(() => {
    state.query.mockReset();
    state.query.mockResolvedValue({ rows: [{ occurrence_id: "occ-a" }] });
    vi.stubEnv("TOOL_PLATFORM_DELEGATION_SECRET", "a".repeat(64));
  });
  afterEach(() => { vi.unstubAllGlobals(); vi.unstubAllEnvs(); });

  it("persists the same bounded result that a retry will report", async () => {
    const journal = new CronExecutionJournal();
    const row = {
      occurrence_id: "occ-a", job_id: "job-a", tenant_id: "tenant-a", claim_token: "claim-a",
      claim_expires_at: new Date(), job: {} as any, stage: "running", session_id: null,
      task_id: null, engine_task_id: null, result: null, worker_token: "worker-a",
    } as any;
    const error = "错误".repeat(Math.ceil((CRON_RESULT_MAX_CHARS + 10) / 2));

    await journal.update(row, { stage: "completed", result: { state: "failed", error } });

    const [sql, values] = state.query.mock.calls[0] as unknown as [string, unknown[]];
    expect(sql).toContain("result=$5::jsonb");
    const persisted = JSON.parse(values[4] as string);
    expect(persisted.state).toBe("failed");
    expect(persisted.error.length).toBe(CRON_RESULT_MAX_CHARS);
    expect(persisted.error.endsWith("...[truncated at 1000000 chars]")).toBe(true);
    expect(row.result).toEqual(persisted);

    const http = vi.fn(async () => Response.json({ ok: true }));
    vi.stubGlobal("fetch", http);
    const receipt = { occurrenceId: "occ-a", claimToken: "claim-b", expiresAt: new Date().toISOString() };
    await reportPlatformCronJobResult("http://localhost:8080", "job-a", "tenant-a", row.result, receipt);
    const [, init] = http.mock.calls[0] as unknown as [string, RequestInit];
    const body = JSON.parse(init.body as string);
    expect(body).toEqual({ ...persisted, ...receipt });
    vi.unstubAllGlobals();
  });
});
