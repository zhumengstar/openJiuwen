// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// src/services/modules/probes/mineru.ts
import { probeHttp } from "../health-probe.js";
import { loadModuleState, unknownHealth } from "./_helpers.js";

const MINERU_PORT = process.env.MINERU_PORT ?? "8001";
const MINERU_HOST = process.env.MINERU_HOST ?? "127.0.0.1";

export async function probeMineru() {
  const state = await loadModuleState("mineru");
  if (state?.mode === "remote") {
    if (!state.remoteEndpoint) {
      return unknownHealth("remote");
    }
    const endpoint = state.remoteEndpoint.replace(/\/+$/, "");
    return probeHttp({
      url: `${endpoint}/health`,
      mode: "remote",
      endpoint,
    });
  }
  if (!state || state.status === "not_installed") {
    return unknownHealth(state?.mode);
  }
  return probeHttp({
    url: `http://${MINERU_HOST}:${MINERU_PORT}/health`,
    mode: state.mode,
    endpoint: state.remoteEndpoint ?? `http://${MINERU_HOST}:${MINERU_PORT}`,
  });
}
