// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：测试断言适配统一 logger

// tests/sync-from-hub.test.ts — T15 lock-aware selective sync unit tests.
//
// Mocks:
//   - getRepos (settings repo)
//   - query (config_versions table)
//   - bumpConfigVersion (hot-reload trigger)
//   - getPool (for PgModuleStatesRepo construction)
//   - PgModuleStatesRepo (module state reads/writes)
//
// The `fetcher` parameter on syncConfigFromHub avoids the need to mock HubClient.

import { describe, test, expect, vi, beforeEach, afterEach } from "vitest";
import {
  shouldApplyField,
  syncConfigFromHub,
  shouldAutoSyncOnFirstBuild,
  maybeAutoSyncOnStartup,
} from "../src/services/hub/sync-from-hub.js";
import { logErrorOutput, logInfo } from "../src/utils/logger.js";

// ─── Mocks ────────────────────────────────────────────────────────────────
// Note: vi.mock is hoisted; module paths must use `.js` extension per DA convention.

vi.mock("../src/store/repos/index.js", () => ({
  getRepos: vi.fn(),
}));
vi.mock("../src/store/pg.js", () => ({
  query: vi.fn(async () => ({ rows: [] })),
  getPool: vi.fn(async () => ({})),
}));
vi.mock("../src/models/router.js", () => ({
  bumpConfigVersion: vi.fn(),
}));

vi.mock("../src/utils/logger.js", () => ({
  logInfo: vi.fn(),
  logWarn: vi.fn(),
  logErrorOutput: vi.fn(),
  logDebug: vi.fn(),
  logError: vi.fn(),
}));

// Mock PgModuleStatesRepo so module-state tests don't need a real pool.
// Must be a class (constructor function), not an arrow function.
const mockModuleGet = vi.fn(async () => null);
const mockModuleUpsert = vi.fn(async (s: any) => s);
vi.mock("../src/store/repos/module-states.js", () => ({
  PgModuleStatesRepo: class {
    get = mockModuleGet;
    upsert = mockModuleUpsert;
  },
}));

import { getRepos } from "../src/store/repos/index.js";
import { query } from "../src/store/pg.js";

// ─── Helpers ──────────────────────────────────────────────────────────────

/** Build a fake settings repo with in-memory storage. */
function makeMockRepos(overrides: Record<string, any> = {}) {
  const store: Record<string, string | null> = { ...overrides };
  return {
    settings: {
      get: vi.fn(async (k: string) => store[k] ?? null),
      set: vi.fn(async (k: string, v: string) => {
        store[k] = v;
      }),
      saveProviderSettings: vi.fn(async (v: any) => {
        store["providers"] = JSON.stringify(v);
      }),
    },
  };
}

// ─── shouldApplyField ─────────────────────────────────────────────────────

describe("shouldApplyField", () => {
  test("locked field forces apply", () => {
    expect(shouldApplyField("providers", "local-val", "hub-val", ["providers"])).toBe(
      true,
    );
  });

  test("local null applies recommended", () => {
    expect(shouldApplyField("agentSettings", null, { x: 1 }, [])).toBe(true);
  });

  test("local non-null skips", () => {
    expect(shouldApplyField("hooks", [], [{ hook: 1 }], [])).toBe(false);
  });

  test("local null + locked still applies (locked wins)", () => {
    expect(shouldApplyField("mineruConfig", null, { x: 1 }, ["mineruConfig"])).toBe(
      true,
    );
  });
});

// ─── syncConfigFromHub ────────────────────────────────────────────────────

