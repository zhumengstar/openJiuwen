import { createHmac, randomBytes } from 'node:crypto';
import { getRepos } from '../../../store/repos/index.js';
// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — Java API v1.0：统一 /api/agents 前缀、补齐推送/激活技能/Provider 探测、以 done/error 作为 SSE 任务终态；保留后续 Java 计划接口

import { DEEPANALYZE_CONFIG } from '../../../core/config.js';
import { DEFAULT_AGENT_SETTINGS } from '../types.js';
import { readSseFrames, parseSseFrame } from './sse-frames.js';
import type {
  AgentEvent,
  AgentResult,
  AgentRunOptions,
  AgentSettings,
  AgentStatus,
  AgentTask,
  AgentAskUserOption,
  AgentAskUserQuestion,
} from '../types.js';
import type {
  ConfigReloadResult,
  ResumeTaskResult,
  OrchestratorResult,
  McpConnectResult,
  McpServerStatus,
  HooksReloadResult,
  AgentPluginState,
  EngineReadiness,
  InjectMessageResult,
  SkillResolveResult,
  SkillRunOptions,
  SkillDetail,
  SkillInfo,
  ToolInfo,
} from './agent-engine.js';
import {
  AGENT_ENGINE_ERROR_CODES,
  AgentEngineError,
  createConnectionError,
  inferAgentEngineErrorCode,
  isAgentEngineErrorCode,
} from './agent-engine-errors.js';

interface SseFrame {
  event: string;
  data: string;
  id?: string;
}

export interface AgentEngineAskUser {
  question?: string;
  options?: AgentAskUserOption[];
  questions?: AgentAskUserQuestion[];
  kind?: string;
  toolName?: string;
  toolCallId?: string;
}

export interface AgentPushStreamOptions {
  kbIds?: string[];
  workflowIds?: string[];
  sessionId?: string;
  tenantId?: string;
  signal?: AbortSignal;
}

function asBoolean(value: unknown): boolean {
  return value === true;
}

function asNumber(value: unknown): number {
  return typeof value === 'number' && Number.isFinite(value) ? value : 0;
}

function asOptionalString(value: unknown): string | undefined {
  return typeof value === 'string' && value !== '' ? value : undefined;
}

function asRecord(value: unknown): Record<string, unknown> | undefined {
  if (typeof value === 'string') {
    try {
      return asRecord(JSON.parse(value));
    } catch {
      return undefined;
    }
  }
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown>
    : undefined;
}

function hasText(value: unknown): boolean {
  return typeof value === 'string' && value.trim().length > 0;
}

function hasPushedArtifact(payload: Record<string, unknown>): boolean {
  const push = asRecord(payload.push);
  const metadata = asRecord(push?.metadata);
  return [
    push?.content ?? payload.data,
    payload.filePath ?? metadata?.filePath,
    payload.downloadUrl ?? metadata?.downloadUrl,
    payload.fileName ?? metadata?.fileName,
  ].some(hasText);
}

function hasTerminalOutput(payload: Record<string, unknown>): boolean {
  if (payload.type === 'text_delta') { return hasText(payload.delta); }
  if (payload.type === 'content') { return hasText(payload.content); }
  if (payload.type === 'push_content') { return hasPushedArtifact(payload); }
  if (payload.type === 'complete' || payload.type === 'done' || payload.type === 'task_complete') {
    return hasText(payload.output);
  }
  if (payload.type === 'tool_result' && (payload.toolName === 'push_content' || payload.toolName === 'push_file')) {
    const result = asRecord(payload.result);
    return result?.pushed === true && result.error === undefined && hasPushedArtifact(result);
  }
  return false;
}

function asStringArray(value: unknown): string[] {
  return Array.isArray(value)
    ? value.filter((item): item is string => typeof item === 'string')
    : [];
}

function extractSkillVariables(prompt: string): string[] {
  const names = new Set<string>();
  for (const match of prompt.matchAll(/\{\{\s*([A-Za-z0-9_.-]+)\s*\}\}/g)) {
    names.add(match[1]);
  }
  return [...names];
}

function resolveSkillPrompt(prompt: string, variables: Record<string, string>): string {
  return prompt.replace(
    /\{\{\s*([A-Za-z0-9_.-]+)\s*\}\}/g,
    (placeholder, name: string) => variables[name] ?? placeholder,
  );
}

function normalizeSkillInfo(value: unknown): SkillInfo | null {
  const skill = value as Record<string, unknown> | null;
  const id = asOptionalString(skill?.id);
  if (!id) { return null; }
  return {
    id,
    name: asOptionalString(skill?.name) ?? id,
    version: asOptionalString(skill?.version) ?? '0.0.1',
    loaded: asBoolean(skill?.is_active)
      || asBoolean(skill?.isActive)
      || (
        skill?.is_active === undefined
        && skill?.isActive === undefined
        && (skill?.loaded === undefined || asBoolean(skill?.loaded))
      ),
  };
}

function normalizeSkillDetail(value: unknown): SkillDetail | null {
  const skill = value as Record<string, unknown> | null;
  const id = asOptionalString(skill?.id);
  if (!id) { return null; }
  const prompt = asOptionalString(skill?.prompt) ?? asOptionalString(skill?.system_prompt) ?? '';
  return {
    id,
    name: asOptionalString(skill?.name) ?? id,
    prompt,
    tools: asStringArray(skill?.tools),
    variables: asStringArray(skill?.variables).length > 0
      ? asStringArray(skill?.variables)
      : extractSkillVariables(prompt),
  };
}

interface RemoteRuntimeConfig {
  version: 1;
  tenantId: string;
  sessionId?: string;
  configFingerprint: string;
  mcpServers: unknown[];
  hooks: unknown[];
  agentSettings?: AgentSettings;
}

const RUNTIME_CONFIG_FINGERPRINT_SALT = randomBytes(32);

export interface ModelConfigReloadResult {
  accepted: boolean;
  source: "settings" | "deployment";
  effectiveVersion: string | null;
  reason?: string;
}

export interface EngineProviderTestResult {
  success: boolean;
  status?: number;
  models: string[];
  error?: string;
  warning?: string;
}

