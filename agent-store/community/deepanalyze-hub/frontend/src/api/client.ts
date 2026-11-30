// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Minimal API client for Hub admin panel.
 * Stores JWT access token in localStorage; refresh token travels via HttpOnly cookie.
 */

const API_BASE = "/api/v1";

function getToken(): string | null {
  return localStorage.getItem("hub_access_token");
}

function setToken(token: string | null): void {
  if (token) {
    localStorage.setItem("hub_access_token", token);
  } else {
    localStorage.removeItem("hub_access_token");
  }
}

async function request<T>(
  method: string,
  path: string,
  body?: unknown,
): Promise<T> {
  const headers: Record<string, string> = {
    "Content-Type": "application/json",
  };
  const token = getToken();
  if (token) {
    headers["Authorization"] = `Bearer ${token}`;
  }
  const resp = await fetch(`${API_BASE}${path}`, {
    method,
    headers,
    body: body ? JSON.stringify(body) : undefined,
    credentials: "include", // send HttpOnly refresh-token cookie
  });
  if (resp.status === 401 && !path.includes("/auth/login")) {
    setToken(null);
    window.location.href = "/login";
    throw new Error("Session expired");
  }
  if (!resp.ok) {
    const text = await resp.text().catch(() => "");
    throw new Error(`HTTP ${resp.status}: ${text}`);
  }
  if (resp.status === 204) return null as T;
  return (await resp.json()) as T;
}

/** Lower-level GET without auto-redirect on 401 (used by Skills page). */
async function getRaw<T>(method: string, path: string): Promise<T> {
  return request<T>(method, path);
}

export interface MeResponse {
  id: string;
  username: string;
  display_name: string | null;
  is_super_admin: boolean;
  is_org_admin: boolean;
  organization_id: string | null;
  roles: Array<{ id: string; name: string }>;
  permissions: string[];
  da_url: string | null;
  da_worker_id: string | null;
}

export interface LoginResponse {
  access_token: string;
  token_type: "bearer";
  expires_in: number;
  user: MeResponse;
}

export interface OrgNode {
  id: string;
  name: string;
  code: string;
  type: string;
  parent_id: string | null;
  level: number;
  user_count?: number;
  /** 子树允许的 active worker 上限；null = 不限制（migration 045）。 */
  max_workers?: number | null;
  children?: OrgNode[];
}

export interface UserListResponse {
  users: Array<{
    id: string;
    username: string;
    display_name: string | null;
    is_super_admin: boolean;
    is_org_admin: boolean;
    organization_id: string | null;
    status: string;
    last_login_at: string | null;
  }>;
  total: number;
}

export interface PendingWorker {
  id: string;
  name: string;
  hostname: string;
  protocol_version: number;
  status: string;
  applied_at: string | null;
  capabilities?: Record<string, unknown>;
}

export interface JoinToken {
  id: string;
  token: string;
  organization_id: string;
  assigned_user_id: string | null;
  expires_at: string;
  consumed_at: string | null;
  use_count: number;
  max_uses: number;
  notes: string | null;
  created_at: string;
}

export interface DeployJob {
  id: string;
  status:
    | "pending"
    | "running"
    | "completed"
    | "failed"
    | "cancelled";
  worker_id: string | null;
  organization_id: string;
  ssh_host: string;
  ssh_port: number;
  ssh_user: string;
  image_tag: string;
  source: "hub_stream" | "docker_pull";
  assigned_user_id: string | null;
  dry_run: boolean;
  error: string | null;
  created_at: string;
  updated_at: string;
  started_at: string | null;
  finished_at: string | null;
}