describe("syncConfigFromHub", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockModuleGet.mockReset();
    mockModuleUpsert.mockReset();
    mockModuleGet.mockResolvedValue(null);
    mockModuleUpsert.mockResolvedValue({});
  });

  test("applies empty fields from template", async () => {
    const repos = makeMockRepos(); // all empty
    (getRepos as any).mockResolvedValue(repos);

    const fetcher = async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      providers: { providers: [], defaults: {} },
      agentSettings: { temperature: 0.7 },
    });
    const result = await syncConfigFromHub(fetcher);
    expect(result.appliedFields).toContain("providers");
    expect(result.appliedFields).toContain("agentSettings");
    expect(result.skippedFields).toEqual([]);
  });

  test("skips fields that already have local values (non-locked)", async () => {
    const repos = makeMockRepos({
      providers: JSON.stringify({ providers: [], defaults: { main: "p1" } }),
      agent_settings: JSON.stringify({ temperature: 0.5 }),
    });
    (getRepos as any).mockResolvedValue(repos);

    const fetcher = async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      providers: { providers: [], defaults: { main: "p2" } },
      agentSettings: { temperature: 0.9 },
    });
    const result = await syncConfigFromHub(fetcher);
    expect(result.skippedFields).toContain("providers");
    expect(result.skippedFields).toContain("agentSettings");
    expect(result.appliedFields).toEqual([]);
  });

  test("locked fields force-apply even when local has value", async () => {
    const repos = makeMockRepos({
      agent_settings: JSON.stringify({ temperature: 0.5 }),
    });
    (getRepos as any).mockResolvedValue(repos);

    const fetcher = async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      agentSettings: { temperature: 0.99 },
      fieldLocks: { lockedPaths: ["agentSettings"] },
    });
    const result = await syncConfigFromHub(fetcher);
    expect(result.appliedFields).toContain("agentSettings");
  });

  test("null template returns empty result", async () => {
    const fetcher = async () => null;
    const result = await syncConfigFromHub(fetcher);
    expect(result.appliedFields).toEqual([]);
    expect(result.skippedFields).toEqual([]);
  });

  test("moduleStates: applies when local missing", async () => {
    const repos = makeMockRepos();
    (getRepos as any).mockResolvedValue(repos);
    mockModuleGet.mockResolvedValue(null);

    const fetcher = async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      moduleStates: {
        mineru: { status: "installed", mode: "remote", endpoint: "http://m:8705" },
      },
    });
    const result = await syncConfigFromHub(fetcher);
    expect(result.appliedFields).toContain("moduleStates.mineru");
    expect(mockModuleUpsert).toHaveBeenCalledWith(
      expect.objectContaining({
        moduleId: "mineru",
        remoteEndpoint: "http://m:8705",
      }),
    );
  });

  test("moduleStates: skips when local has installed module (non-locked)", async () => {
    const repos = makeMockRepos();
    (getRepos as any).mockResolvedValue(repos);
    mockModuleGet.mockResolvedValue({
      moduleId: "mineru",
      status: "installed",
      mode: "local",
      configVersion: 1,
    });

    const fetcher = async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      moduleStates: {
        mineru: { status: "installed", mode: "remote", endpoint: "http://m:8705" },
      },
    });
    const result = await syncConfigFromHub(fetcher);
    expect(result.skippedFields).toContain("moduleStates.mineru");
    expect(mockModuleUpsert).not.toHaveBeenCalled();
  });
});

// ─── shouldAutoSyncOnFirstBuild ───────────────────────────────────────────

describe("shouldAutoSyncOnFirstBuild", () => {
  const origAuthMode = process.env.DA_AUTH_MODE;

  beforeEach(() => {
    vi.clearAllMocks();
    // Default mock: empty result rows (no last_sync_at row found).
    (query as any).mockResolvedValue({ rows: [] });
  });

  afterEach(() => {
    // Restore DA_AUTH_MODE between tests.
    if (origAuthMode === undefined) {
      delete process.env.DA_AUTH_MODE;
    } else {
      process.env.DA_AUTH_MODE = origAuthMode;
    }
  });

  test("returns true when hub mode + never synced (row missing)", async () => {
    process.env.DA_AUTH_MODE = "hub";
    (query as any).mockResolvedValue({ rows: [] }); // no row → null
    expect(await shouldAutoSyncOnFirstBuild()).toBe(true);
  });

  test("returns false when not in hub auth mode", async () => {
    process.env.DA_AUTH_MODE = "local";
    expect(await shouldAutoSyncOnFirstBuild()).toBe(false);
  });

  test("returns false when already synced (last_hub_sync_at present)", async () => {
    process.env.DA_AUTH_MODE = "hub";
    (query as any).mockResolvedValue({
      rows: [{ last_hub_sync_at: "2026-07-01T00:00:00Z" }],
    });
    expect(await shouldAutoSyncOnFirstBuild()).toBe(false);
  });
});

