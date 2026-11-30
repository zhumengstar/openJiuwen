import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";
import { mkdtempSync, rmSync, mkdirSync, existsSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, resolve } from "node:path";
import { agentSkillRoutes } from "../agent-skills.js";
import { DEEPANALYZE_CONFIG } from "../../../core/config.js";

const mockReconcileSkills = vi.hoisted(() => vi.fn());
const mockSyncState = vi.hoisted(() => vi.fn());
const mockLastRequest = vi.hoisted(() => vi.fn());
const mockQuery = vi.hoisted(() => vi.fn());
const mockTenantAgentSkill = vi.hoisted(() => ({
  create: vi.fn(),
  get: vi.fn(),
  getByName: vi.fn(),
  update: vi.fn(),
  delete: vi.fn(),
  list: vi.fn(),
  listActive: vi.fn(),
}));

vi.mock("../../../services/skills/remote-skill-sync.js", () => ({
  getRemoteSkillSyncWorker: () => ({
    reconcileTenant: mockReconcileSkills,
    state: mockSyncState,
    lastRequest: mockLastRequest,
  }),
}));

vi.mock("../../../store/pg.js", () => ({
  query: mockQuery,
}));

vi.mock("../../../store/repos/index.js", () => ({
  getRepos: vi.fn(async () => ({
    agentSkill: mockTenantAgentSkill,
    forTenant: vi.fn(() => ({ agentSkill: mockTenantAgentSkill })),
  })),
}));

const WATERMARK = "2026-10-30T08:00:00.000Z";
const SKILL = {
  id: "skill-1",
  name: "Remote Sync Skill",
  description: "Skill used by remote sync tests",
  prompt: "Test",
  tools: [],
  modelRole: null,
  isActive: true,
  antiHallucinationLevel: null,
  pluginId: null,
  hubSlug: null,
  hubUrl: null,
  triggers: [],
  requires: null,
  tags: [],
  install: [],
  homepage: null,
  version: null,
  author: null,
  emoji: null,
  packageDir: null,
  packageFileCount: null,
  source: "manual",
  tenantId: "default-user",
  createdAt: "2026-10-30T07:00:00.000Z",
  updatedAt: "2026-10-30T07:00:00.000Z",
};

