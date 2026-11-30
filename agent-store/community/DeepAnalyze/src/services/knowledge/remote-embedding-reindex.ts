// SPDX-License-Identifier: Apache-2.0
import { createHash } from "node:crypto";
import { getRepos } from "../../store/repos/index.js";
import { getPool } from "../../store/pg.js";
import { DEEPANALYZE_CONFIG } from "../../core/config.js";
import { platformCronRequest } from "../cron/platform-pull.js";
import { logWarn } from "../../utils/logger.js";

export const EMBEDDING_REINDEX_REQUEST_KEY = "embedding_reindex_request";
export interface EmbeddingReindexRequest {
  generation: string;
  providerId: string;
  state: "pending" | "dispatched" | "superseded";
  requestedAt: string;
  jobIds?: string[];
}
export function parseEmbeddingReindexRequest(raw: string | null): EmbeddingReindexRequest | null {
  if (!raw) return null;
  const value = JSON.parse(raw) as EmbeddingReindexRequest;
  if (!value || !/^[A-Za-z0-9_-]{1,128}$/.test(value.generation) || typeof value.providerId !== "string"
    || !value.providerId || value.providerId.length > 256 || !["pending", "dispatched", "superseded"].includes(value.state)) {
    throw new Error("Invalid persisted embedding maintenance request");
  }
  return { generation: value.generation, providerId: value.providerId, state: value.state, requestedAt: value.requestedAt,
    ...(Array.isArray(value.jobIds) ? { jobIds: value.jobIds } : {}) };
}
export function embeddingReindexJobId(generation: string, tenantId: string, kbId: string): string {
  return "embedding-" + createHash("sha256").update(JSON.stringify([generation, tenantId, kbId])).digest("hex");
}

export class RemoteEmbeddingReindexWorker {
  private timer: ReturnType<typeof setInterval> | undefined;
  private running: Promise<void> | null = null;
  constructor(private readonly deps = {
    repos: getRepos, pool: getPool, request: platformCronRequest,
    profile: () => process.env.DA_REMOTE_PROFILE || "knowledge", platformUrl: () => DEEPANALYZE_CONFIG.toolPlatformUrl,
  }) {}
  async state(): Promise<EmbeddingReindexRequest | null> {
    return parseEmbeddingReindexRequest(await (await this.deps.repos()).settings.get(EMBEDDING_REINDEX_REQUEST_KEY));
  }
  start(): void {
    if (this.timer || this.deps.profile() !== "knowledge") return;
    void this.flush();
    this.timer = setInterval(() => void this.flush(), 60_000);
    this.timer.unref?.();
  }
  stop(): void { if (this.timer) clearInterval(this.timer); this.timer = undefined; }
  flush(): Promise<void> {
    if (this.deps.profile() !== "knowledge") return Promise.resolve();
    this.running ??= this.dispatch().catch(() => {
      // The request stays pending in settings; avoid logging credentials/remote response bodies.
      logWarn("[Knowledge] Remote embedding maintenance remains pending; check platform and KB ownership");
    }).finally(() => { this.running = null; });
    return this.running;
  }
  private async dispatch(): Promise<void> {
    const repos = await this.deps.repos();
    const intent = parseEmbeddingReindexRequest(await repos.settings.get(EMBEDDING_REINDEX_REQUEST_KEY));
    if (!intent || intent.state !== "pending") return;
    const current = (await repos.settings.getProviderSettings()).defaults?.embedding;
    const jobIds: string[] = [];
    const state = current === intent.providerId ? "dispatched" : "superseded";
    if (state === "dispatched") {
      for (const kb of await repos.knowledgeBase.list()) {
        const tenantId = kb.tenantId;
        if (!tenantId) throw new Error("Knowledge base tenant is required for maintenance");
        const id = embeddingReindexJobId(intent.generation, tenantId, kb.id);
        await this.deps.request(this.deps.platformUrl(), tenantId, "/v1/cron/embedding-reindex", {
          method: "POST", body: JSON.stringify({ id, kbId: kb.id, generation: intent.generation, providerId: intent.providerId }),
        });
        jobIds.push(id);
      }
    }
    await (await this.deps.pool()).query(
      "UPDATE settings SET value=value || $2::jsonb,updated_at=now() WHERE key=$1 AND value->>'generation'=$3 AND value->>'state'='pending'",
      [EMBEDDING_REINDEX_REQUEST_KEY, JSON.stringify({ state, jobIds }), intent.generation],
    );
  }
}

let worker: RemoteEmbeddingReindexWorker | undefined;
export function getRemoteEmbeddingReindexWorker(): RemoteEmbeddingReindexWorker { return worker ??= new RemoteEmbeddingReindexWorker(); }