export const api = {
  // Auth
  login: (username: string, password: string) =>
    request<LoginResponse>("POST", "/auth/login", { username, password }),
  me: () => request<MeResponse>("GET", "/auth/me"),
  createSsoTicket: (workerId: string) =>
    request<{ ticket: string; redirect_url: string; expires_in: number }>(
      "POST",
      "/auth/sso/ticket",
      { da_worker_id: workerId },
    ),
  logout: () => {
    setToken(null);
    return request<void>("POST", "/auth/logout");
  },

  // Orgs
  getOrgTree: () => request<{ tree: OrgNode }>("GET", "/orgs/tree"),
  getOrgs: () => request<{ organizations: OrgNode[] }>("GET", "/orgs"),
  createOrg: (data: {
    name: string;
    code: string;
    type: string;
    parent_id?: string | null;
    max_workers?: number | null;
  }) => request<{ organization: OrgNode }>("POST", "/orgs", data),
  updateOrg: (id: string, data: Partial<{ name: string; code: string; max_workers?: number | null }>) =>
    request<{ organization: OrgNode }>("PATCH", `/orgs/${id}`, data),
  deleteOrg: (id: string) => request<void>("DELETE", `/orgs/${id}`),
  createChildOrg: (parentId: string, data: {
    name: string;
    code: string;
    type: string;
    description?: string;
    max_workers?: number | null;
  }) => request<{ organization: OrgNode }>("POST", `/orgs/${parentId}/children`, data),
  moveOrg: (id: string, newParentId: string | null) =>
    request<{ organization: OrgNode }>("POST", `/orgs/${id}/move`, { new_parent_id: newParentId }),

  // Users
  getUsers: (params?: { limit?: number; offset?: number }) => {
    const q = new URLSearchParams();
    if (params?.limit) q.set("limit", String(params.limit));
    if (params?.offset) q.set("offset", String(params.offset));
    const qs = q.toString();
    return request<UserListResponse>("GET", `/users${qs ? `?${qs}` : ""}`);
  },
  createUser: (data: {
    username: string;
    password: string;
    display_name?: string;
    organization_id?: string | null;
    is_org_admin?: boolean;
  }) => request<{ user: { id: string } }>("POST", "/users", data),
  deleteUser: (id: string) =>
    request<{ success: boolean }>("DELETE", `/users/${id}`),
  disableUser: (id: string) =>
    request<{ success: boolean }>("PUT", `/users/${id}/disable`),
  enableUser: (id: string) =>
    request<{ success: boolean }>("PUT", `/users/${id}/enable`),
  physicallyDeleteUser: (id: string) =>
    request<{ success: boolean }>("DELETE", `/users/${id}/physical`),

  // Workers
  getPendingWorkers: () =>
    request<{ workers: PendingWorker[] }>("GET", "/workers/pending"),
  getAllWorkers: () =>
    request<{ workers: PendingWorker[] }>("GET", "/workers"),
  approveWorker: (id: string) =>
    request<{ worker_id: string; worker_token: string }>(
      "POST",
      `/workers/${id}/approve`,
    ),
  rejectWorker: (id: string, reason?: string) =>
    request<{ worker_id: string; status: string }>(
      "POST",
      `/workers/${id}/reject`,
      { reason },
    ),

  // Join Tokens
  createJoinTokens: (params: {
    organization_id: string;
    count?: number;
    expires_in_hours?: number;
    max_uses?: number;
    notes?: string;
  }) =>
    request<{ tokens: Array<{ id: string; token: string; expires_at: string }> }>(
      "POST",
      "/workers/join-tokens",
      params,
    ),
  listJoinTokens: (organizationId?: string) =>
    request<{ tokens: JoinToken[] }>(
      "GET",
      `/workers/join-tokens${organizationId ? `?organization_id=${organizationId}` : ""}`,
    ),
  deleteJoinToken: (id: string) =>
    request<{ success: boolean }>("DELETE", `/workers/join-tokens/${id}`),

  // ─── Phase 5: Worker remote deployment (F4 endpoints) ──────────────
  deploy: {
    /** Create a new deploy job. If dry_run=true the backend will validate
     *  SSH connectivity and Docker availability without persisting the job. */
    create: async (params: {
      organization_id: string;
      host_server_id?: string;
      ssh_host?: string;
      ssh_port?: number;
      ssh_user?: string;
      ssh_private_key?: string;
      image_tag: string;
      source?: "hub_stream" | "docker_pull";
      assigned_user_id?: string;
      skill_package_ids?: string[];
      dry_run?: boolean;
      cpu_limit?: number;
      mem_limit_mb?: number;
      gpu_device?: number;
      config_template_id?: string;
    }): Promise<{
      job_id: string;
      status: string;
      worker_id?: string;
      join_token?: string;
      host_server_id?: string | null;
      host_port?: number | null;
    }> => {
      return request("POST", "/workers/deploy", params);
    },

    /** Query the status of a deploy job. */
    status: async (jobId: string): Promise<DeployJob> => {
      return request<DeployJob>("GET", `/workers/deploy-jobs/${jobId}`);
    },

    /** Upgrade an existing worker to a new image tag. */
    upgrade: async (
      workerId: string,
      imageTag: string,
    ): Promise<{
      success: boolean;
      jobId?: string;
      backupId?: string;
      error?: string;
    }> => {
      return request("POST", `/workers/${workerId}/upgrade`, {
        image_tag: imageTag,
      });
    },

    /** Stop a running worker (does not delete the container). */
    stop: async (workerId: string): Promise<{ success: boolean }> => {
      return request("POST", `/workers/${workerId}/stop`);
    },

    /** Restart a stopped worker. */
    restart: async (workerId: string): Promise<{ success: boolean }> => {
      return request("POST", `/workers/${workerId}/restart`);
    },

    /** Rollback a worker to its previously deployed image tag.
     *  T19 backend supports optional backup_id for explicit rollback target. */
    rollback: async (
      workerId: string,
      backupId?: string,
    ): Promise<{ success: boolean; backupId?: string; error?: string }> => {
      return request(
        "POST",
        `/workers/${workerId}/rollback`,
        backupId ? { backup_id: backupId } : {},
      );
    },

    /** T20: Get a single worker's full detail (includes image_tag, host info). */
    getWorker: async (workerId: string): Promise<WorkerDetail> => {
      return request<WorkerDetail>("GET", `/workers/${workerId}`);
    },

    /** T20: List worker backups. */
    listBackups: async (
      workerId: string,
    ): Promise<{ items: WorkerBackup[] }> => {
      return request<{ items: WorkerBackup[] }>(
        "GET",
        `/workers/${workerId}/backups`,
      );
    },

    /** T20: Create a manual backup record. */
    createBackup: async (
      workerId: string,
      backupType?: "manual" | "scheduled",
    ): Promise<WorkerBackup> => {
      return request<WorkerBackup>(
        "POST",
        `/workers/${workerId}/backups`,
        backupType ? { backup_type: backupType } : {},
      );
    },

    /** T20: Delete a backup record. */
    deleteBackup: async (
      workerId: string,
      backupId: string,
    ): Promise<{ ok: boolean }> => {
      return request<{ ok: boolean }>(
        "DELETE",
        `/workers/${workerId}/backups/${backupId}`,
      );
    },
  },

  // Skills marketplace (Phase 2)
  getRaw,
  /** Upload skill files (multipart). Returns import summary. */
  importSkillsMultipart: async function (
    files: File[],
    opts: { scope?: string; onConflict?: string },
  ): Promise<unknown> {
    const fd = new FormData();
    for (const f of files) fd.append("file", f);
    if (opts.scope) fd.append("scope", opts.scope);
    if (opts.onConflict) fd.append("on_conflict", opts.onConflict);
    const token = getToken();
    const headers: Record<string, string> = {};
    if (token) headers["Authorization"] = `Bearer ${token}`;
    const resp = await fetch(`${API_BASE}/skills/import`, {
      method: "POST",
      headers,
      body: fd,
      credentials: "include",
    });
    if (resp.status === 401) {
      setToken(null);
      window.location.href = "/login";
      throw new Error("Session expired");
    }
    if (!resp.ok) {
      const text = await resp.text().catch(() => "");
      throw new Error(`HTTP ${resp.status}: ${text}`);
    }
    return await resp.json();
  },
  submitSkill: (data: { name: string; prompt: string; description?: string; tags?: string[] }) =>
    request<{ submissionId: string; status: string; message: string }>("POST", "/skills/submit-hub", data),
  createPackage: (data: { name: string; description?: string; scope: "system" | "org" | "user"; tags?: string[] }) =>
    request<{ package: SkillPackageV2 }>("POST", "/skills", data),
  createVersionRaw: (pkgId: string, data: { version: string; content: string; when_to_use?: string; allowed_tools?: string[] }) =>
    request<{ version: SkillVersionV2 }>("POST", `/skills/${pkgId}/versions`, data),
  subscribeSkill: (pkgId: string) =>
    request<{ subscription: unknown }>("POST", `/skills/${pkgId}/subscribe`),
  unsubscribeSkill: (pkgId: string) =>
    request<{ success: boolean }>("DELETE", `/skills/${pkgId}/subscribe`),
  killSwitchSkill: (pkgId: string, reason: string) =>
    request<{ success: boolean }>("POST", `/skills/${pkgId}/kill`, { reason }),

  // ─── Phase 4: SkillSharing ──────────────────────────────────────────
  listSharings: (params?: { status?: string; package_id?: string }) => {
    const q = new URLSearchParams();
    if (params?.status) q.set("status", params.status);
    if (params?.package_id) q.set("package_id", params.package_id);
    const qs = q.toString();
    return request<{ sharings: SkillSharing[] }>(
      "GET",
      `/sharings${qs ? `?${qs}` : ""}`,
    );
  },
  createSharing: (data: {
    package_id: string;
    source_org_id?: string;
    target_org_id: string;
    restrictions?: Record<string, unknown>;
  }) => request<{ sharing: SkillSharing }>("POST", "/sharings", data),
  approveSharing: (id: string) =>
    request<{ sharing: SkillSharing }>("POST", `/sharings/${id}/approve`),
  rejectSharing: (id: string, reason: string) =>
    request<{ sharing: SkillSharing }>("POST", `/sharings/${id}/reject`, { reason }),
  revokeSharing: (id: string, reason: string) =>
    request<{ sharing: SkillSharing; killed_workers: number }>(
      "DELETE",
      `/sharings/${id}`,
      { reason },
    ),

  // ─── Phase 4: Skill usage ───────────────────────────────────────────
  getUsageStats: (pkgId: string) =>
    request<{ stats: UsageStats }>("GET", `/skills/${pkgId}/usage/stats`),
  getUsageTop: (limit = 20) =>
    request<{ top: Array<{ package_id: string; package_name: string; calls: number; success_rate: number }> }>(
      "GET",
      `/skills/usage/top?limit=${limit}`,
    ),

  // ─── Phase 4: Security Gateway ──────────────────────────────────────
  getSecurityStatus: () =>
    request<{ enabled: boolean; fail_open: boolean; timeout_ms: number }>(
      "GET",
      "/security/status",
    ),
  scanText: (text: string, direction?: "input" | "output") =>
    request<{ result: ScanResult }>("POST", "/security/scan", { text, direction }),
  checkTool: (toolName: string, args: unknown) =>
    request<{ result: ScanResult }>("POST", "/security/check-tool", {
      tool_name: toolName,
      args,
    }),

  // ─── Phase 4: MFA ───────────────────────────────────────────────────
  getMfaStatus: () =>
    request<{ configured: boolean; required: boolean; globally_required: boolean }>(
      "GET",
      "/auth/mfa/status",
    ),
  setupMfa: () =>
    request<{ secret: string; provisioning_uri: string }>("POST", "/auth/mfa/setup"),
  verifyMfa: (secret: string, code: string) =>
    request<{ enabled: boolean }>("POST", "/auth/mfa/verify", { secret, code }),
  disableMfa: (code: string) =>
    request<{ disabled: boolean }>("POST", "/auth/mfa/disable", { code }),

  // ─── Phase 4: Auth adapters ─────────────────────────────────────────
  getAuthAdapters: () =>
    request<{ adapters: Array<{ provider: string; enabled: boolean }>; mfa_required: boolean }>(
      "GET",
      "/auth/adapters",
    ),

  // ─── Phase 1 Marketplace admin (Worker 技能市场管理) ───────────────────
  listMarketplaceAdminSkills: (params: {
    status?: string;
    search?: string;
    limit?: number;
    offset?: number;
  }) => {
    const qs = new URLSearchParams();
    if (params.status) qs.set("status", params.status);
    if (params.search) qs.set("search", params.search);
    if (params.limit !== undefined) qs.set("limit", String(params.limit));
    if (params.offset !== undefined) qs.set("offset", String(params.offset));
    const query = qs.toString();
    return request<AdminSkillListResponse>(
      "GET",
      `/marketplace/admin/skills${query ? `?${query}` : ""}`,
    );
  },

  approveMarketplaceSkill: (id: string) =>
    request<AdminSkillMutationResponse>(
      "POST",
      `/marketplace/admin/skills/${id}/approve`,
    ),

  rejectMarketplaceSkill: (id: string, reason: string) =>
    request<AdminSkillMutationResponse>(
      "POST",
      `/marketplace/admin/skills/${id}/reject`,
      { reason },
    ),

  deprecateMarketplaceSkill: (id: string, reason: string) =>
    request<AdminSkillMutationResponse>(
      "POST",
      `/marketplace/admin/skills/${id}/deprecate`,
      { reason },
    ),

  removeMarketplaceSkill: (id: string) =>
    request<AdminSkillMutationResponse>(
      "DELETE",
      `/marketplace/admin/skills/${id}`,
    ),

  promotePackageToMarketplace: (packageId: string) =>
    request<PromoteResponse>(
      "POST",
      `/marketplace/admin/promote`,
      { packageId },
    ),

  // ─── Phase 1 Marketplace: submission queries & withdraw ───────────────
  getSubmission: (id: string) =>
    request<{
      id: string;
      review_status: string;
      review_notes: string | null;
      published_at: string | null;
      name: string;
      slug: string;
      version: string;
    }>("GET", `/marketplace/submissions/${id}`),

  withdrawSkill: (slug: string) =>
    request<{ ok: boolean; slug: string }>(
      "DELETE",
      `/marketplace/skills/${encodeURIComponent(slug)}`,
    ),

  // ─── Phase 5 G3: Model repository management ──────────────────────────
  models: {
    /** List all model artifacts (admin view). */
    list: async (): Promise<ModelArtifact[]> => {
      const res = await request<{ models: ModelArtifact[] }>("GET", "/models");
      return res.models;
    },

    /** Fetch the latest manifest for a named model (public). */
    manifest: async (name: string): Promise<ModelManifest> =>
      request<ModelManifest>(
        "GET",
        `/models/manifests/${encodeURIComponent(name)}`,
      ),

    /** Delete a specific model version (admin). */
    delete: async (name: string, version: string): Promise<{ ok: boolean }> =>
      request<{ ok: boolean }>(
        "DELETE",
        `/models/${encodeURIComponent(name)}/${encodeURIComponent(version)}`,
      ),

    /** Upload a new model artifact via multipart form-data.
     *  Uses raw fetch (not the `request` helper) because the helper forces
     *  Content-Type: application/json and JSON.stringify(body). FormData must
     *  let the browser set the multipart boundary automatically. */
    upload: async (
      formData: FormData,
    ): Promise<{
      id: string;
      files: Array<{ originalName: string; sha256: string; sizeBytes: number }>;
    }> => {
      const token = getToken();
      const resp = await fetch(`${API_BASE}/models/upload`, {
        method: "POST",
        headers: token ? { Authorization: `Bearer ${token}` } : {},
        body: formData, // NO Content-Type — browser sets multipart boundary
        credentials: "include",
      });
      if (resp.status === 401) {
        setToken(null);
        window.location.href = "/login";
        throw new Error("Session expired");
      }
      if (!resp.ok) {
        const text = await resp.text().catch(() => "");
        throw new Error(`HTTP ${resp.status}: ${text}`);
      }
      return (await resp.json()) as {
        id: string;
        files: Array<{ originalName: string; sha256: string; sizeBytes: number }>;
      };
    },
  },

  // ─── Phase 2 T06: Host servers (物理机管理) ───────────────────────────
  getHostServers: () =>
    request<{ items: HostServer[] }>("GET", "/host-servers"),
  getHostServer: (id: string) =>
    request<HostServer>("GET", `/host-servers/${id}`),
  createHostServer: (input: CreateHostServerInput) =>
    request<HostServer>("POST", "/host-servers", input),
  updateHostServer: (id: string, patch: Partial<CreateHostServerInput>) =>
    request<HostServer>("PATCH", `/host-servers/${id}`, patch),
  deleteHostServer: (id: string) =>
    request<void>("DELETE", `/host-servers/${id}`),
  /** Test SSH + probe hardware with inline credentials (create mode). */
  probeHostServer: (input: HostProbeRequest) =>
    request<HostProbeResult>("POST", "/host-servers/probe", input),
  /** Test SSH + probe hardware using stored credentials (edit mode). */
  probeHostServerById: (id: string) =>
    request<HostProbeResult>("POST", `/host-servers/${id}/probe`),
  getHostServerPortUsage: (id: string) =>
    request<PortUsageResponse>("GET", `/host-servers/${id}/port-usage`),
  getHostServerGpuSummary: (id: string) =>
    request<{ total: number; free: number; da_used: number; external_used: number }>(
      "GET", `/host-servers/${id}/gpu-summary`,
    ),
  getHostGpuStatus: (id: string) =>
    request<{ cards: GpuCardStatus[] }>("GET", `/host-servers/${id}/gpu-status`).then(
      (r) => r.cards,
    ),
  getHostWorkers: (id: string) =>
    request<{ workers: HostWorkerView[] }>(
      "GET", `/host-servers/${id}/workers`,
    ).then((r) => r.workers),
  getHostEndpoints: (id: string) =>
    request<{ endpoints: HostEndpointView[] }>(
      "GET", `/host-servers/${id}/endpoints`,
    ).then((r) => r.endpoints),

  // ─── Phase 4 T7: Global endpoint directory ───────────────────────────────
  queryEndpoints: (q: EndpointQuery) => {
    const params = new URLSearchParams();
    if (q.module) params.set("module", q.module);
    if (q.hostId) params.set("host_id", q.hostId);
    if (q.excludeWorkerId) params.set("exclude_worker_id", q.excludeWorkerId);
    if (q.health) params.set("health", q.health);
    if (q.limit) params.set("limit", String(q.limit));
    const qs = params.toString();
    return request<{ endpoints: EndpointEntry[] }>("GET", `/endpoints${qs ? "?" + qs : ""}`).then(r => r.endpoints);
  },

  // ─── Phase 4 T1: Dashboard aggregate stats ───────────────────────────────
  getDashboardStats: () =>
    request<{ stats: DashboardStats }>("GET", "/host-servers?include=stats").then(
      (r) => r.stats,
    ),

  // ─── Phase 2 T9: User deploy-search (for DeployWorkerModal) ──────────────
  searchUsersForDeploy: (q: string) =>
    request<{ users: Array<{ id: string; display_name: string | null; username: string; org_id: string | null; org_path: string | null }> }>(
      "GET", `/users/deploy-search?q=${encodeURIComponent(q)}`,
    ),

  // ─── Phase 2 T07: Bundle manifests (for ImageTagSelect) ────────────────
  getBundleManifests: () =>
    request<{ manifests: BundleManifestInfo[] }>("GET", "/bundle/manifests"),

  // ─── Phase 3 T14: Config templates (config-templates editor UI) ────────
  configTemplates: {
    /** GET /config-templates/global — super_admin only write, any reader with permission */
    getGlobal: () =>
      request<ConfigTemplate>("GET", "/config-templates/global"),

    /** PUT /config-templates/global — super_admin only (backend 403s org_admin) */
    putGlobal: (content: unknown) =>
      request<{ ok: boolean }>("PUT", "/config-templates/global", { content }),

    /** GET /config-templates/orgs/:orgId */
    getOrg: (orgId: string) =>
      request<ConfigTemplate>("GET", `/config-templates/orgs/${orgId}`),

    /** PUT /config-templates/orgs/:orgId — super_admin OR same-org user */
    putOrg: (orgId: string, content: unknown) =>
      request<{ ok: boolean }>("PUT", `/config-templates/orgs/${orgId}`, {
        content,
      }),

    /** GET /config-templates/merged?workerId=X&orgId=Y */
    getMerged: (params?: { workerId?: string; orgId?: string }) => {
      const qs = new URLSearchParams();
      if (params?.workerId) qs.set("workerId", params.workerId);
      if (params?.orgId) qs.set("orgId", params.orgId);
      const suffix = qs.toString() ? `?${qs}` : "";
      return request<{ content: unknown }>(
        "GET",
        `/config-templates/merged${suffix}`,
      );
    },

    /** GET /config-templates/history?scope=global|org&orgId=X */
    getHistory: (params: { scope: "global" | "org"; orgId?: string }) => {
      const qs = new URLSearchParams({ scope: params.scope });
      if (params.orgId) qs.set("orgId", params.orgId);
      return request<{ items: ConfigTemplateHistoryEntry[] }>(
        "GET",
        `/config-templates/history?${qs}`,
      );
    },
  },

  // ─── Phase 5 T18: Worker monitoring (overview + per-worker history) ──────
  monitoring: {
    /** GET /monitoring/overview — super_admin only */
    overview: () =>
      request<MonitoringOverview>("GET", "/monitoring/overview"),

    /** GET /monitoring/workers/:id/history?hours=N */
    history: (workerId: string, hours = 24) =>
      request<{ items: HealthHistoryEntry[] }>(
        "GET",
        `/monitoring/workers/${encodeURIComponent(workerId)}/history?hours=${hours}`,
      ),
  },

  // ─── Phase 4 T8: Worker allocations view (/allocations) ───────────────────
  getWorkerAllocations: (groupBy: AllocationGroupBy) =>
    request<{ groupBy: AllocationGroupBy; groups: AllocationGroup[] }>(
      "GET",
      `/workers/allocations?group_by=${groupBy}`,
    ),
};

