import { randomUUID } from "node:crypto";
import type { CronJob } from "../../store/repos/index.js";
import { PLATFORM_DELEGATION_HEADER, signPlatformDelegation } from './platform-delegation.js';
import { boundPlatformCronResult } from './limits.js';

export type PlatformCronResult =
  | { state: "succeeded"; output: string }
  | { state: "failed"; error: string }
  | { state: "pending"; reason: string };
export interface CronReceipt { occurrenceId: string; claimToken: string; expiresAt: string }
export type PlatformCronJob = CronJob & CronReceipt;

export async function platformCronRequest<T>(
  platformUrl: string, tenantId: string, path: string, init: RequestInit = {},
): Promise<T> {
  if (!platformUrl) { throw new Error("TOOL_PLATFORM_URL is required for cron; local execution is disabled"); }
  const headers = new Headers(init.headers);
  for (const name of ['Authorization', 'Cookie', 'X-Platform-Caller', 'X-Platform-Service-Token', PLATFORM_DELEGATION_HEADER]) { headers.delete(name); }
  headers.set("X-Session-Id", "deep-analyze-cron");
  headers.set("X-Tenant-Id", tenantId);
  headers.set("X-Kb-Scope", "");
  headers.set("X-Request-Id", randomUUID());
  const url = new URL(platformUrl.replace(/\/$/, "") + path);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.hash) { throw new Error('Invalid platform service URL'); }
  headers.set(PLATFORM_DELEGATION_HEADER, signPlatformDelegation(tenantId, (init.method || 'GET').toUpperCase(), path.split('?')[0]!));
  if (init.body) { headers.set("Content-Type", "application/json"); }
  const response = await fetch(url.toString(), {
    ...init, headers, redirect: 'error', signal: AbortSignal.timeout(15_000),
  });
  if (!response.ok) {
    const error = new Error("Tool platform cron endpoint returned " + response.status) as Error & {status: number};
    error.status = response.status;
    throw error;
  }
  return await response.json() as T;
}
export async function fetchDuePlatformCronJobs(platformUrl: string, tenantId: string, limit = 3): Promise<PlatformCronJob[]> {
  const payload = await platformCronRequest<{items: Array<{
    job: CronJob; occurrenceId: string; claimToken: string; handle: {expiresAt: string};
  }> }>(platformUrl, tenantId, "/v1/cron/due?limit=" + Math.max(0, Math.min(3, limit)));
  if (!Array.isArray(payload.items)) { throw new Error("Platform cron receipt contract is unavailable"); }
  return payload.items.map((item) => {
    if (!item.job?.id || !item.occurrenceId || !item.claimToken || !item.handle?.expiresAt) {
      throw new Error("Platform cron occurrence receipt is missing");
    }
    return { ...item.job, tenantId, occurrenceId: item.occurrenceId, claimToken: item.claimToken, expiresAt: item.handle.expiresAt };
  });
}
export async function reportPlatformCronJobResult(
  platformUrl: string, jobId: string, tenantId: string, result: PlatformCronResult, receipt?: CronReceipt,
): Promise<void> {
  if (!receipt) { throw new Error("Cron occurrence receipt is required"); }
  const boundedResult = boundPlatformCronResult(result);
  await platformCronRequest(platformUrl, tenantId, "/v1/cron/" + encodeURIComponent(jobId) + "/result", {
    method: "POST", body: JSON.stringify({ ...boundedResult, ...receipt }),
  });
}
export async function renewPlatformCronClaim(platformUrl: string, jobId: string, tenantId: string, receipt: CronReceipt): Promise<void> {
  await platformCronRequest(platformUrl, tenantId, "/v1/cron/" + encodeURIComponent(jobId) + "/renew", {
    method: "POST", body: JSON.stringify(receipt),
  });
}
