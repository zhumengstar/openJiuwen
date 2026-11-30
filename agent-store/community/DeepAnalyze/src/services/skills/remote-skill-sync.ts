import { query } from "../../store/pg.js";
import { AgentEngineClient, type AgentSkillReconcileResult } from "../agent/engine/agent-engine-client.js";

export type RemoteSkillSync =
  | { status: "ok"; mode: "compatibility"; rebuilt?: number; removed?: number; syncedAt?: string; executionVerified: false }
  | { status: "pending"; mode: "compatibility"; reason: "engine_unreachable" | "reconcile_rejected" | "global_reconcile_unsupported"; executionVerified: false };

type Row = Record<string, unknown>;
type Query = (sql: string, params?: unknown[]) => Promise<{ rows: Row[]; rowCount?: number | null }>;
interface Dependencies {
  query: Query;
  reconcile: (tenantId: string, names?: string[]) => Promise<AgentSkillReconcileResult>;
}

/**
 * Compatibility-mode reconciliation. Legacy Java answers do not carry a tenant
 * snapshot revision, so this only records that a named reconcile request ran.
 */
export class RemoteSkillSyncWorker {
  private readonly lastRequests = new Map<string, RemoteSkillSync>();

  constructor(private readonly deps: Dependencies) {}

  async reconcileTenant(tenantId: string, names?: string[]): Promise<RemoteSkillSync> {
    if (!names?.length) {
      const rejected: RemoteSkillSync = {
        status: "pending", mode: "compatibility", reason: "global_reconcile_unsupported",
        executionVerified: false,
      };
      this.lastRequests.set(tenantId, rejected);
      return rejected;
    }
    try {
      const result = await this.deps.reconcile(tenantId, names);
      if (result.status !== "ok" || (result.tenantId !== undefined && result.tenantId !== tenantId)) {
        const rejected: RemoteSkillSync = {
          status: "pending", mode: "compatibility", reason: "reconcile_rejected",
          executionVerified: false,
        };
        this.lastRequests.set(tenantId, rejected);
        return rejected;
      }
      const accepted: RemoteSkillSync = {
        status: "ok", mode: "compatibility",
        ...(typeof result.rebuilt === "number" ? { rebuilt: result.rebuilt } : {}),
        ...(typeof result.removed === "number" ? { removed: result.removed } : {}),
        ...(typeof result.syncedAt === "string" ? { syncedAt: result.syncedAt } : {}),
        executionVerified: false,
      };
      this.lastRequests.set(tenantId, accepted);
      return accepted;
    } catch {
      const unreachable: RemoteSkillSync = {
        status: "pending", mode: "compatibility", reason: "engine_unreachable",
        executionVerified: false,
      };
      this.lastRequests.set(tenantId, unreachable);
      return unreachable;
    }
  }

  async state(tenantId: string): Promise<Row | undefined> {
    const { rows } = await this.deps.query(`SELECT desired_generation, applied_generation,
      applied_revision, attempts, next_attempt_at FROM skill_sync_state WHERE tenant_id = $1`, [tenantId]);
    return rows[0];
  }

  lastRequest(tenantId: string): RemoteSkillSync | undefined {
    return this.lastRequests.get(tenantId);
  }

  /** Kept for compatibility with the old lifecycle call sites; timers are disabled. */
  start(): void {
  }

  stop(): void {
  }
}

let worker: RemoteSkillSyncWorker | undefined;
export function getRemoteSkillSyncWorker(): RemoteSkillSyncWorker {
  worker ??= new RemoteSkillSyncWorker({
    query,
    reconcile: (tenantId, names) => new AgentEngineClient().reconcileSkills(tenantId, {
      timeoutMs: 5_000, maxRetries: 0, ...(names?.length ? { names: [...new Set(names)] } : {}),
    }),
  });
  return worker;
}