export interface ModelArtifact {
  id: string;
  name: string;
  version: string;
  category: string;
  sha256: string;
  /** pg BIGINT may arrive as string; coerce with Number() at render time. */
  size_bytes: number | string | null;
  uploaded_by: string | null;
  created_at: string;
}

export interface ModelManifest {
  name: string;
  version: string;
  category: string;
  files: Array<{
    originalName: string;
    sha256: string;
    sizeBytes: number;
  }>;
}

export interface SkillPackageV2 {
  id: string;
  name: string;
  slug: string;
  display_name: string;
  scope: "system" | "org" | "user";
  description: string;
  category: string;
  tags: string[];
  icon: string;
  trust_level: string;
  author_name?: string;
  active_version?: string;
  active_version_id?: string | null;
  stats: { downloads: number; subscriptions: number; rating_avg: number };
  is_kill_switched: boolean;
  created_at: string;
}

export interface SkillVersionV2 {
  id: string;
  version: string;
  content_hash: string;
  status: string;
  created_at: string;
}

export interface SkillSharing {
  id: string;
  package_id: string;
  source_org_id: string;
  target_org_id: string;
  status: "pending" | "approved" | "rejected" | "revoked";
  initiated_by: string;
  approved_by: string | null;
  restrictions: Record<string, unknown>;
  created_at: string;
  approved_at: string | null;
  revoked_at: string | null;
  revoke_reason: string | null;
}

