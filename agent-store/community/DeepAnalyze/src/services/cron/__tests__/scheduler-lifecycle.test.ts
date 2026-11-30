import { describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({ constructed: vi.fn(), start: vi.fn() }));
vi.mock("../scheduler.js", () => ({
  CronScheduler: class {
    constructor() { mocks.constructed(); }
    start() { mocks.start(); }
  },
}));

import { getCronScheduler, startCronScheduler } from "../scheduler-lifecycle.js";

describe("cron scheduler lifecycle", () => {
  it("reuses the boot scheduler for API callers", () => {
    expect(getCronScheduler()).toBeNull();
    const boot = startCronScheduler();
    const api = startCronScheduler();
    expect(api).toBe(boot);
    expect(getCronScheduler()).toBe(boot);
    expect(mocks.constructed).toHaveBeenCalledOnce();
  });
});