// ─── maybeAutoSyncOnStartup ───────────────────────────────────────────────

describe("maybeAutoSyncOnStartup", () => {
  const origAuthMode = process.env.DA_AUTH_MODE;

  beforeEach(() => {
    vi.clearAllMocks();
    mockModuleGet.mockReset();
    mockModuleUpsert.mockReset();
    mockModuleGet.mockResolvedValue(null);
    mockModuleUpsert.mockResolvedValue({});
    (getRepos as any).mockResolvedValue(makeMockRepos());
    (query as any).mockResolvedValue({ rows: [] });
    // Clear any leaked global hub client between tests.
    delete (globalThis as any).__hubClient;
  });

  afterEach(() => {
    if (origAuthMode === undefined) {
      delete process.env.DA_AUTH_MODE;
    } else {
      process.env.DA_AUTH_MODE = origAuthMode;
    }
    delete (globalThis as any).__hubClient;
  });

  test("happy path: syncs when hub mode + first build + HubClient present", async () => {
    process.env.DA_AUTH_MODE = "hub";
    // shouldAutoSyncOnFirstBuild → true (empty rows, null last_sync)
    (query as any).mockResolvedValue({ rows: [] });

    const fetchMergedTemplate = vi.fn(async () => ({
      version: "v1",
      updatedAt: new Date().toISOString(),
      providers: { providers: [], defaults: {} },
    }));
    (globalThis as any).__hubClient = { fetchMergedTemplate };

    await maybeAutoSyncOnStartup();

    expect(fetchMergedTemplate).toHaveBeenCalledTimes(1);
    // syncConfigFromHub ran an UPDATE for last_hub_sync_at
    expect(query).toHaveBeenCalledWith(
      expect.stringContaining("UPDATE config_versions SET last_hub_sync_at"),
    );
  });

  test("no-op when HubClient not initialized (logs + returns early)", async () => {
    process.env.DA_AUTH_MODE = "hub";
    (query as any).mockResolvedValue({ rows: [] }); // first build = true
    // __hubClient intentionally undefined

    vi.mocked(logErrorOutput).mockClear();
    await maybeAutoSyncOnStartup();
    expect(logErrorOutput).toHaveBeenCalledWith(
      expect.stringContaining("HubClient not initialized"),
    );
  });
});

// ─── C3.1 / C3.2 — Config distribution + Skill assign/revoke ──────────────
//
// Batch 8 Task 3 additions. These tests cover the spec-mandated distribution
// flows end-to-end (hermetically):
//   C3.1: Hub posts new config → DA pulls on next sync → applies → persists
//   C3.2: Hub assigns skill → DA pulls via sync instruction → loads
//   C3.2: org_admin revokes skill → DA receives kill instruction → unloads
//
// SkillSyncInstruction is delivered via HeartbeatResponse.instructions in
// production (HubClient.heartbeat → applyInstructions → SyncHandler.handle).
// We test SyncHandler directly to keep the test hermetic and focused.

import { SyncHandler } from "../src/services/hub/sync-handler.js";
import type { SkillSyncInstruction } from "../src/services/hub/types.js";

