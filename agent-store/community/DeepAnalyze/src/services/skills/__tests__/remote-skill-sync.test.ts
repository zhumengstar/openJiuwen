import { describe, it, expect, vi, afterEach } from "vitest";
import { RemoteSkillSyncWorker } from "../remote-skill-sync.js";

function fixture() {
  const query = vi.fn(async () => ({ rows: [], rowCount: 0 }));
  const reconcile = vi.fn(async () => ({
    status: "ok",
    rebuilt: 2,
    removed: 1,
    syncedAt: "2026-11-09T00:00:00.000Z",
  }));
  const worker = new RemoteSkillSyncWorker({ query, reconcile });
  return { worker, query, reconcile };
}

afterEach(() => {
  vi.useRealTimers();
});

describe("compatibility-mode skill reconciliation", () => {
  it("accepts the legacy response without a tenant revision and does not acknowledge state", async () => {
    const f = fixture();
    f.reconcile.mockResolvedValue({ status: "ok", rebuilt: 2, removed: 1 } as never);

    await expect(f.worker.reconcileTenant("tenant-a", ["synthetic"])).resolves.toEqual({
      status: "ok",
      mode: "compatibility",
      rebuilt: 2,
      removed: 1,
      executionVerified: false,
    });
    expect(f.reconcile).toHaveBeenCalledTimes(1);
    expect(f.query).not.toHaveBeenCalled();
    expect(f.worker.lastRequest("tenant-a")).toMatchObject({ status: "ok", executionVerified: false });
  });

  it("treats a missing appliedRevision as a successful request, not engine unreachability", async () => {
    const f = fixture();
    f.reconcile.mockResolvedValue({ status: "ok", syncedAt: "2026-11-09T00:00:00.000Z" } as never);

    const result = await f.worker.reconcileTenant("tenant-a", ["synthetic"]);
    expect(result).not.toHaveProperty("reason");
    expect(result).toMatchObject({
      status: "ok",
      executionVerified: false,
    });
  });

  it("does not retry after a rejected reconcile response", async () => {
    const f = fixture();
    f.reconcile.mockResolvedValue({ status: "pending" } as never);

    await expect(f.worker.reconcileTenant("tenant-a", ["synthetic"])).resolves.toEqual({
      status: "pending",
      mode: "compatibility",
      reason: "reconcile_rejected",
      executionVerified: false,
    });
    expect(f.reconcile).toHaveBeenCalledTimes(1);
    expect(f.query).not.toHaveBeenCalled();
  });

  it("reports a bounded network failure without changing skill_sync_state", async () => {
    const f = fixture();
    f.reconcile.mockRejectedValue(new Error("synthetic disconnect"));

    await expect(f.worker.reconcileTenant("tenant-a", ["synthetic"])).resolves.toEqual({
      status: "pending",
      mode: "compatibility",
      reason: "engine_unreachable",
      executionVerified: false,
    });
    expect(f.reconcile).toHaveBeenCalledTimes(1);
    expect(f.query).not.toHaveBeenCalled();
  });

  it("refuses an unnamed global reconcile", async () => {
    const f = fixture();
    await expect(f.worker.reconcileTenant("tenant-a")).resolves.toEqual({
      status: "pending",
      mode: "compatibility",
      reason: "global_reconcile_unsupported",
      executionVerified: false,
    });
    expect(f.reconcile).not.toHaveBeenCalled();
  });

  it("keeps background start and stop disabled", () => {
    vi.useFakeTimers();
    const f = fixture();
    f.worker.start();
    vi.advanceTimersByTime(5 * 60 * 1000);
    f.worker.stop();
    expect(f.reconcile).not.toHaveBeenCalled();
    expect(f.query).not.toHaveBeenCalled();
  });
});