export interface DegradationGateHealth {
  enabled: boolean;
  state: "OPEN" | "HALF_OPEN" | "CLOSED";
  instanceId: string;
  sampleCount: number;
  systemFailureCount: number;
  systemFailureRate: number;
  probeInFlight: boolean;
  retryAfterSeconds?: number;
}

export interface AgentSkillReconcileOptions {
  timeoutMs?: number;
  maxRetries?: number;
  names?: string[];
}

export interface AgentSkillReconcileResult {
  status: string;
  rebuilt?: number;
  removed?: number;
  tenantId?: string;
  appliedRevision?: string;
  syncedAt?: string;
}

export interface JavaPluginState {
  pluginId: string;
  name: string;
  version: string;
  desiredEnabled: boolean;
  enabled: boolean;
  active: boolean;
  loaded: boolean;
  activationStatus: NonNullable<AgentPluginState['activationStatus']>;
  generation: number;
  toolNames: string[];
  updatedAt: string;
}

export interface JavaPluginDeleteResult {
  pluginId: string;
  deleted: true;
  activationStatus: string;
  active: boolean;
}

function invalidPluginResponse(path: string, detail: string): AgentEngineError {
  return new AgentEngineError(
    AGENT_ENGINE_ERROR_CODES.internal,
    `Invalid plugin response: ${detail}`,
    { context: `AgentEngine ${path} response contract violation` },
  );
}

function requirePluginState(value: unknown, path: string): JavaPluginState {
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    throw invalidPluginResponse(path, 'expected a plugin state object');
  }
  const state = value as Record<string, unknown>;
  const stringFields = ['pluginId', 'name', 'version', 'activationStatus', 'updatedAt'] as const;
  const booleanFields = ['desiredEnabled', 'enabled', 'active', 'loaded'] as const;
  if (stringFields.some((field) => typeof state[field] !== 'string')
    || booleanFields.some((field) => typeof state[field] !== 'boolean')
    || (state.pluginId as string).length === 0
    || typeof state.generation !== 'number'
    || !Number.isFinite(state.generation)
    || !Array.isArray(state.toolNames)
    || state.toolNames.some((name) => typeof name !== 'string')) {
    throw invalidPluginResponse(path, 'plugin state fields do not match the Java contract');
  }
  return state as unknown as JavaPluginState;
}

function requirePluginDeleteResult(value: unknown, path: string): JavaPluginDeleteResult {
  if (!value || typeof value !== 'object' || Array.isArray(value)) {
    throw invalidPluginResponse(path, 'expected a plugin delete result object');
  }
  const result = value as Record<string, unknown>;
  if (typeof result.pluginId !== 'string' || result.pluginId.length === 0
    || result.deleted !== true || typeof result.active !== 'boolean'
    || typeof result.activationStatus !== 'string') {
    throw invalidPluginResponse(path, 'delete result fields do not match the Java contract');
  }
  return result as unknown as JavaPluginDeleteResult;
}


export class AgentEngineClient {
  private baseUrl: string;
  private defaultTimeoutMs: number;
  private secret: string;

  constructor(baseUrl?: string, timeoutMs?: number, secret?: string) {
    this.baseUrl = (baseUrl ?? DEEPANALYZE_CONFIG.agent.engineUrl).replace(/\/+$/, '');
    this.defaultTimeoutMs = timeoutMs ?? DEEPANALYZE_CONFIG.agent.engineTimeoutMs;
    this.secret = secret ?? DEEPANALYZE_CONFIG.agent.engineSecret;
  }

  private authHeaders(
    extra: Record<string, string>,
    sessionId?: string,
    tenantId?: string,
  ): Record<string, string> {
    const headers: Record<string, string> = {
      'X-Engine-Secret': this.secret,
      ...extra,
    };
    if (sessionId) {
      headers['X-Da-Session-Id'] = sessionId;
    }
    if (tenantId) {
      headers['X-Da-Tenant-Id'] = tenantId;
    }
    return headers;
  }

  private async fetchWithRetry(
    url: string,
    init: RequestInit,
    maxRetries = 3,
  ): Promise<Response> {
    // Starting or mutating a task cannot be retried without an idempotency key.
    if (init.method && !['GET', 'HEAD'].includes(init.method.toUpperCase())) { maxRetries = 0; }
    const delays = [1000, 2000, 5000];
    let lastError: Error | null = null;

    for (let attempt = 0; attempt <= maxRetries; attempt++) {
      try {
        const response = await fetch(url, init);
        if ((response.status === 502 || response.status === 503) && attempt < maxRetries) {
          await response.body?.cancel().catch(() => {});
          await new Promise((resolve) => setTimeout(resolve, delays[attempt]));
          continue;
        }
        return response;
      } catch (err) {
        lastError = err instanceof Error ? err : new Error(String(err));
        if (init.signal?.aborted || lastError.name === 'AbortError') {
          throw createConnectionError(lastError);
        }
        if (attempt < maxRetries) {
          await new Promise((resolve) => setTimeout(resolve, delays[attempt]));
          continue;
        }
      }
    }

    throw createConnectionError(lastError ?? new Error('AgentEngine request failed'));
  }