describe("C3.1 Config distribution: Hub posts → DA pulls → applies → persists", () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockModuleGet.mockReset();
    mockModuleUpsert.mockReset();
    mockModuleGet.mockResolvedValue(null);
    mockModuleUpsert.mockResolvedValue({});
  });

  test("full lifecycle: new Hub config applied and last_hub_sync_at persisted", async () => {
    // DA has NO local values — sync should apply all Hub-provided fields.
    const repos = makeMockRepos();
    (getRepos as any).mockResolvedValue(repos);

    // Simulate "Hub posts new config" — fetcher returns a fresh template.
    const fetcher = async () => ({
      version: "v2026-07-05",
      updatedAt: "2026-07-05T12:00:00Z",
      providers: {
        providers: [
          {
            id: "p1",
            name: "HubProvider",
            type: "openai",
            endpoint: "https://api.example.com",
            apiKey: "sk-hub-managed",
            model: "gpt-4o",
            supportsToolUse: true,
            enabled: true,
          },
        ],
        defaults: { main: "p1" },
      },
      agentSettings: { temperature: 0.3 },
      mineruConfig: { default_backend: "pipeline" },
    });

    const result = await syncConfigFromHub(fetcher);

    // Verify each field was applied.
    expect(result.appliedFields).toContain("providers");
    expect(result.appliedFields).toContain("agentSettings");
    expect(result.appliedFields).toContain("mineruConfig");
    expect(result.skippedFields).toEqual([]);

    // Verify persistence — settings repo received the writes.
    expect(repos.settings.saveProviderSettings).toHaveBeenCalledTimes(1);
    expect(repos.settings.set).toHaveBeenCalledWith(
      "agent_settings",
      JSON.stringify({ temperature: 0.3 }),
    );
    expect(repos.settings.set).toHaveBeenCalledWith(
      "mineru_config",
      JSON.stringify({ default_backend: "pipeline" }),
    );

    // Verify last_hub_sync_at was bumped (spec §C3.1 "persists" requirement).
    expect(query).toHaveBeenCalledWith(
      expect.stringContaining("UPDATE config_versions SET last_hub_sync_at"),
    );

    // Verify hot-reload was triggered (bumpConfigVersion called for applied>0).
    const { bumpConfigVersion } = await import("../src/models/router.js");
    expect(bumpConfigVersion).toHaveBeenCalledTimes(1);
  });
});

// ─── In-memory agentSkill repo helper for C3.2 tests ──────────────────────

function makeMockAgentSkillRepo(existing: any[] = []) {
  const store: any[] = existing.map((s) => ({ ...s }));
  let nextId = 100;
  return {
    create: vi.fn(async (data: any) => {
      const rec = {
        id: String(++nextId),
        createdAt: new Date().toISOString(),
        updatedAt: new Date().toISOString(),
        isActive: data.isActive ?? true,
        ...data,
      };
      store.push(rec);
      return rec;
    }),
    get: vi.fn(async (id: string) => store.find((s) => s.id === id)),
    getByName: vi.fn(async (name: string) =>
      store.find((s) => s.name === name),
    ),
    getByNameAndSource: vi.fn(async (name: string, source: string) =>
      store.find((s) => s.name === name && s.source === source),
    ),
    listBySource: vi.fn(async (source: string) =>
      store.filter((s) => s.source === source),
    ),
    listByName: vi.fn(async (name: string) =>
      store.filter((s) => s.name === name),
    ),
    list: vi.fn(async () => [...store]),
    listActive: vi.fn(async () => store.filter((s) => s.isActive)),
    update: vi.fn(async (id: string, data: any) => {
      const idx = store.findIndex((s) => s.id === id);
      if (idx < 0) return undefined;
      store[idx] = { ...store[idx], ...data, updatedAt: new Date().toISOString() };
      return store[idx];
    }),
    delete: vi.fn(async (id: string) => {
      const idx = store.findIndex((s) => s.id === id);
      if (idx < 0) return false;
      store.splice(idx, 1);
      return true;
    }),
  };
}

