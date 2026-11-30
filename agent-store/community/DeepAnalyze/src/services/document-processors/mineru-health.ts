// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License — see LICENSE for details.

export interface MinerUHealthResult {
  healthy: boolean;
  endpoint: string | null;
  status?: number;
  error?: string;
}

const HEALTH_PATHS = ["/v1/health", "/health"] as const;

function normalizeBaseUrl(value: string): string {
  return value.trim().replace(/\/+$/, "");
}

export async function checkMinerUHealth(
  baseUrl: string,
  timeoutMs = 5000,
  fetchOptions: Record<string, unknown> = {},
): Promise<MinerUHealthResult> {
  const normalizedBase = normalizeBaseUrl(baseUrl);
  let lastStatus: number | undefined;
  let lastError = "health endpoint is unavailable";

  for (const healthPath of HEALTH_PATHS) {
    const endpoint = `${normalizedBase}${healthPath}`;
    try {
      const response = await fetch(endpoint, {
        signal: AbortSignal.timeout(timeoutMs),
        ...fetchOptions,
      });
      lastStatus = response.status;
      if (response.ok) {
        return { healthy: true, endpoint, status: response.status };
      }
      lastError = `health check returned HTTP ${response.status}`;
    } catch (err) {
      lastError = err instanceof Error ? err.message : String(err);
      break;
    }
  }

  return {
    healthy: false,
    endpoint: null,
    status: lastStatus,
    error: lastError,
  };
}
