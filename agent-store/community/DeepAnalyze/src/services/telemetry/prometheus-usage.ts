// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { DEEPANALYZE_CONFIG } from "../../core/config.js";

export interface UsageQueryScope {
  sessionId: string;
  taskId?: string;
}

export interface LlmUsageSummary {
  source: "prometheus";
  scope: UsageQueryScope;
  inputTokens: number;
  outputTokens: number;
  cachedInputTokens: number;
  /** Sum of successfully priced calls only; not a complete total when partial. */
  knownCostUsd: number;
  completeness: "complete" | "partial" | "unknown";
  unknownPriceCalls: number;
  missingUsageCalls: number;
  invalidUsageCalls: number;
  /** Service-level only: the source metric has no task or session labels. */
  serviceOverflowCalls: number;
}

interface PrometheusSample {
  metric?: Record<string, string>;
  value?: [number, string];
}

const TOKEN_METRIC = "openjiuwen_llm_token_usage_total";
const COST_METRIC = "openjiuwen_llm_cost_usd_total";
const UNKNOWN_PRICE_METRIC = "openjiuwen_llm_cost_unknown_price_total";
const MISSING_USAGE_METRIC = "openjiuwen_llm_usage_missing_total";
const INVALID_USAGE_METRIC = "openjiuwen_llm_usage_invalid_total";
const OVERFLOW_METRIC = "openjiuwen_llm_usage_overflow_total";

function labelValue(value: string): string {
  return value.replace(/\\/g, "\\\\").replace(/"/g, '\\"').replace(/\n/g, "\\n");
}

function scopedSelector(metric: string, scope: UsageQueryScope): string {
  const labels = [`session_id="${labelValue(scope.sessionId)}"`];
  if (scope.taskId) {
    labels.push(`openjiuwen_task_id="${labelValue(scope.taskId)}"`);
  }
  return `${metric}{${labels.join(",")}}`;
}

function numericValue(sample: PrometheusSample): number {
  const raw = sample.value?.[1];
  const value = typeof raw === "string" ? Number(raw) : Number.NaN;
  if (!Number.isFinite(value)) {
    throw new Error("Metrics query returned a non-finite sample");
  }
  return value;
}

function sumSamples(samples: PrometheusSample[], tokenType?: string): number {
  return samples
    .filter((sample) => !tokenType || sample.metric?.gen_ai_token_type === tokenType)
    .reduce((total, sample) => total + numericValue(sample), 0);
}

/** Query the Prometheus HTTP API without forwarding untrusted response bodies. */
export async function queryLlmUsage(
  scope: UsageQueryScope,
  baseUrl = DEEPANALYZE_CONFIG.telemetry.metricsQueryUrl,
  fetchImpl: typeof fetch = fetch,
): Promise<LlmUsageSummary> {
  if (!baseUrl) {
    throw new Error("OTEL_METRICS_QUERY_URL is not configured");
  }
  const parsedBase = new URL(baseUrl);
  if (parsedBase.protocol !== "http:" && parsedBase.protocol !== "https:") {
    throw new Error("Metrics query URL must use HTTP or HTTPS");
  }
  const endpoint = `${baseUrl.replace(/\/+$/, "")}/api/v1/query`;

  async function query(expression: string): Promise<PrometheusSample[]> {
    const response = await fetchImpl(`${endpoint}?query=${encodeURIComponent(expression)}`, {
      headers: { Accept: "application/json" },
      signal: AbortSignal.timeout(5000),
    });
    if (!response.ok) {
      throw new Error(`Metrics query failed with HTTP ${response.status}`);
    }
    const payload = await response.json() as {
      status?: string;
      data?: { result?: PrometheusSample[] };
    };
    if (payload.status !== "success" || !Array.isArray(payload.data?.result)) {
      throw new Error("Metrics query returned an invalid response");
    }
    return payload.data.result;
  }

  const [tokens, costs, unknownPrices, missing, invalid, overflow] = await Promise.all([
    query(`sum by (gen_ai_token_type) (${scopedSelector(TOKEN_METRIC, scope)})`),
    query(`sum(${scopedSelector(COST_METRIC, scope)})`),
    query(`sum(${scopedSelector(UNKNOWN_PRICE_METRIC, scope)})`),
    query(`sum(${scopedSelector(MISSING_USAGE_METRIC, scope)})`),
    query(`sum(${scopedSelector(INVALID_USAGE_METRIC, scope)})`),
    query(`sum(${OVERFLOW_METRIC})`),
  ]);

  const unknownPriceCalls = sumSamples(unknownPrices);
  const missingUsageCalls = sumSamples(missing);
  const invalidUsageCalls = sumSamples(invalid);
  const serviceOverflowCalls = sumSamples(overflow);
  const scopedIssueCalls = unknownPriceCalls + missingUsageCalls + invalidUsageCalls;
  return {
    source: "prometheus",
    scope,
    inputTokens: sumSamples(tokens, "input"),
    outputTokens: sumSamples(tokens, "output"),
    cachedInputTokens: sumSamples(tokens, "cached_input"),
    knownCostUsd: sumSamples(costs),
    completeness: scopedIssueCalls > 0 ? "partial" : serviceOverflowCalls > 0 ? "unknown" : "complete",
    unknownPriceCalls,
    missingUsageCalls,
    invalidUsageCalls,
    serviceOverflowCalls,
  };
}