describe("C3.2 Skill distribution: Hub assigns → DA pulls → loads", () => {
  test("sync instruction creates new local skill (source=hub)", async () => {
    const agentSkill = makeMockAgentSkillRepo([]);
    const handler = new SyncHandler({ agentSkill } as any);

    // Hub heartbeat response carries this instruction:
    const inst: SkillSyncInstruction = {
      action: "sync",
      package_id: "skill-financial-analyst",
      version: "1.2.0",
      content: "You are a financial analysis expert. Analyze data rigorously.",
      instruction_id: "inst-001",
    };

    await handler.handle(inst);

    // Skill should be loaded into local agent_skills with source='hub'.
    const created = await agentSkill.getByNameAndSource(
      "skill-financial-analyst",
      "hub",
    );
    expect(created).toBeDefined();
    expect(created?.prompt).toBe(
      "You are a financial analysis expert. Analyze data rigorously.",
    );
    expect(created?.isActive).toBe(true);
    expect(created?.version).toBe("1.2.0");
    expect(created?.source).toBe("hub");
    expect(created?.hubSlug).toBe("skill-financial-analyst");
  });

  test("sync instruction updates existing local skill (idempotent re-sync)", async () => {
    // Pre-existing skill (e.g. from previous sync)
    const agentSkill = makeMockAgentSkillRepo([
      {
        id: "42",
        name: "skill-financial-analyst",
        source: "hub",
        hubSlug: "skill-financial-analyst",
        prompt: "old prompt",
        version: "1.0.0",
        isActive: true,
      },
    ]);
    const handler = new SyncHandler({ agentSkill } as any);

    const inst: SkillSyncInstruction = {
      action: "sync",
      package_id: "skill-financial-analyst",
      version: "1.3.0",
      content: "Updated: now with multi-currency support.",
      instruction_id: "inst-002",
    };

    await handler.handle(inst);

    // Should update, not create a duplicate.
    expect(agentSkill.create).not.toHaveBeenCalled();
    expect(agentSkill.update).toHaveBeenCalledWith("42", expect.objectContaining({
      prompt: "Updated: now with multi-currency support.",
      version: "1.3.0",
      isActive: true,
    }));
  });
});

describe("C3.2 Skill revocation: org_admin revokes → DA unloads", () => {
  test("kill instruction marks local skill inactive (auditable soft-delete)", async () => {
    // Local skill exists from prior sync.
    const agentSkill = makeMockAgentSkillRepo([
      {
        id: "77",
        name: "skill-financial-analyst",
        source: "hub",
        hubSlug: "skill-financial-analyst",
        prompt: "some prompt",
        version: "1.2.0",
        isActive: true,
      },
    ]);
    const handler = new SyncHandler({ agentSkill } as any);

    // org_admin triggers revoke in Hub → next heartbeat returns a kill instruction.
    const killInst: SkillSyncInstruction = {
      action: "kill",
      package_id: "skill-financial-analyst",
      reason: "Revoked by org_admin: policy violation",
      instruction_id: "inst-revoke-001",
    };

    await handler.handle(killInst);

    // DA unloads: skill is marked isActive=false (NOT hard-deleted — preserves audit trail).
    expect(agentSkill.update).toHaveBeenCalledWith(
      "77",
      expect.objectContaining({ isActive: false }),
    );

    // Verify skill is no longer "loaded" for active use.
    const active = await agentSkill.listActive();
    expect(active).toEqual([]);

    // But the record persists (auditability per spec).
    const stillThere = await agentSkill.get("77");
    expect(stillThere).toBeDefined();
    expect(stillThere?.isActive).toBe(false);
  });

  test("kill instruction for non-existent skill is a no-op (graceful)", async () => {
    const agentSkill = makeMockAgentSkillRepo([]);
    const handler = new SyncHandler({ agentSkill } as any);

    const killInst: SkillSyncInstruction = {
      action: "kill",
      package_id: "skill-never-installed",
      instruction_id: "inst-revoke-002",
    };

    // Should NOT throw — Hub may issue kill for a skill DA never had.
    vi.mocked(logInfo).mockClear();
    await expect(handler.handle(killInst)).resolves.toBeUndefined();
    expect(agentSkill.update).not.toHaveBeenCalled();
    expect(logInfo).toHaveBeenCalledWith(
      expect.stringContaining("Kill target not found"),
    );
  });
});