  /** GET /v1/health/detail — read the real degradation-gate instance snapshot. */
  async getDegradationGateHealth(): Promise<DegradationGateHealth | null> {
    const path = "/v1/health/detail";
    const resp = await fetch(`${this.baseUrl}${path}`, {
      headers: this.authHeaders({ Accept: "application/json" }),
      signal: AbortSignal.timeout(5000),
    });
    if (!resp.ok) {
      throw await this.responseError("GET", path, resp);
    }
    const data = await resp.json() as Record<string, any>;
    const gate = data.degradationGate;
    if (!gate || typeof gate !== "object") { return null; }
    if (!["OPEN", "HALF_OPEN", "CLOSED"].includes(gate.state) || typeof gate.instanceId !== "string") {
      throw new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.internal,
        "Invalid degradationGate health payload",
      );
    }
    return {
      enabled: gate.enabled === true,
      state: gate.state,
      instanceId: gate.instanceId,
      sampleCount: Number(gate.sampleCount ?? 0),
      systemFailureCount: Number(gate.systemFailureCount ?? 0),
      systemFailureRate: Number(gate.systemFailureRate ?? 0),
      probeInFlight: gate.probeInFlight === true,
      ...(typeof gate.retryAfterSeconds === "number"
        ? { retryAfterSeconds: gate.retryAfterSeconds }
        : {}),
    };
  }

  /** POST /api/agents/run-coordinated — run a coordinator-driven workflow. */
  async runCoordinated(
    input: string,
    options?: { sessionId?: string; tenantId?: string },
  ): Promise<OrchestratorResult> {
    const payload = await this.postJson(
      '/api/agents/run-coordinated',
      { input, options },
      options?.sessionId,
      options?.tenantId,
    );
    return payload as unknown as OrchestratorResult;
  }

  /** POST /api/agents/resume/:taskId — accept a checkpoint continuation. */
  async resumeTask(
    taskId: string,
    answer: string,
    idempotencyKey: string,
    sessionId?: string,
    tenantId?: string,
    toolCallId?: string,
  ): Promise<ResumeTaskResult> {
    const payload = await this.postJson(
      '/api/agents/resume/' + encodeURIComponent(taskId),
      { answer, ...(toolCallId ? { toolCallId } : {}) },
      sessionId,
      tenantId,
      this.defaultTimeoutMs,
      undefined,
      { 'Idempotency-Key': idempotencyKey },
      true,
    );
    return {
      taskId: (payload.taskId as string | undefined) ?? taskId,
      status: 'resumed',
      duplicate: payload.duplicate === true,
      streamUrl: (payload.streamUrl as string | undefined)
        ?? '/api/agents/stream/' + encodeURIComponent(taskId),
    };
  }

  /** POST /api/agents/internal/model-config/reload — apply the saved settings version. */
  async reloadModelConfig(version: string): Promise<ModelConfigReloadResult> {
    const payload = await this.postJson('/api/agents/internal/model-config/reload', {
      key: 'providers',
      version,
    });
    return {
      accepted: payload.accepted === true || payload.reloaded === true,
      source: payload.source === 'settings' ? 'settings' : 'deployment',
      effectiveVersion: typeof payload.effectiveVersion === 'string' ? payload.effectiveVersion : null,
      ...(typeof payload.reason === 'string' ? { reason: payload.reason } : {}),
    };
  }

  /** POST /api/agents/providers/:id/test — probe the engine's effective provider. */
  async testProvider(providerId: string, tenantId?: string): Promise<EngineProviderTestResult> {
    const payload = await this.postJson(
      '/api/agents/providers/' + encodeURIComponent(providerId) + '/test',
      {},
      undefined,
      tenantId,
    );
    return {
      success: payload.success === true,
      ...(typeof payload.status === 'number' ? { status: payload.status } : {}),
      models: Array.isArray(payload.models)
        ? payload.models.filter((model): model is string => typeof model === 'string')
        : [],
      ...(typeof payload.error === 'string' ? { error: payload.error } : {}),
      ...(typeof payload.warning === 'string' ? { warning: payload.warning } : {}),
    };
  }

  private async openStream(path: string, init: RequestInit, externalSignal?: AbortSignal): Promise<Response> {    const controller = new AbortController();
    const maxMs = Number(process.env.AGENT_ENGINE_STREAM_MAX_MS ?? 7_200_000);
    let idleTimer: ReturnType<typeof setTimeout>;
    const onAbort = () => controller.abort(externalSignal?.reason);
    const activity = () => {
      clearTimeout(idleTimer);
      idleTimer = setTimeout(() => controller.abort(new Error('Agent stream idle timeout')), this.defaultTimeoutMs);
    };
    const totalTimer = setTimeout(() => controller.abort(new Error('Agent stream maximum duration exceeded')), Number.isFinite(maxMs) && maxMs > 0 ? maxMs : 7_200_000);
    const dispose = () => {
      clearTimeout(idleTimer);
      clearTimeout(totalTimer);
      externalSignal?.removeEventListener('abort', onAbort);
    };
    if (externalSignal?.aborted) { onAbort(); }
    else { externalSignal?.addEventListener('abort', onAbort, { once: true }); }
    activity();
    try {
      const response = await this.fetchWithRetry(this.baseUrl + path, { ...init, signal: controller.signal });
      if (!response.body || !response.ok) { dispose(); return response; }
      const reader = response.body.getReader();
      const body = new ReadableStream<Uint8Array>({
        async pull(target) {
          try {
            const next = await reader.read();
            if (next.done) { dispose(); reader.releaseLock(); target.close(); }
            else { activity(); target.enqueue(next.value); }
          } catch (error) { dispose(); reader.releaseLock(); target.error(error); }
        },
        async cancel(reason) {
          dispose(); controller.abort(reason);
          await reader.cancel(reason).catch(() => {});
          try { reader.releaseLock(); } catch { /* A pending read releases in pull. */ }
        },
      });
      return new Response(body, { status: response.status, statusText: response.statusText, headers: response.headers });
    } catch (error) { dispose(); throw error; }
  }

  private async buildRunBody(options: AgentRunOptions): Promise<Record<string, unknown>> {
    const payload: Record<string, unknown> = {};
    const allowedKeys = [
      "sessionId",
      "input",
      "mediaIds",
      "agentType",
      "maxTurns",
      "scope",
      "teamId",
      "settingsRef",
      "sessionMemoryRef",
    ] as const;

    for (const key of allowedKeys) {
      const value = options[key];
      if (value !== undefined) {
        payload[key] = value;
      }
    }
    if (!payload.scope && options.scopeKbIds) { payload.scope = { kbIds: options.scopeKbIds }; }
    payload.runtimeConfig = await this.buildRuntimeConfig(options);
    return payload;
  }

  private async buildRuntimeConfig(options: AgentRunOptions): Promise<RemoteRuntimeConfig> {
    const repos = await getRepos();
    const [mcpServers, hooks, agentSettings] = await Promise.all([
      this.readSettingArray(repos.settings, "mcp_servers", "mcp_servers"),
      this.readSettingArray(repos.settings, "agent_hooks", "agent_hooks"),
      this.readAgentSettings(repos.settings),
    ]);
    const tenantId = options.tenantId ?? "default-user";
    const fingerprintPayload = JSON.stringify(agentSettings === undefined
      ? { mcpServers, hooks }
      : { mcpServers, hooks, agentSettings });
    const configFingerprint = createHmac("sha256", RUNTIME_CONFIG_FINGERPRINT_SALT)
      .update(fingerprintPayload)
      .digest("hex");

    return {
      version: 1,
      tenantId,
      sessionId: options.sessionId,
      configFingerprint,
      mcpServers,
      hooks,
      ...(agentSettings === undefined ? {} : { agentSettings }),
    };
  }

  private async readAgentSettings(
    settings: { get(key: string): Promise<string | null> },
  ): Promise<AgentSettings | undefined> {
    const raw = await settings.get("agent_settings");
    if (raw === null || raw === "") {
      return undefined;
    }
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw) as unknown;
    } catch (err) {
      if (err instanceof SyntaxError) {
        throw new Error("agent_settings contains invalid JSON");
      }
      throw err;
    }
    if (parsed === null || typeof parsed !== 'object' || Array.isArray(parsed)) {
      throw new Error("agent_settings must contain a JSON object");
    }
    return { ...DEFAULT_AGENT_SETTINGS, ...parsed } as AgentSettings;
  }

  private async readSettingArray(
    settings: { get(key: string): Promise<string | null> },
    key: string,
    displayName: string,
  ): Promise<unknown[]> {
    const raw = await settings.get(key);
    if (raw === null || raw === "") {
      return [];
    }
    try {
      const parsed = JSON.parse(raw) as unknown;
      if (!Array.isArray(parsed)) {
        throw new Error(`${displayName} must be a JSON array`);
      }
      return parsed;
    } catch (err) {
      if (err instanceof SyntaxError) {
        throw new Error(`${displayName} contains invalid JSON`);
      }
      throw err;
    }
  }


  private async postJson(
    path: string,
    body: Record<string, unknown>,
    sessionId?: string,
    tenantId?: string,
    timeoutMs = this.defaultTimeoutMs,
    trustedHeaders?: Headers,
    extraHeaders?: Record<string, string>,
    preserveResponseStatus = false,
  ): Promise<Record<string, unknown>> {
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'POST',
      headers: this.authHeaders({
        'Content-Type': 'application/json',
        // Only server-derived delegation identity may accompany internal reloads.
        ...Object.fromEntries([...(trustedHeaders ?? new Headers())].filter(([name]) =>
          ['x-da-auth-user', 'x-da-tenant-id', 'x-da-user-id'].includes(name.toLowerCase()))),
        ...extraHeaders,
      }, sessionId, tenantId),
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (!response.ok) {
      throw await this.responseError('POST', path, response, preserveResponseStatus);
    }
    return (await response.json()) as Record<string, unknown>;
  }

  private async getJson(
    path: string,
    sessionId?: string,
    tenantId?: string,
    timeoutMs = this.defaultTimeoutMs,
    throwOnNotFound = false,
  ): Promise<unknown | null> {
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'GET',
      headers: this.authHeaders({ Accept: 'application/json' }, sessionId, tenantId),
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (response.status === 404) {
      if (throwOnNotFound) {
        throw await this.responseError('GET', path, response, true);
      }
      return null;
    }
    if (!response.ok) {
      throw await this.responseError('GET', path, response);
    }
    return await response.json();
  }

  private async putJson(
    path: string,
    body: Record<string, unknown>,
  ): Promise<Record<string, unknown>> {
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'PUT',
      headers: this.authHeaders({ 'Content-Type': 'application/json' }),
      body: JSON.stringify(body),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    if (!response.ok) {
      throw await this.responseError('PUT', path, response);
    }
    return (await response.json()) as Record<string, unknown>;
  }

  private async deleteJson(path: string): Promise<Record<string, unknown>> {
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'DELETE',
      headers: this.authHeaders({ Accept: 'application/json' }),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    if (!response.ok) {
      throw await this.responseError('DELETE', path, response);
    }
    return (await response.json()) as Record<string, unknown>;
  }

  private async readPluginResponse(
    method: string,
    path: string,
    response: Response,
  ): Promise<unknown> {
    if (!response.ok) {
      throw await this.responseError(method, path, response, true);
    }
    try {
      return await response.json();
    } catch {
      throw invalidPluginResponse(`${method} ${path}`, 'expected a JSON response body');
    }
  }

  async health(): Promise<boolean> {
    try {
      const response = await fetch(this.baseUrl + '/ready', {
        headers: { Accept: 'application/json' },
        signal: AbortSignal.timeout(Math.min(this.defaultTimeoutMs, 5000)),
      });
      if (!response.ok) { return false; }
      const { engineReady } = await import('../../../server/remote-readiness.js');
      return engineReady(await response.json());
    } catch {
      return false;
    }
  }

  async readyCheck(): Promise<EngineReadiness> {
    const response = await this.fetchWithRetry(this.baseUrl + '/ready', {
      headers: { Accept: 'application/json' },
      signal: AbortSignal.timeout(Math.min(this.defaultTimeoutMs, 5000)),
    });
    if (!response.ok) {
      throw await this.responseError('GET', '/ready', response);
    }
    const payload = (await response.json()) as Record<string, unknown>;
    const components = (payload.components ?? {}) as Record<string, unknown>;
    const { engineReady } = await import('../../../server/remote-readiness.js');
    return {
      ready: engineReady(payload),
      db: asBoolean(payload.db) || components.pg === 'up',
      model: asBoolean(payload.model) || components.model === 'up',
      media: asBoolean(payload.media) || components.media === 'up',
      toolRegistry: asBoolean(payload.toolRegistry) || components.toolRegistry === 'up',
    };
  }

  async runSingle(options: AgentRunOptions): Promise<AgentResult> {
    const payload = await this.postJson(
      '/api/agents/run',
      await this.buildRunBody(options),
      options.sessionId,
      options.tenantId,
    );
    return this.normalizeResult(payload);
  }

  async *runStream(options: AgentRunOptions): AsyncGenerator<AgentEvent, AgentResult> {
    const response = await this.openStream('/api/agents/run-stream', {
      method: 'POST',
      headers: this.authHeaders(
        { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
        options.sessionId,
        options.tenantId,
      ),
      body: JSON.stringify(await this.buildRunBody(options)),
    }, options.signal);
    if (!response.ok) {
      throw await this.responseError('POST', '/api/agents/run-stream', response);
    }
    if (!response.body) {
      throw new AgentEngineError(undefined, 'AgentEngine stream response has no body');
    }
    return yield* this.consumeSse(response);
  }

  async proxyStream(
    taskId: string,
    lastEventId?: string | null,
    sessionId?: string,
    tenantId?: string,
    signal?: AbortSignal,
  ): Promise<Response> {
    const headers = this.authHeaders({ Accept: 'text/event-stream' }, sessionId, tenantId);
    if (lastEventId) {
      headers['Last-Event-ID'] = lastEventId;
    }
    return this.openStream(
      '/api/agents/stream/' + encodeURIComponent(taskId),
      { headers },
      signal,
    );
  }

  async readAskUser(
    taskId: string,
    sessionId?: string,
    tenantId?: string,
  ): Promise<AgentEngineAskUser> {
    const response = await this.proxyStream(taskId, null, sessionId, tenantId);
    if (!response.ok) {
      throw await this.responseError(
        'GET',
        '/api/agents/stream/' + encodeURIComponent(taskId),
        response,
      );
    }
    if (!response.body) {
      throw new AgentEngineError(undefined, 'AgentEngine stream response has no body');
    }

    for await (const frame of readSseFrames(response.body)) {
      const parsed = this.parseSseFrame(frame);
      const payload = parsed.data ? normalizeRemoteSsePayload(parsed, JSON.parse(parsed.data)) : undefined;
      if (!payload) { continue; }
      const event = normalizeRemoteSsePayload(this.parseSseFrame(frame), payload);
      if (event.type === 'ask_user') { return this.extractAskUser(event); }
      if (event.type === 'error') { throw this.sseError(event); }
      if (event.type === 'done') { return {}; }
    }

    return {};
  }

  async pushStream(options: AgentPushStreamOptions): Promise<Response> {
    const params = new URLSearchParams();
    for (const kbId of options.kbIds ?? []) {
      params.append('kbIds', kbId);
    }
    for (const workflowId of options.workflowIds ?? []) {
      params.append('workflowIds', workflowId);
    }
    const query = params.toString() !== '' ? '?' + params.toString() : '';
    return this.openStream('/api/agents/push-stream' + query, {
      headers: this.authHeaders({ Accept: 'text/event-stream' }, options.sessionId, options.tenantId),
    }, options.signal);
  }

  async cancel(taskId: string, sessionId?: string, tenantId?: string): Promise<boolean> {
    const payload = await this.postJson(
      '/api/agents/cancel/' + encodeURIComponent(taskId),
      {},
      sessionId,
      tenantId,
    );
    return payload.status === 'cancelled';
  }

  async resolveUserAnswer(
    taskId: string,
    answer: string,
    sessionId?: string,
    tenantId?: string,
    toolCallId?: string,
  ): Promise<boolean> {
    const payload = await this.postJson(
      '/api/agents/answer/' + encodeURIComponent(taskId),
      { answer, ...(toolCallId ? { toolCallId } : {}) },
      sessionId,
      tenantId,
    );
    return payload.status === 'answered';
  }

  async injectMessage(
    taskId: string,
    message: string,
    sessionId?: string,
    tenantId?: string,
  ): Promise<InjectMessageResult> {
    const payload = await this.postJson(
      '/api/agents/inject/' + encodeURIComponent(taskId),
      { message },
      sessionId,
      tenantId,
    );
    return {
      success: payload.status === 'injected',
      queueLength: asNumber(payload.queueLength),
    };
  }

  async getTaskStatus(
    taskId: string,
    sessionId?: string,
    tenantId?: string,
    options: { onNotFound?: 'null' | 'throw' } = {},
  ): Promise<AgentTask | null> {
    const payload = await this.getJson(
      '/api/agents/status/' + encodeURIComponent(taskId),
      sessionId,
      tenantId,
      Math.min(this.defaultTimeoutMs, 3000),
      options.onNotFound === 'throw',
    );
    return payload ? this.normalizeTask(payload as AgentTask) : null;
  }

  async listSessionTasks(sessionId: string, tenantId?: string): Promise<AgentTask[]> {
    const payload = await this.getJson(
      '/api/agents/tasks/' + encodeURIComponent(sessionId),
      sessionId,
      tenantId,
    );
    return Array.isArray(payload)
      ? payload.map((task) => this.normalizeTask(task as AgentTask))
      : [];
  }

  async waitForUserAnswer(taskId: string, sessionId?: string): Promise<string> {
    const payload = await this.postJson(
      '/api/agents/wait-user-answer/' + encodeURIComponent(taskId),
      {},
      sessionId,
    );
    return typeof payload.answer === 'string' ? payload.answer : '';
  }

  private async loadSkillForRun(options: SkillRunOptions): Promise<SkillDetail> {
    if (options.useAgentSkills) {
      const repos = await getRepos();
      const repo = options.tenantId
        ? repos.forTenant(options.tenantId).agentSkill
        : repos.agentSkill;
      const row = await repo.get(options.skillId);
      if (!row || row.isActive === false) {
        throw new AgentEngineError(
          undefined,
          `Agent skill "${options.skillId}" not found or inactive.`,
          { httpStatusOverride: 404 },
        );
      }
      return {
        id: row.id,
        name: row.name,
        prompt: row.prompt,
        tools: Array.isArray(row.tools) ? row.tools : ['*'],
        variables: extractSkillVariables(row.prompt),
      };
    }

    const skill = await this.getSkill(options.skillId, options.tenantId);
    if (!skill) {
      throw new AgentEngineError(
        undefined,
        `Skill "${options.skillId}" not found.`,
        { httpStatusOverride: 404 },
      );
    }
    return skill;
  }

  async prepareSkillRun(options: SkillRunOptions): Promise<AgentRunOptions> {
    const skill = await this.loadSkillForRun(options);
    const resolvedPrompt = resolveSkillPrompt(
      skill.prompt,
      options.variables ?? {},
    );
    const input = options.input
      ? `${resolvedPrompt}\n\nUser task:\n${options.input}`
      : resolvedPrompt;
    return {
      input,
      sessionId: options.sessionId,
      tenantId: options.tenantId,
      agentType: 'general',
      ...(options.kbId ? { scopeKbIds: [options.kbId] } : {}),
    };
  }

  async *runSkill(options: SkillRunOptions): AsyncGenerator<AgentEvent, AgentResult> {
    return yield* this.runStream(await this.prepareSkillRun(options));
  }

  async listTools(): Promise<ToolInfo[]> {
    const payload = await this.getJson('/api/agents/tools');
    const tools = Array.isArray(payload)
      ? payload
      : payload !== null && typeof payload === 'object'
        ? (payload as Record<string, unknown>).tools
        : undefined;
    if (!Array.isArray(tools)) {
      throw new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.internal,
        'Invalid tools response: expected an array or an object with a tools array',
        { context: 'AgentEngine GET /api/agents/tools response contract violation' },
      );
    }
    return tools as ToolInfo[];
  }

  async listPlugins(): Promise<JavaPluginState[]> {
    const path = '/api/agents/plugins';
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'GET',
      headers: this.authHeaders({ Accept: 'application/json' }),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    const payload = await this.readPluginResponse('GET', path, response);
    if (!Array.isArray(payload)) {
      throw invalidPluginResponse(`GET ${path}`, 'expected an array of plugin states');
    }
    return payload.map((state) => requirePluginState(state, `GET ${path}`));
  }

  async getPlugin(pluginId: string): Promise<JavaPluginState | null> {
    const path = '/api/agents/plugins/' + encodeURIComponent(pluginId);
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'GET',
      headers: this.authHeaders({ Accept: 'application/json' }),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    if (response.status === 404) {
      await response.body?.cancel().catch(() => {});
      return null;
    }
    return requirePluginState(
      await this.readPluginResponse('GET', path, response),
      `GET ${path}`,
    );
  }

  async installPluginPackage(zip: Uint8Array): Promise<JavaPluginState> {
    const path = '/api/agents/plugins/packages';
    const bytes = new Uint8Array(zip.byteLength);
    bytes.set(zip);
    const form = new FormData();
    form.append('file', new Blob([bytes.buffer], { type: 'application/zip' }), 'plugin.zip');
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'POST',
      headers: this.authHeaders({
        Accept: 'application/json',
        'X-Request-Id': randomBytes(16).toString('hex'),
      }),
      body: form,
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    return requirePluginState(
      await this.readPluginResponse('POST', path, response),
      `POST ${path}`,
    );
  }

  async setPluginEnabled(pluginId: string, enabled: boolean): Promise<JavaPluginState> {
    const path = '/api/agents/plugins/' + encodeURIComponent(pluginId) + '/enabled';
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'PUT',
      headers: this.authHeaders({ 'Content-Type': 'application/json', Accept: 'application/json' }),
      body: JSON.stringify({ enabled }),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    return requirePluginState(
      await this.readPluginResponse('PUT', path, response),
      `PUT ${path}`,
    );
  }

  async deletePlugin(pluginId: string): Promise<JavaPluginDeleteResult> {
    const path = '/api/agents/plugins/' + encodeURIComponent(pluginId);
    const response = await this.fetchWithRetry(this.baseUrl + path, {
      method: 'DELETE',
      headers: this.authHeaders({ Accept: 'application/json' }),
      signal: AbortSignal.timeout(this.defaultTimeoutMs),
    });
    return requirePluginDeleteResult(
      await this.readPluginResponse('DELETE', path, response),
      `DELETE ${path}`,
    );
  }

  async listSkills(pluginId?: string): Promise<SkillInfo[]> {
    const payload = await this.getJson('/api/agents/skills' + (pluginId ? '?pluginId=' + encodeURIComponent(pluginId) : ''));
    const skills = Array.isArray(payload) ? payload : (payload as Record<string, unknown> | null)?.skills;
    return Array.isArray(skills)
      ? skills.map(normalizeSkillInfo).filter((skill): skill is SkillInfo => skill !== null)
      : [];
  }

  async listActiveSkills(): Promise<SkillInfo[]> {
    const payload = await this.getJson('/api/agents/skills/active');
    const skills = Array.isArray(payload)
      ? payload
      : (payload as Record<string, unknown> | null)?.skills;
    return Array.isArray(skills)
      ? skills.map(normalizeSkillInfo).filter((skill): skill is SkillInfo => skill !== null)
      : [];
  }

  async getSkill(skillId: string, tenantId?: string): Promise<SkillDetail | null> {
    const payload = await this.getJson(
      '/api/agents/skills/' + encodeURIComponent(skillId),
      undefined,
      tenantId,
    );
    if (!payload) { return null; }
    const skill = (payload as Record<string, unknown>).skill ?? payload;
    return normalizeSkillDetail(skill);
  }

  async resolveSkill(
    skillId: string,
    variables: Record<string, string>,
    tenantId?: string,
  ): Promise<SkillResolveResult> {
    const skill = await this.getSkill(skillId, tenantId);
    if (!skill) {
      throw new AgentEngineError(
        undefined,
        `Skill "${skillId}" not found.`,
        { httpStatusOverride: 404 },
      );
    }
    return {
      skillId,
      resolvedPrompt: resolveSkillPrompt(skill.prompt, variables),
      tools: skill.tools,
    };
  }

  async reloadConfig(scope: string, headers?: Headers): Promise<ConfigReloadResult> {
    if (scope !== 'providers') {
      return {
        reloaded: false,
        scope,
        reason: 'This setting is included in the next Java task snapshot; no immediate reload is required.',
      };
    }

    const payload = await this.postJson(
      '/api/agents/internal/model-config/reload',
      { key: 'providers', version: new Date().toISOString() },
      undefined,
      undefined,
      this.defaultTimeoutMs,
      headers,
    );
    const accepted = payload.accepted === true || payload.reloaded === true;
    return {
      reloaded: accepted,
      accepted,
      scope,
      effectiveVersion: asOptionalString(payload.effectiveVersion),
      reason: asOptionalString(payload.reason),
    };
  }

  async reconcileSkills(
    tenantId: string,
    options?: AgentSkillReconcileOptions,
  ): Promise<AgentSkillReconcileResult> {
    const resp = await this.postJson(
      '/api/agents/skills/reconcile',
      { reason: "skill_changed", ...(options?.names?.length ? { names: options.names } : {}) },
      undefined,
      tenantId,
      options?.timeoutMs,
    );
    return {
      status: typeof resp.status === "string" ? resp.status : "pending",
      ...(typeof resp.rebuilt === "number" ? { rebuilt: resp.rebuilt } : {}),
      ...(typeof resp.removed === "number" ? { removed: resp.removed } : {}),
      ...(typeof resp.tenantId === "string" ? { tenantId: resp.tenantId } : {}),
      ...(typeof resp.appliedRevision === "string" ? { appliedRevision: resp.appliedRevision } : {}),
      ...(typeof resp.syncedAt === "string" ? { syncedAt: resp.syncedAt } : {}),
    };
  }


  private normalizeResult(payload: Record<string, unknown>): AgentResult {
    if (payload.result && typeof payload.result === "object") { payload = { ...payload, ...payload.result as Record<string, unknown> }; }
    const usage = payload.usage as Record<string, unknown> | undefined;
    const options = Array.isArray(payload.options)
      ? payload.options.filter((option): option is string => typeof option === 'string')
      : undefined;
    const toolCalls = Array.isArray(payload.toolCalls)
      ? payload.toolCalls as AgentResult['toolCalls']
      : undefined;
    const error = asOptionalString(payload.error);
    const code = asOptionalString(payload.code ?? payload.errorCode);
    return {
      taskId: String(payload.taskId ?? ''),
      status: this.normalizeStatus(payload.status, payload.resumeState ?? payload.resume_state),
      output: typeof payload.output === 'string' ? payload.output : '',
      ...(error ? { error } : {}),
      ...(code ? { code } : {}),
      ...this.extractAskUser(payload),
      options: this.extractAskUser(payload).options,
      toolCallsCount: asNumber(payload.toolCallsCount),
      turnsUsed: asNumber(payload.turnsUsed),
      usage: {
        inputTokens: asNumber(usage?.inputTokens ?? usage?.input_tokens),
        outputTokens: asNumber(usage?.outputTokens ?? usage?.output_tokens),
        ...(typeof usage?.cachedTokens === 'number' ? { cachedTokens: usage.cachedTokens } : {}),
        ...(typeof usage?.cacheReadTokens === 'number' ? { cacheReadTokens: usage.cacheReadTokens } : {}),
        ...(typeof usage?.cacheCreationTokens === 'number' ? { cacheCreationTokens: usage.cacheCreationTokens } : {}),
      },
      toolCalls,
    };
  }

  private normalizeStatus(status: unknown, resumeState?: unknown): AgentStatus | undefined {
    const rawStatus = typeof status === 'string' ? status : undefined;
    if (rawStatus === 'completed' || rawStatus === 'failed' || rawStatus === 'cancelled') {
      return rawStatus;
    }

    if (rawStatus === 'running' && resumeState === 'awaiting_answer') {
      return 'awaiting_answer';
    }
    return rawStatus as AgentStatus | undefined;
  }

  private normalizeTask(task: AgentTask): AgentTask {
    const payload = task as unknown as Record<string, unknown>;
    return {
      ...task,
      status: this.normalizeStatus(
        payload.status,
        payload.resumeState ?? payload.resume_state,
      ) ?? 'pending',
    };
  }

  private extractAskUser(payload: Record<string, unknown>): AgentEngineAskUser {
    const options = (value: unknown): AgentAskUserOption[] | undefined => Array.isArray(value) ? value.filter((item): item is AgentAskUserOption => typeof item === 'string' || (!!item && typeof item === 'object' && typeof item.label === 'string')) : undefined;
    return {
      ...(typeof payload.question === 'string' ? { question: payload.question } : {}),
      ...(options(payload.options) ? { options: options(payload.options) } : {}),
      ...(Array.isArray(payload.questions) ? { questions: payload.questions.filter((item): item is AgentAskUserQuestion => !!item && typeof item === 'object' && typeof item.question === 'string') } : {}),
      ...(typeof payload.kind === 'string' ? {kind:payload.kind} : {}),
      ...(typeof payload.toolName === 'string' ? {toolName:payload.toolName} : {}),
      ...(typeof payload.toolCallId === 'string' ? {toolCallId:payload.toolCallId} : {}),
    };
  }

  private parseSseFrame(raw: string): SseFrame {
    return parseSseFrame(raw);
  }

  private async responseError(
    method: string,
    path: string,
    response: Response,
    preserveResponseStatus = false,
  ): Promise<AgentEngineError> {
    const text = await response.text().catch(() => '');
    let payload: Record<string, unknown> = {};
    try {
      const parsed = JSON.parse(text) as unknown;
      if (parsed && typeof parsed === 'object') {
        payload = parsed as Record<string, unknown>;
      }
    } catch {
      // HTTP status is sufficient for non-JSON errors.
    }

    const rawCode = payload.code ?? payload.errorCode;
    const code = isAgentEngineErrorCode(rawCode)
      ? rawCode
      : inferAgentEngineErrorCode(response.status);
    const message =
      (payload.error as string | undefined) ??
      (payload.message as string | undefined) ??
      (text ? `HTTP ${response.status}: ${text}` : `HTTP ${response.status}`);

    const supportedStatus = [400, 401, 403, 404, 408, 409, 413, 500, 503].includes(response.status);
    return new AgentEngineError(code, message, {
      context: `AgentEngine ${method} ${path} failed`,
      responseStatus: response.status,
      ...(typeof rawCode === 'string' && rawCode ? { engineCode: rawCode } : {}),
      ...(preserveResponseStatus && supportedStatus
        ? { httpStatusOverride: response.status as AgentEngineError["httpStatus"] }
        : {}),
    });
  }

  private sseError(payload: Record<string, unknown>): AgentEngineError {
    const rawCode = payload.code ?? payload.errorCode;
    const code = isAgentEngineErrorCode(rawCode) ? rawCode : undefined;
    const message =
      (payload.error as string | undefined) ??
      (payload.message as string | undefined) ??
      'Unknown AgentEngine error';
    return new AgentEngineError(code, message);
  }

  private async *consumeSse(response: Response): AsyncGenerator<AgentEvent, AgentResult> {
    let result: AgentResult | null = null;
    let streamError: AgentEngineError | null = null;
    let streamErrorPayload: Record<string, unknown> | null = null;
    let previous: Record<string, unknown> | undefined;
    let hasFinalOutput = false;
    const configuredStallMs = Number(process.env.AGENT_ENGINE_STREAM_STALL_MS ?? 300_000);
    const stallMs = Number.isFinite(configuredStallMs) && configuredStallMs > 0 ? configuredStallMs : 300_000;
    for await (const frame of readSseFrames(response.body!, {
      stopAfterFrame: (frame) => {
        const payload = this.parseFrame(frame);
        return payload !== undefined && this.awaitingAnswerPayload(payload) !== undefined;
      },
      stopAfterIdleMs: 100,
      progressTimeoutMs: stallMs,
      isProgressFrame: (frame) => this.parseFrame(frame) !== undefined,
      createProgressTimeoutError: () => new AgentEngineError(
        AGENT_ENGINE_ERROR_CODES.timeout,
        `Agent engine produced no business events for ${stallMs}ms; task status requires reconciliation`,
      ),
    })) {
      const payload = this.parseFrame(frame);
      if (!payload) { continue; }
      if (payload.type === 'error') {
        streamError = this.sseError(payload);
        streamErrorPayload = payload;
        yield payload as AgentEvent;
        continue;
      }
      if (payload.type === 'complete') { previous = mergeRemoteTerminalPayload(payload, previous); }
      if (hasTerminalOutput(payload)) { hasFinalOutput = true; }
      const awaitingAnswer = this.awaitingAnswerPayload(payload);
      if (payload.type === 'done' || payload.type === 'task_complete') {
        const terminalPayload = mergeRemoteTerminalPayload(payload, previous);
        if (hasTerminalOutput(terminalPayload)) { hasFinalOutput = true; }
        result = this.normalizeResult(terminalPayload);
        if (streamError) {
          result = {
            ...result,
            status: 'failed',
            error: result.error
              ?? asOptionalString(streamErrorPayload.error)
              ?? streamError.engineMessage,
            code: result.code
              ?? asOptionalString(streamErrorPayload.code)
              ?? asOptionalString(streamErrorPayload.errorCode)
              ?? streamError.code,
          };
        } else if ((result.status ?? 'completed') === 'completed' && !hasFinalOutput) {
          result = {
            ...result,
            status: 'failed',
            error: 'Agent engine completed without a final answer or artifact; the run may have ended immediately after thinking.',
            code: result.code ?? AGENT_ENGINE_ERROR_CODES.internal,
          };
        }
        break;
      }
      yield payload as AgentEvent;
      if (awaitingAnswer && !result) {
        result = this.normalizeResult(awaitingAnswer);
      }
    }

    if (result) { return result; }
    if (streamError) { throw streamError; }
    if (!result) {
      throw new AgentEngineError(undefined, 'AgentEngine stream ended without done event');
    }
  }

  /** Java keeps an interrupted task alive and deliberately emits no `done`. */
  private awaitingAnswerPayload(payload: Record<string, unknown>): Record<string, unknown> | undefined {
    if (payload.type === 'ask_user') {
      return { ...payload, status: 'awaiting_answer' };
    }
    if (payload.type === 'awaiting_answer') {
      return payload;
    }
    if (payload.type !== 'task_interaction') {
      return undefined;
    }

    const interaction = payload.interaction;
    const source = interaction && typeof interaction === 'object' && !Array.isArray(interaction)
      ? interaction as Record<string, unknown>
      : payload;
    return {
      ...payload,
      ...source,
      taskId: String(payload.taskId ?? source.taskId ?? ''),
      status: 'awaiting_answer',
      question: source.question ?? source.message ?? payload.question ?? payload.message,
    };
  }

  private parseFrame(frame: string): Record<string, unknown> | undefined {
    const parsed = this.parseSseFrame(frame);
    if (!parsed.data) {
      return undefined;
    }
    const payload = JSON.parse(parsed.data) as Record<string, unknown>;
    return normalizeRemoteSsePayload(parsed, payload);
  }
}

