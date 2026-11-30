// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 下架 Docling 与可选 sidecar 探针测试

// tests/probes-individual.test.ts
// Spec §B3.2 — Individual probe branch coverage for the runtime module probes
// (embedding / asr / mineru).
//
// Mocks:
//   - _helpers.loadModuleState via vi.mock (controls not_installed / local / remote branching)
//   - fetch via vi.stubGlobal (controls HTTP /health outcome for module probes)
//
// Notes on production behavior (verified at src/services/modules/probes/*):
//   - embedding: branches on state.mode === "local" vs non-local (uses remoteEndpoint URL)
//   - asr: single probeHttp call (URL is always local port)
//   - mineru: remote mode probes remoteEndpoint, local mode probes local port
import { describe, it, expect, vi, beforeEach, afterEach } from "vitest";

// Mock _helpers + container managers BEFORE importing probe code.
vi.mock("../src/services/modules/probes/_helpers.js", () => ({
  loadModuleState: vi.fn(),
  isSidecarEnabled: vi.fn(() => true),
  unknownHealth: vi.fn((mode) => ({
    status: "unknown",
    mode: mode ?? "disabled",
    last_check_at: "1970-01-01T00:00:00.000Z",
  })),
}));
import { probeEmbedding } from "../src/services/modules/probes/embedding.js";
import { probeAsr } from "../src/services/modules/probes/asr.js";
import { probeMineru } from "../src/services/modules/probes/mineru.js";
import { loadModuleState } from "../src/services/modules/probes/_helpers.js";

beforeEach(() => {
  vi.clearAllMocks();
});

afterEach(() => {
  vi.unstubAllGlobals();
});

// ---------------------------------------------------------------------------
// Module probes: embedding / asr / mineru
// Each must cover 3 branches: not_installed, local mode, remote mode.
// ---------------------------------------------------------------------------

describe("probeEmbedding", () => {
  it("not_installed -> unknown health, no fetch", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "embedding",
      status: "not_installed",
      mode: "disabled",
    });
    const fetchSpy = vi.fn();
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeEmbedding();
    expect(h.status).toBe("unknown");
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("local mode + healthy HTTP -> healthy, probes local port", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "embedding",
      status: "running",
      mode: "local",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeEmbedding();
    expect(h.status).toBe("healthy");
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    // Local mode probes the canonical local port (default 11435).
    expect(fetchSpy.mock.calls[0][0]).toContain("127.0.0.1:11435/health");
  });

  it("remote mode -> probes remoteEndpoint URL", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "embedding",
      status: "running",
      mode: "remote",
      remoteEndpoint: "https://api.example.com/v1",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeEmbedding();
    expect(h.status).toBe("healthy");
    // Remote mode appends /health to the configured remoteEndpoint.
    expect(fetchSpy.mock.calls[0][0]).toBe("https://api.example.com/v1/health");
  });
});
describe("probeAsr", () => {
  it("not_installed -> unknown health, no fetch", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "asr",
      status: "not_installed",
      mode: "disabled",
    });
    const fetchSpy = vi.fn();
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeAsr();
    expect(h.status).toBe("unknown");
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("local mode + healthy HTTP -> healthy, probes whisper port 9877", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "asr",
      status: "running",
      mode: "local",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeAsr();
    expect(h.status).toBe("healthy");
    expect(fetchSpy.mock.calls[0][0]).toContain("127.0.0.1:9877/health");
  });

  it("remote mode -> still probes local port URL but carries remote endpoint metadata", async () => {
    // Unlike embedding, asr's probeHttp url is always the local whisper port.
    // The remoteEndpoint only flows into the `endpoint` metadata field.
    (loadModuleState as any).mockResolvedValue({
      moduleId: "asr",
      status: "running",
      mode: "remote",
      remoteEndpoint: "https://asr.example.com",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeAsr();
    expect(h.status).toBe("healthy");
    expect(h.mode).toBe("remote");
    expect(h.endpoint).toBe("https://asr.example.com");
    expect(fetchSpy.mock.calls[0][0]).toContain("127.0.0.1:9877/health");
  });
});

describe("probeMineru", () => {
  it("not_installed -> unknown health, no fetch", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "mineru",
      status: "not_installed",
      mode: "disabled",
    });
    const fetchSpy = vi.fn();
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeMineru();
    expect(h.status).toBe("unknown");
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("local mode + healthy HTTP -> healthy, probes mineru port 8001", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "mineru",
      status: "running",
      mode: "local",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeMineru();
    expect(h.status).toBe("healthy");
    expect(fetchSpy.mock.calls[0][0]).toContain("127.0.0.1:8001/health");
  });

  it("remote mode -> endpoint metadata set to remoteEndpoint", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "mineru",
      status: "running",
      mode: "remote",
      remoteEndpoint: "https://mineru.example.com",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeMineru();
    expect(h.status).toBe("healthy");
    expect(h.mode).toBe("remote");
    expect(h.endpoint).toBe("https://mineru.example.com");
    expect(fetchSpy.mock.calls[0][0]).toBe("https://mineru.example.com/health");
  });

  it("remote mode probes remoteEndpoint even before local install state is set", async () => {
    (loadModuleState as any).mockResolvedValue({
      moduleId: "mineru",
      status: "not_installed",
      mode: "remote",
      remoteEndpoint: "https://mineru.example.com/",
    });
    const fetchSpy = vi.fn(async () => new Response("ok", { status: 200 }));
    vi.stubGlobal("fetch", fetchSpy);

    const h = await probeMineru();
    expect(h.status).toBe("healthy");
    expect(h.endpoint).toBe("https://mineru.example.com");
    expect(fetchSpy.mock.calls[0][0]).toBe("https://mineru.example.com/health");
  });
});