export interface UsageStats {
  package_id: string;
  total: number;
  success: number;
  failure: number;
  timeout: number;
  blocked: number;
  success_rate: number;
  avg_duration_ms: number | null;
  unique_workers: number;
  unique_users: number;
  last_24h: number;
  last_7d: number;
}

export interface ScanResult {
  action: "approve" | "sanitize" | "block";
  reason?: string;
  sanitized?: string;
  matches: Array<{
    engine: string;
    rule_id: string;
    matched_text: string;
    severity: number;
    category: string;
  }>;
  severity: number;
  duration_ms: number;
}

// ─── Phase 1 Marketplace admin (Worker 技能市场管理) ─────────────────────

export interface AdminSkill {
  id: string;
  slug: string;
  name: string;
  description: string | null;
  prompt: string;
  tools: string[] | null;
  model_role: string | null;
  tags: string[] | null;
  version: string;
  review_status: "pending" | "approved" | "rejected" | "deprecated";
  reviewer_id: string | null;
  review_notes: string | null;
  submitter_id: string;
  download_count: number;
  rating_avg: string | number; // pg NUMERIC 返回 string，前端用 Number() 转
  review_count: number;
  published_at: string | null;
  created_at: string;
  updated_at: string;
  source_package_id: string | null;
  source_version_id: string | null;
}

