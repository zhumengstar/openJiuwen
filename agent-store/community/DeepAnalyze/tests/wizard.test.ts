// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, test, expect, vi, beforeAll, beforeEach, afterEach } from "vitest";
import { detectEnvironment } from "../src/setup/environment.js";
import { runWizard, isSetupComplete } from "../src/setup/wizard.js";

describe("detectEnvironment", () => {
  test("returns cpu/memory/disk", async () => {
    const r = await detectEnvironment();
    expect(r.cpu.cores).toBeGreaterThan(0);
    expect(r.memory.totalGb).toBeGreaterThan(0);
    expect(r.disk.availableGb).toBeGreaterThanOrEqual(0);
  });

  test("existing models is array", async () => {
    const r = await detectEnvironment();
    expect(Array.isArray(r.existingModels)).toBe(true);
  });

  test("network report has required fields", async () => {
    const r = await detectEnvironment();
    expect(typeof r.network.huggingFace).toBe("boolean");
    expect(typeof r.network.hfMirror).toBe("boolean");
  });

  test("gpu report has available flag", async () => {
    const r = await detectEnvironment();
    expect(typeof r.gpu.available).toBe("boolean");
  });

  test("hfCacheHits is array", async () => {
    const r = await detectEnvironment();
    expect(Array.isArray(r.hfCacheHits)).toBe(true);
  });
});

describe("runWizard", () => {
  test("personal + none mode", () => {
    const r = runWizard({
      environment: {} as any,
      mode: "personal", authChoice: "none",
      modelStrategy: "all_cloud", modelSource: "auto",
      providerKeys: {},
    });
    expect(r.configYaml).toContain("source: auto");
    expect(r.envVars.DA_AUTH_MODE).toBe("none");
  });

  test("enterprise worker mode", () => {
    const r = runWizard({
      environment: {} as any,
      mode: "enterprise_worker",
      modelStrategy: "all_local", modelSource: "enterprise",
      hubUrl: "https://hub.corp.com", joinToken: "djt_xxx",
      providerKeys: {},
    });
    expect(r.envVars.DA_AUTH_MODE).toBe("hub");
    expect(r.envVars.DA_HUB_URL).toBe("https://hub.corp.com");
  });

  test("local mode", () => {
    const r = runWizard({
      environment: {} as any,
      mode: "personal", authChoice: "local",
      adminUsername: "admin", adminPassword: "test123",
      modelStrategy: "hybrid", modelSource: "hf_mirror",
      providerKeys: { openrouter: "sk-xxx" },
    });
    expect(r.envVars.DA_AUTH_MODE).toBe("local");
    expect(r.configYaml).toContain("openrouter: sk-xxx");
  });
});

// ===========================================================================
// G3: web-wizard-routes HTTP tests (appended)
// ===========================================================================
// Note: detectEnvironment, runWizard, isSetupComplete already imported above.
// We only add new imports here (saveConfig was not imported at top of file).

import { createSetupRoutes } from "../src/setup/web-wizard-routes.js";
import { saveConfig } from "../src/setup/wizard.js";
import { hashPassword } from "../src/services/auth/local-idp.js";
import { getRepos } from "../src/store/repos/index.js";
import { downloadModel } from "../src/services/model-downloader.js";

vi.mock("../src/setup/environment.js", () => ({
  detectEnvironment: vi.fn(async () => ({
    cpu: { cores: 8, model: "test" },
    memory: { totalGb: 16, availableGb: 8 },
    disk: { totalGb: 512, availableGb: 256 },
    gpu: { available: false, name: null },
    network: { huggingFace: true, hfMirror: false },
    existingModels: [],
    hfCacheHits: [],
  })),
}));

vi.mock("../src/setup/wizard.js", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../src/setup/wizard.js")>();
  return {
    ...actual,
    // Wrap runWizard in a vi.fn that delegates to the real implementation
    // so G1/G2 tests still exercise real logic while G3 can assert it was called.
    runWizard: vi.fn(actual.runWizard),
    // saveConfig / isSetupComplete are fully mocked (side effects / file checks).
    saveConfig: vi.fn(async () => {}),
    isSetupComplete: vi.fn(() => false),
  };
});

vi.mock("../src/services/auth/local-idp.js", () => ({
  hashPassword: vi.fn(async (plain: string) => `hashed-${plain}`),
}));

vi.mock("../src/store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({
    settings: {
      get: vi.fn(async () => null),
      set: vi.fn(async () => {}),
    },
  })),
}));

vi.mock("../src/services/model-downloader.js", () => ({
  downloadModel: vi.fn(async () => {}),
}));