/** One terminal contract for live execution and a reconnected Java replay. */
export function mergeRemoteTerminalPayload(payload: Record<string, unknown>, previous?: Record<string, unknown>): Record<string, unknown> {
  const { result, ...outer } = payload;
  const inner = result && typeof result === 'object' && !Array.isArray(result) ? result as Record<string, unknown> : {};
  return { ...previous, ...outer, ...inner, type: outer.type };
}

export function normalizeRemoteSsePayload(
    parsed: SseFrame,
    payload: Record<string, unknown>,
): Record<string, unknown> {
    const normalized = { ...payload };
    if (parsed.id !== undefined) { normalized.sseId = parsed.id; }
    const isEnvelopeEvent = parsed.event === "agent_event" || parsed.event === "workflow_event" || parsed.event === "message";
    const eventName = isEnvelopeEvent ? undefined : parsed.event;
    const payloadType = typeof normalized.type === "string" ? normalized.type : undefined;
    if (parsed.event === "push_content" && payloadType && payloadType !== "push_content" && !normalized.pushType) {
      normalized.pushType = payloadType;
    }
    const eventType = (isEnvelopeEvent ? payloadType : undefined) ?? eventName ?? payloadType ?? parsed.event;

    if (eventType === "content_delta") {
      normalized.type = "text_delta";
    } else if (eventType === "agent_error") {
      normalized.type = "error";
    } else if (eventType === "agent_result") {
      normalized.type = "task_complete";
    } else {
      normalized.type = eventType;
    }

    if (normalized.type === "tool_call") {
      normalized.turn ??= 0;
    }
    if (normalized.type === "tool_result") {
      normalized.turn ??= 0;
      normalized.result ??= normalized.output ?? "";
    }

    return normalized;

}
