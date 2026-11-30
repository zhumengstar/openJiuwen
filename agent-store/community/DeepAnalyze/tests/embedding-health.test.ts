// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

// tests/embedding-health.test.ts
// Unit tests for src/server/health/embedding-status.ts (pure core).
//
// These tests lock in the fix for the "hub sync → banner wrongly says
// embedding key not configured" regression. The bug was that /api/health
// anchored its key check on EmbeddingManager.getStatus().provider, which is
// stale until the next embed() call. The fix resolves the active provider
// id directly from DB, mirroring EmbeddingManager.resolveProvider().
//
// The pure core (computeEmbeddingHealthFromSettings) takes a settings
// snapshot — no DB mocking required. Each test documents a real scenario
// from the bug matrix.
import { describe, it, expect } from "vitest";
import {
  computeEmbeddingHealthFromSettings,
  type EmbeddingRuntimeState,
  type EmbeddingSettingsSnapshot,
} from "../src/server/health/embedding-status.js";

// Helper: build a runtime state with sensible defaults.
function runtime(overrides: Partial<EmbeddingRuntimeState> = {}): EmbeddingRuntimeState {
  return {
    provider: null,
    dimension: 1024,
    degraded: false,
    cooldownRemainingMs: 0,
    ...overrides,
  };
}

// Helper: build a provider entry.
function provider(p: Partial<NonNullable<EmbeddingSettingsSnapshot["providers"][number]>> & { id: string }) {
  return { enabled: true, ...p };
}