describe("setup routes", () => {
  let app: ReturnType<typeof createSetupRoutes>;
  // Shared mock objects so both the route handler and the test assertions
  // reference the same vi.fn instances.
  let settingsSetMock: ReturnType<typeof vi.fn>;
  let settingsGetMock: ReturnType<typeof vi.fn>;

  beforeAll(() => {
    app = createSetupRoutes();
  });

  beforeEach(() => {
    vi.clearAllMocks();
    // Restore mock implementations that clearAllMocks wipes
    vi.mocked(isSetupComplete).mockReturnValue(false);
    settingsSetMock = vi.fn(async () => {});
    settingsGetMock = vi.fn(async () => null);
    // Return the SAME settings object instance on every getRepos() call so
    // assertions on settings.set reflect calls made inside the route handler.
    vi.mocked(getRepos).mockImplementation(async () => ({
      settings: {
        get: settingsGetMock,
        set: settingsSetMock,
      },
    }) as any);
    vi.mocked(hashPassword).mockImplementation(async (plain: string) => `hashed-${plain}`);
  });

  test("GET /state returns complete flag", async () => {
    vi.mocked(isSetupComplete).mockReturnValue(false);
    const res = await app.request("/state");
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body).toEqual({ complete: false });
  });

  test("GET /state returns true when setup complete", async () => {
    vi.mocked(isSetupComplete).mockReturnValue(true);
    const res = await app.request("/state");
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body).toEqual({ complete: true });
  });

  test("GET /environment returns detection result", async () => {
    const res = await app.request("/environment");
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.cpu.cores).toBe(8);
    expect(body.network.huggingFace).toBe(true);
    expect(detectEnvironment).toHaveBeenCalled();
  });

  test("POST /complete rejects when already complete", async () => {
    vi.mocked(isSetupComplete).mockReturnValue(true);
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "personal", authChoice: "none",
        modelStrategy: "all_cloud", modelSource: "auto",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(409);
  });

  test("POST /complete with personal/none applies config", async () => {
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "personal", authChoice: "none",
        modelStrategy: "all_cloud", modelSource: "auto",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.ok).toBe(true);
    expect(body.envVars.DA_AUTH_MODE).toBe("none");
    expect(runWizard).toHaveBeenCalled();
    expect(saveConfig).toHaveBeenCalled();
    // local admin account NOT created (authChoice is none)
    expect(hashPassword).not.toHaveBeenCalled();
  });

  test("POST /complete with personal/local creates admin", async () => {
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "personal", authChoice: "local",
        adminUsername: "admin", adminPassword: "secret123",
        modelStrategy: "hybrid", modelSource: "hf_mirror",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(200);
    expect(hashPassword).toHaveBeenCalledWith("secret123");
    expect(settingsSetMock).toHaveBeenCalledWith(
      "auth",
      JSON.stringify({ mode: "local", username: "admin", passwordHash: "hashed-secret123" }),
    );
  });

  test("POST /download triggers async download", async () => {
    const res = await app.request("/download", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ modelName: "bge-m3", source: "hf_mirror" }),
    });
    expect(res.status).toBe(202);
    const body = await res.json();
    expect(body.ok).toBe(true);
    expect(downloadModel).toHaveBeenCalled();
  });

  // B5.1: enterprise_worker completion path. Route should hand off to runWizard,
  // which emits DA_AUTH_MODE=hub + DA_HUB_URL + DA_JOIN_TOKEN in envVars.
  test("POST /complete with enterprise_worker returns hub envVars", async () => {
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "enterprise_worker",
        hubUrl: "https://hub.corp.example",
        joinToken: "djt_abc123",
        modelStrategy: "all_local",
        modelSource: "enterprise",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(200);
    const body = await res.json();
    expect(body.ok).toBe(true);
    expect(body.envVars.DA_AUTH_MODE).toBe("hub");
    expect(body.envVars.DA_HUB_URL).toBe("https://hub.corp.example");
    expect(body.envVars.DA_JOIN_TOKEN).toBe("djt_abc123");
    expect(runWizard).toHaveBeenCalled();
    expect(saveConfig).toHaveBeenCalled();
    // local admin account never created in enterprise_worker mode
    expect(hashPassword).not.toHaveBeenCalled();
  });

  // B5.1: validation rejects missing admin credentials.
  test("POST /complete with personal/local missing adminPassword returns 400", async () => {
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "personal",
        authChoice: "local",
        adminUsername: "admin",
        // adminPassword intentionally omitted
        modelStrategy: "hybrid",
        modelSource: "hf_mirror",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(400);
    const body = await res.json();
    expect(body.error).toBe("missing required fields");
    expect(body.fields).toEqual(expect.arrayContaining(["adminPassword"]));
    expect(hashPassword).not.toHaveBeenCalled();
    expect(settingsSetMock).not.toHaveBeenCalled();
  });

  // B5.1: enterprise_worker validation — both hubUrl and joinToken required.
  test("POST /complete with enterprise_worker missing hubUrl/joinToken returns 400", async () => {
    const res = await app.request("/complete", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({
        environment: {} as any,
        mode: "enterprise_worker",
        // hubUrl and joinToken intentionally omitted
        modelStrategy: "all_local",
        modelSource: "enterprise",
        providerKeys: {},
      }),
    });
    expect(res.status).toBe(400);
    const body = await res.json();
    expect(body.error).toBe("missing required fields");
    expect(body.fields).toEqual(expect.arrayContaining(["hubUrl", "joinToken"]));
    // Confirm no side effects fired.
    expect(runWizard).not.toHaveBeenCalled();
    expect(saveConfig).not.toHaveBeenCalled();
  });
});