export interface AdminSkillListResponse {
  skills: AdminSkill[];
  total: number;
  limit: number;
  offset: number;
}

export interface AdminSkillMutationResponse {
  success: true;
  skill: { id: string; slug: string; name: string };
}

export interface PromoteResponse {
  success: true;
  skill: { id: string; slug: string; name: string; version: string };
}

// ─── Phase 2 T06: Host servers (物理机管理) ───────────────────────────────

export interface HostServer {
  id: string;
  hostname: string;
  ssh_target_host: string;
  ssh_target_port: number;
  ssh_user: string;
  port_range_start: number;
  port_range_end: number;
  port_block_size: number;
  cpu_cores: number | null;
  memory_gb: number | null;
  gpu_count: number;
  gpu_vram_mb: number | null;
  gpu_model: string | null;
  status: "active" | "maintenance" | "retired";
  labels: Record<string, unknown>;
  notes: string | null;
  created_at: string;
  updated_at: string;
}

export interface CreateHostServerInput {
  hostname: string;
  ssh_target_host: string;
  ssh_target_port?: number;
  ssh_user?: string;
  /** Plaintext PEM private key. Backend translates this to ssh_key_encrypted
   *  (encrypted via AES-256-GCM by HostServerRepo). Never returned in responses. */
  ssh_private_key_pem?: string;
  port_range_start?: number;
  port_range_end?: number;
  port_block_size?: number;
  cpu_cores?: number;
  memory_gb?: number;
  gpu_count?: number;
  gpu_vram_mb?: number;
  gpu_model?: string;
  notes?: string;
}

