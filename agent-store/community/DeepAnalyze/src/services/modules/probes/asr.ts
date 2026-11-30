// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// src/services/modules/probes/asr.ts
import { probeHttp } from "../health-probe.js";
import { loadModuleState, unknownHealth } from "./_helpers.js";

const WHISPER_PORT = process.env.WHISPER_HTTP_PORT ?? "9877";
const WHISPER_HOST = process.env.WHISPER_HOST ?? "127.0.0.1";

export async function probeAsr() {
  const state = await loadModuleState("asr");
  if (!state || state.status === "not_installed") {
    return unknownHealth(state?.mode);
  }
  return probeHttp({
    url: `http://${WHISPER_HOST}:${WHISPER_PORT}/health`,
    mode: state.mode,
    endpoint: state.remoteEndpoint ?? `http://${WHISPER_HOST}:${WHISPER_PORT}`,
  });
}