// =============================================================================
// B5.1: Real-filesystem coverage of saveConfig + isSetupComplete sentinel.
// These tests must bypass the file-level vi.mock("../src/setup/wizard.js")
// declared above, so they dynamically import the real module via
// vi.importActual. Each test runs inside a mkdtempSync dir to isolate writes.
// =============================================================================

import { mkdtempSync, rmSync, writeFileSync, existsSync, readFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

describe("saveConfig + isSetupComplete (real fs)", () => {
  let tmpDir: string;
  let prevCwd: string;
  let prevConfigPath: string | undefined;
  let prevSetupFlag: string | undefined;
  // Real (un-mocked) implementations, loaded once per test.
  let realWizard: typeof import("../src/setup/wizard.js");

  beforeEach(async () => {
    tmpDir = mkdtempSync(join(tmpdir(), "da-wizard-fs-"));
    prevCwd = process.cwd();
    prevConfigPath = process.env.DA_CONFIG_PATH;
    prevSetupFlag = process.env.DA_SETUP_FLAG;
    process.chdir(tmpDir);
    // Pin both paths inside the temp dir so we never touch real repo data.
    process.env.DA_CONFIG_PATH = join(tmpDir, "data/config.yaml");
    process.env.DA_SETUP_FLAG = join(tmpDir, "data/setup-complete.flag");
    // Pre-create .env so saveConfig's append branch actually executes.
    writeFileSync(join(tmpDir, ".env"), "# existing\n");
    // Re-import the real module so saveConfig/isSetupComplete hit the disk.
    realWizard = await vi.importActual<typeof import("../src/setup/wizard.js")>(
      "../src/setup/wizard.js",
    );
  });

  afterEach(() => {
    process.chdir(prevCwd);
    if (prevConfigPath === undefined) delete process.env.DA_CONFIG_PATH;
    else process.env.DA_CONFIG_PATH = prevConfigPath;
    if (prevSetupFlag === undefined) delete process.env.DA_SETUP_FLAG;
    else process.env.DA_SETUP_FLAG = prevSetupFlag;
    rmSync(tmpDir, { recursive: true, force: true });
  });

  test("isSetupComplete false when sentinel missing", () => {
    expect(realWizard.isSetupComplete()).toBe(false);
  });

  test("saveConfig writes config.yaml, appends .env, sets sentinel", async () => {
    const result = realWizard.runWizard({
      environment: {} as any,
      mode: "personal",
      authChoice: "none",
      modelStrategy: "all_cloud",
      modelSource: "auto",
      providerKeys: {},
    });
    await realWizard.saveConfig(result);

    // Artifact 1: config.yaml at DA_CONFIG_PATH
    const configPath = process.env.DA_CONFIG_PATH!;
    expect(existsSync(configPath)).toBe(true);
    const yaml = readFileSync(configPath, "utf-8");
    expect(yaml).toContain("source: auto");
    expect(yaml).toContain("DeepAnalyze configuration");

    // Artifact 2: .env appended with wizard-generated vars
    const envPath = join(tmpDir, ".env");
    const envContent = readFileSync(envPath, "utf-8");
    expect(envContent).toContain("Setup wizard generated");
    expect(envContent).toContain("DA_AUTH_MODE=none");

    // Artifact 3: setup-complete sentinel flag at DA_SETUP_FLAG
    const flagPath = process.env.DA_SETUP_FLAG!;
    expect(existsSync(flagPath)).toBe(true);
    // Sentinel content is an ISO timestamp; just assert non-empty.
    expect(readFileSync(flagPath, "utf-8").trim().length).toBeGreaterThan(0);
  });

  test("isSetupComplete true after saveConfig runs", async () => {
    expect(realWizard.isSetupComplete()).toBe(false);
    const result = realWizard.runWizard({
      environment: {} as any,
      mode: "personal",
      authChoice: "none",
      modelStrategy: "all_cloud",
      modelSource: "auto",
      providerKeys: {},
    });
    await realWizard.saveConfig(result);
    expect(realWizard.isSetupComplete()).toBe(true);
  });
});