/** Probe request — inline credentials for pre-registration test (create mode). */
export interface HostProbeRequest {
  ssh_target_host: string;
  ssh_target_port?: number;
  ssh_user?: string;
  /** Plaintext PEM — omit when probing by ID via probeHostServerById. */
  ssh_private_key_pem?: string;
  labels?: Record<string, unknown>;
}

/** Probe response — ssh_ok=false means SSH failed (ssh_error has reason). */
export interface HostProbeResult {
  ssh_ok: boolean;
  ssh_error?: string;
  hardware?: {
    cpu_cores: number | null;
    memory_total_mb: number | null;
    memory_used_mb: number | null;
    disk_total_gb: number | null;
    disk_used_gb: number | null;
    gpus: Array<{
      index: number;
      uuid: string;
      name: string;
      total_memory_mb: number;
      used_memory_mb: number;
      classified_as: "free" | "da" | "external";
    }>;
  };
}

export interface PortUsageEntry {
  base_port: number;
  worker_id: string | null;
  status: string | null;
}

export interface PortUsageResponse {
  host_server_id: string;
  range: [number, number];
  block_size: number;
  allocated: PortUsageEntry[];
}

// ─── Phase 2 T07: Bundle manifests (for ImageTagSelect) ───────────────────

export interface BundleManifestInfo {
  id: string;
  version: string;
  da_image_tag: string;
  hub_image_tag: string;
  platform: string;
  file_size: number | null;
  checksum_sha256: string | null;
  image_name: string;
  uploaded_at: string;
  created_at: string;
}