describe("computeEmbeddingHealthFromSettings", () => {
  // ─── Scenario 1: DB explicit default + provider has key → ok ──────────
  it("returns ok when DB default embedding provider has an API key", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "openai-emb", apiKey: "sk-xxx", endpoint: "https://api.openai.com" }),
      ],
      defaults: { embedding: "openai-emb" },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
    expect(r.provider).toBe("openai-emb");
  });

  // ─── Scenario 2: DB explicit default + no key + cloud endpoint → not_configured ───
  // This is the original #77 regression: preset key-less cloud provider.
  it("returns not_configured when DB default lacks key on cloud endpoint", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "minimax-embedding", apiKey: "", endpoint: "https://api.minimaxi.com" }),
      ],
      defaults: { embedding: "minimax-embedding" },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("not_configured");
    expect(r.mainProviderHasKey).toBe(false);
    expect(r.provider).toBe("minimax-embedding");
  });

  // ─── Scenario 3: DB explicit default + no key + local endpoint → ok ───
  // Local providers legitimately run without a key (isLocalEndpoint exemption).
  it("returns ok when DB default is on a local endpoint without key", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "ollama-bge", apiKey: "", endpoint: "http://localhost:11434" }),
      ],
      defaults: { embedding: "ollama-bge" },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
  });

  // ─── Scenario 4: no default, auto-discover "minimax-embedding" + key → ok ───
  it("auto-discovers embedding provider by id keyword when no default set", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "openai-chat", apiKey: "sk-xxx", endpoint: "https://api.openai.com" }),
        provider({ id: "minimax-embedding", apiKey: "mm-xxx", endpoint: "https://api.minimaxi.com" }),
      ],
      defaults: { embedding: null },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("ok");
    expect(r.provider).toBe("minimax-embedding");
    expect(r.mainProviderHasKey).toBe(true);
  });

  // ─── Scenario 5: no default + auto-discover no key → not_configured ───
  it("returns not_configured when auto-discovered provider lacks key", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "minimax-embedding", apiKey: "", endpoint: "https://api.minimaxi.com" }),
      ],
      defaults: { embedding: null },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("not_configured");
    expect(r.mainProviderHasKey).toBe(false);
  });

  // ─── Scenario 6: DB empty + runtime null → ok (no false alarm at first boot) ───
  it("returns ok when both DB and runtime have no provider (fresh boot)", () => {
    const r = computeEmbeddingHealthFromSettings(runtime({ provider: null }), { providers: [], defaults: null });
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
    expect(r.provider).toBe(null);
  });

  // ─── Scenario 7: runtime hash-fallback → ok (LOCAL_OR_HASH exemption) ───
  it("returns ok when runtime provider is hash-fallback (LOCAL_OR_HASH exempt)", () => {
    const r = computeEmbeddingHealthFromSettings(
      runtime({ provider: "hash-fallback" }),
      { providers: [], defaults: null },
    );
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
  });

  // ─── Scenario 8: hub sync — DB has new provider, runtime still stale ───
  // THE bug. syncConfigFromHub wrote "new-emb" to DB + bumped config version,
  // but EmbeddingManager.this.provider still holds the pre-sync name. Health
  // must use DB-direct, not the stale runtime name.
  it("uses DB-direct provider id when runtime is stale after hub sync (THE bug)", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        // The old provider was removed or disabled during sync
        provider({ id: "old-emb", apiKey: "old-key", endpoint: "https://old.example.com", enabled: false }),
        // Hub-synced new provider
        provider({ id: "new-emb", apiKey: "new-key", endpoint: "https://new.example.com" }),
      ],
      defaults: { embedding: "new-emb" },
    };
    // Runtime still pointing at the pre-sync id (will refresh on next embed())
    const r = computeEmbeddingHealthFromSettings(
      runtime({ provider: "old-emb" }),
      settings,
    );
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
    expect(r.provider).toBe("new-emb"); // DB-direct wins
  });

  // ─── Scenario 9: default points at a disabled provider → fall back to discover ───
  it("skips disabled provider even if it's the explicit default, falls back to discover", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "disabled-default", apiKey: "x", enabled: false }),
        provider({ id: "live-embedding", apiKey: "y", endpoint: "https://live.example.com" }),
      ],
      defaults: { embedding: "disabled-default" },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.provider).toBe("live-embedding");
    expect(r.status).toBe("ok");
  });

  // ─── Scenario 10: settings read failure (null) + runtime has name → optimistic ───
  // A transient store hiccup must not flip the banner on. Health falls back
  // to runtime-only mode and reports optimistically.
  it("returns ok when settings is null and runtime has a non-local provider name", () => {
    // Runtime name "ollama-xyz" isn't in LOCAL_OR_HASH, but settings is null
    // so the key lookup can't run. Preserve historical optimistic behavior.
    const r = computeEmbeddingHealthFromSettings(
      runtime({ provider: "ollama-xyz" }),
      null,
    );
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true); // optimistic
    expect(r.provider).toBe("ollama-xyz");
  });

  // ─── Scenario 11: runtime degraded flag still surfaces when key is present ───
  it("returns degraded when runtime is in hash-cooldown but key is configured", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "openai-emb", apiKey: "sk-xxx", endpoint: "https://api.openai.com" }),
      ],
      defaults: { embedding: "openai-emb" },
    };
    const r = computeEmbeddingHealthFromSettings(
      runtime({ degraded: true, cooldownRemainingMs: 30_000 }),
      settings,
    );
    expect(r.status).toBe("degraded");
    expect(r.mainProviderHasKey).toBe(true);
    expect(r.cooldownRemainingMs).toBe(30_000);
  });

  // ─── Scenario 12: Docker service hostname as endpoint → ok (no key needed) ───
  // #242 added Docker service name recognition to isLocalEndpoint. Verify
  // embedding health benefits from it.
  it("treats Docker service-name endpoint as local (no key required)", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "emb-svc", apiKey: "", endpoint: "http://embedding:80" }),
      ],
      defaults: { embedding: "emb-svc" },
    };
    const r = computeEmbeddingHealthFromSettings(runtime(), settings);
    expect(r.status).toBe("ok");
    expect(r.mainProviderHasKey).toBe(true);
  });

  // ─── Scenario 13: remote-only — local runtime is not initialized ───────
  // Remote deployments may never create the local EmbeddingManager. Health
  // must still use the persisted default provider instead of reporting
  // not_ready before DB-direct resolution has a chance to run.
  it("returns the configured provider when local runtime is not initialized", () => {
    const settings: EmbeddingSettingsSnapshot = {
      providers: [
        provider({ id: "__custom_embedding__", apiKey: "key", endpoint: "https://embedding.example.com" }),
      ],
      defaults: { embedding: "__custom_embedding__" },
    };
    const r = computeEmbeddingHealthFromSettings(
      runtime({ provider: null, dimension: null }),
      settings,
    );
    expect(r.status).toBe("ok");
    expect(r.provider).toBe("__custom_embedding__");
    expect(r.dimension).toBeNull();
  });
});