function jsonInit(method: string, body?: unknown): RequestInit {
  return {
    method,
    headers: { "Content-Type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  };
}

describe("agent skill routes remote sync", () => {

  let dataDirSpy: ReturnType<typeof vi.spyOn> | undefined;
  let tempDir: string | undefined;

  beforeEach(() => {
    vi.clearAllMocks();
    mockReconcileSkills.mockReset().mockResolvedValue({
      status: "ok",
      mode: "compatibility",
      executionVerified: false,
    });
    mockSyncState.mockResolvedValue({
      desired_generation: 2,
      applied_generation: 1,
      applied_revision: "legacy-revision",
    });
    mockLastRequest.mockReturnValue(undefined);
    mockQuery.mockResolvedValue({ rows: [{ watermark: new Date(WATERMARK) }] });
    mockTenantAgentSkill.create.mockImplementation(async (data: Record<string, unknown>) => ({
      ...SKILL,
      ...data,
    }));
    mockTenantAgentSkill.get.mockResolvedValue({ ...SKILL });
    mockTenantAgentSkill.getByName.mockResolvedValue(undefined);
    mockTenantAgentSkill.update.mockImplementation(async (_id: string, data: Record<string, unknown>) => ({
      ...SKILL,
      ...data,
    }));
    mockTenantAgentSkill.delete.mockResolvedValue(true);

  });

  afterEach(() => {

    dataDirSpy?.mockRestore();
    if (tempDir) {
      rmSync(tempDir, { recursive: true, force: true });
      tempDir = undefined;
    }
  });

  it("returns sync status after creating a skill in remote mode", async () => {
    mockReconcileSkills.mockResolvedValue({
      status: "ok",
      mode: "compatibility",
      rebuilt: 1,
      syncedAt: "2026-10-30T08:00:01.000Z",
      executionVerified: false,
    });

    const response = await agentSkillRoutes.request("/", jsonInit("POST", {
      name: "Remote Sync Skill",
      prompt: "Test",
    }));

    expect(response.status).toBe(201);
    const body = await response.json();
    expect(body).toMatchObject({
      name: "Remote Sync Skill",
      remoteSkillSync: {
        status: "ok",
        rebuilt: 1,
        syncedAt: "2026-10-30T08:00:01.000Z",
        executionVerified: false,
      },
    });
    expect(body.remoteSkillSync).not.toHaveProperty("appliedRevision");
    expect(mockReconcileSkills).toHaveBeenCalledWith("default-user", ["Remote Sync Skill"]);
  });

  it("exposes compatibility mode as unverified and marks history historical-only", async () => {
    const response = await agentSkillRoutes.request("/sync-state");

    expect(response.status).toBe(200);
    await expect(response.json()).resolves.toEqual({
      compatibilityMode: true,
      backgroundSyncEnabled: false,
      lastRequest: { status: "idle", executionVerified: false },
      executionVerified: false,
      historicalState: {
        desiredGeneration: "2",
        appliedGeneration: "1",
        appliedRevision: "legacy-revision",
        historicalOnly: true,
      },
    });
  });

  it("keeps the skill save successful when the engine is unreachable", async () => {
    mockReconcileSkills.mockRejectedValue(new Error("engine unavailable"));

    const response = await agentSkillRoutes.request("/", jsonInit("POST", {
      name: "Remote Sync Skill",
      prompt: "Test",
    }));

    expect(response.status).toBe(201);
    expect(await response.json()).toMatchObject({
      name: "Remote Sync Skill",
      remoteSkillSync: {
        status: "pending",
        reason: "engine_unreachable",
      },
    });
  });

  it("reconciles after a tools-only update", async () => {
    const response = await agentSkillRoutes.request("/skill-1", jsonInit("PUT", {
      tools: ["search"],
    }));

    expect(response.status).toBe(200);
    expect(mockReconcileSkills).toHaveBeenCalledTimes(1);
    expect(await response.json()).toHaveProperty("remoteSkillSync.status", "ok");
  });

  it("reconciles after a package upload", async () => {
    const root=resolve('.tmp-e2e/unit-skill-sync');
    mkdirSync(root,{recursive:true});
    tempDir = mkdtempSync(join(root, 'package-'));
    dataDirSpy = vi.spyOn(DEEPANALYZE_CONFIG, "dataDir", "get").mockReturnValue(tempDir);
    const form = new FormData();
    form.append("files", new File(["# hello"], "hello.md", { type: "text/markdown" }));

    const response = await agentSkillRoutes.request("/skill-1/package", {
      method: "POST",
      body: form,
    });

    expect(response.status).toBe(200);
    const body = await response.json();
    expect(body.files).toHaveLength(1);
    expect(body.files[0].path).toBe("references/hello.md");
    expect(mockReconcileSkills).toHaveBeenCalledTimes(1);
    expect(body.remoteSkillSync.status).toBe("ok");
  });

  it('reconciles both the old and new name after a rename', async () => {
    const response=await agentSkillRoutes.request('/skill-1',jsonInit('PUT',{name:'Renamed synthetic skill'}));
    expect(response.status).toBe(200);
    expect(mockReconcileSkills).toHaveBeenCalledWith('default-user',['Remote Sync Skill','Renamed synthetic skill']);
  });

  it('reconciles a package fork and reports pending after deleting a file while Java is unavailable', async () => {
    const root=resolve('.tmp-e2e/unit-skill-sync');mkdirSync(root,{recursive:true});tempDir=mkdtempSync(join(root,'fork-'));
    dataDirSpy=vi.spyOn(DEEPANALYZE_CONFIG,'dataDir','get').mockReturnValue(tempDir);
    mockTenantAgentSkill.get.mockResolvedValue({...SKILL,source:'plugin',tenantId:'shared-owner'});
    mockTenantAgentSkill.create.mockResolvedValue({...SKILL,id:'forked',name:'Synthetic fork',tenantId:'default-user'});
    const form=new FormData();form.append('files',new File(['synthetic package'],'synthetic.md',{type:'text/markdown'}));
    const uploaded=await agentSkillRoutes.request('/skill-1/package',{method:'POST',body:form});const uploadedBody=await uploaded.json();
    expect(uploaded.status).toBe(200);expect(uploadedBody).toMatchObject({forkedSkillId:'forked',remoteSkillSync:{status:'ok'}});
    expect(mockReconcileSkills).toHaveBeenLastCalledWith('default-user',['Synthetic fork']);
    mockTenantAgentSkill.get.mockResolvedValue({...SKILL,id:'forked',name:'Synthetic fork',packageDir:'skills/forked',packageFileCount:1});
    mockReconcileSkills.mockRejectedValue(new Error('synthetic Java unavailable'));
    const deleted=await agentSkillRoutes.request('/forked/package/references/synthetic.md',{method:'DELETE'});
    expect(deleted.status).toBe(200);expect(await deleted.json()).toMatchObject({success:true,remoteSkillSync:{status:'pending'}});
    expect(existsSync(join(tempDir!,'skills/forked/references/synthetic.md'))).toBe(false);
  });

  it('rejects an invalid shared package request before creating a fork or syncing', async () => {
    mockTenantAgentSkill.get.mockResolvedValue({...SKILL,source:'plugin',tenantId:'shared-owner'});
    const response=await agentSkillRoutes.request('/skill-1/package',{method:'POST',body:new FormData()});
    expect(response.status).toBe(400);expect(mockTenantAgentSkill.create).not.toHaveBeenCalled();expect(mockReconcileSkills).not.toHaveBeenCalled();
  });

  it('edits a shared builtin by creating a tenant-owned same-name shadow', async () => {
    mockTenantAgentSkill.get.mockResolvedValue({ ...SKILL, id: 'shared', source: 'builtin', tenantId: null });
    mockTenantAgentSkill.create.mockResolvedValue({ ...SKILL, id: 'private-shadow', source: 'manual' });
    mockTenantAgentSkill.update.mockImplementation(async (id, data) => ({ ...SKILL, id, ...data }));
    const response = await agentSkillRoutes.request('/shared', jsonInit('PUT', { isActive: false }));
    expect(response.status).toBe(200);
    expect(mockTenantAgentSkill.create).toHaveBeenCalledWith(expect.objectContaining({
      name: SKILL.name, source: 'manual', tenantId: 'default-user',
    }));
    expect(mockTenantAgentSkill.update).toHaveBeenCalledWith('private-shadow', { isActive: false });
    expect(await response.json()).toMatchObject({ id: 'private-shadow', isActive: false });
  });

  it('never deletes a shared builtin or its package from a tenant request', async () => {
    mockTenantAgentSkill.get.mockResolvedValue({ ...SKILL, id: 'shared', source: 'builtin', tenantId: null });
    const response = await agentSkillRoutes.request('/shared', { method: 'DELETE' });
    expect(response.status).toBe(403);
    expect(mockTenantAgentSkill.delete).not.toHaveBeenCalled();
    expect(mockReconcileSkills).not.toHaveBeenCalled();
  });
});