// ─── Phase 3 T14: Config templates (config-templates editor UI) ─────────────

export interface ConfigTemplate {
  content: unknown | null;
  version: number | null;
  updated_at: string | null;
}

export interface ConfigTemplateHistoryEntry {
  version: number;
  content: unknown;
  updated_at: string;
  updated_by: string;
}

// ─── Phase 5 T18: Worker monitoring (overview + per-worker history) ─────────

export interface MonitoringOverview {
  online: number;
  offline: number;
  degraded: number;
  down: number;
  unknown: number;
  workers: Array<{
    id: string;
    hostname: string;
    last_heartbeat_at: string | null;
    last_heartbeat_ok: boolean | null;
    last_heartbeat_status: string | null;
    da_version: string | null;
    assigned_user_id: string | null;
    user_name: string | null;
    ssh_target_host: string | null;
    health_status: "online" | "offline" | "degraded" | "down" | "unknown";
  }>;
}

export interface HealthHistoryEntry {
  id: number;
  worker_id: string;
  recorded_at: string;
  status: string;
  module_health: unknown;
  resource_usage: unknown;
  da_version: string | null;
}

// ─── Phase 6 T20: Worker detail + backup management ─────────────────────────

export interface WorkerDetail {
  id: string;
  name: string;
  hostname: string;
  endpoint: string;
  version: string;
  capabilities: string[];
  status: string;
  last_heartbeat: string | null;
  active_sessions: number;
  active_tasks: number;
  resource_usage: unknown;
  applied_at: string;
  approved_at: string | null;
  approved_by: string | null;
  user_id: string | null;
  organization_id: string | null;
  protocol_version: number;
  // T20-added fields
  current_image_tag: string | null;
  host_id: string | null;
  host_port: number | null;
  last_heartbeat_at: string | null;
  last_heartbeat_ok: boolean | null;
  da_version: string | null;
  ssh_target_host: string | null;
  host_name: string | null;
}

