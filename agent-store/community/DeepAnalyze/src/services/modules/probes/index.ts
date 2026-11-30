// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 下架 Docling 模块及 VLM sidecar 健康探测

// src/services/modules/probes/index.ts
// Aggregator: re-exports all 4 probes + probeAllModules().
//
// Probe categories:
//   - 3 feature modules (rows in module_states): embedding/asr/mineru
//   - 1 infrastructure (the database itself): pg
import type { ModuleHealth, ModuleHealthMap } from "../health-probe.js";
import { probeEmbedding } from "./embedding.js";
import { probeAsr } from "./asr.js";
import { probeMineru } from "./mineru.js";
import { probePg } from "./pg.js";

export { probeEmbedding, probeAsr, probeMineru, probePg };

/**
 * Probe all 4 services in parallel. Each probe is independent — failures don't affect others.
 * Returns undefined for any probe that rejects (so the map key is omitted).
 */
export async function probeAllModules(): Promise<ModuleHealthMap> {
  const [embedding, asr, mineru, pg] = await Promise.allSettled([
    probeEmbedding(),
    probeAsr(),
    probeMineru(),
    probePg(),
  ]);
  const unwrap = <T>(p: PromiseSettledResult<T>): T | undefined =>
    p.status === "fulfilled" ? p.value : undefined;
  return {
    embedding: unwrap(embedding),
    asr: unwrap(asr),
    mineru: unwrap(mineru),
    pg: unwrap(pg),
  };
}