export interface WorkerBackup {
  id: string;
  worker_id: string;
  backup_type: "pre_upgrade" | "manual" | "scheduled";
  from_tag: string | null;
  to_tag: string | null;
  pg_dump_path: string | null;
  data_archive_path: string | null;
  size_bytes: number | null;
  status: "created" | "verified" | "restored" | "failed" | "expired";
  deploy_job_id: string | null;
  created_by: string;
  created_at: string;
  expires_at: string;
}

// ─── Phase 4 Task 1: Dashboard aggregate stats ──────────────────────────────

export interface DashboardStats {
  hosts: { total: number; active: number; down: number; maintenance: number };
  gpus: { total: number; free: number; daUsed: number; externalUsed: number };
  workers: { total: number; online: number; pending: number };
  users: { total: number; assignedToWorker: number };
}

// ─── Phase 4 Task 5: GPU card-level status ──────────────────────────────────

export interface GpuCardStatus {
  deviceId: number;
  gpuUuid: string | null;
  model: string | null;
  totalMemoryMb: number | null;
  usedMemoryMb: number | null;
  classifiedAs: "free" | "da" | "external";
  daWorkerId: string | null;
  daModule: string | null;
  processes: Array<{ pid: number; usedMemoryMb: number }>;
  lastSeen: string;
}

// ─── Phase 4 Task 6: Host detail workers + endpoints views ──────────────────

export interface HostWorkerView {
  id: string;
  hostname: string;
  status: string;
  organizationId: string | null;
  assignedUserId: string | null;
  assignedUserName: string | null;
  imageTag: string | null;
  gpuDevice: number | null;
  lastHeartbeatAt: string | null;
}

export interface HostEndpointView {
  id: string;
  workerId: string;
  module: string;
  endpointUrl: string;
  healthUrl: string | null;
  isLocalGpu: boolean;
  memoryUsedMb: number | null;
  deviceId: number | null;
  modelName: string | null;
  healthStatus: "healthy" | "unhealthy" | "unknown";
  lastChecked: string | null;
  lastHeartbeat: string;
}

// ─── Phase 4 T7: Global endpoint directory ──────────────────────────────────

export interface EndpointEntry {
  id: string;
  workerId: string;
  hostId: string | null;
  module: string;
  endpointUrl: string;
  healthUrl: string | null;
  isLocalGpu: boolean;
  memoryUsedMb: number | null;
  deviceId: number | null;
  modelName: string | null;
  remoteFallback: string | null;
  healthStatus: "healthy" | "unhealthy" | "unknown";
  lastChecked: string | null;
  lastHeartbeat: string;
}

export interface EndpointQuery {
  module?: string;
  hostId?: string;
  excludeWorkerId?: string;
  health?: "healthy" | "unhealthy" | "unknown" | "any";
  limit?: number;
}

// ─── Phase 4 Task 8: Worker allocations view (/allocations) ─────────────────

export interface AllocationWorker {
  id: string; hostname: string; status: string;
  hostId: string | null; orgId: string | null;
  assignedUserId: string | null; assignedUserName: string | null;
  gpuDevice: number | null; imageTag: string | null;
}

export interface AllocationGroup {
  key: string;
  label: string;
  workerCount: number;
  workers: AllocationWorker[];
}

export type AllocationGroupBy = "user" | "org" | "host";
