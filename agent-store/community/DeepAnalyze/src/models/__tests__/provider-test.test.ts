// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { describe, expect, it, vi, afterEach } from "vitest";
import { testProviderConnectivity } from "../provider-test.js";

const defaults = {
  main: "provider-1",
  summarizer: "",
  embedding: "",
  vlm: "",
  tts: "",
  image_gen: "",
  video_gen: "",
  music_gen: "",
  audio_transcribe: "",
  video_understand: "",
};

function jsonResponse(payload: unknown, status = 200): Response {
  return new Response(JSON.stringify(payload), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

afterEach(() => {
  vi.unstubAllGlobals();
});

describe("testProviderConnectivity", () => {
  it("uses the Anthropic protocol for Anthropic-compatible providers", async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ ok: true }));
    vi.stubGlobal("fetch", fetchMock);

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "Anthropic",
      type: "anthropic-compatible",
      endpoint: "https://anthropic.example/v1/",
      apiKey: "sk-test",
      model: "claude-3",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result).toEqual({
      success: true,
      status: 200,
      models: ["claude-3"],
      testedModel: "claude-3",
      verification: "messages",
    });
    expect(fetchMock).toHaveBeenCalledWith(
      "https://anthropic.example/v1/messages",
      expect.objectContaining({
        method: "POST",
        headers: expect.objectContaining({
          "x-api-key": "sk-test",
          "anthropic-version": "2023-06-01",
        }),
      }),
    );
  });

  it("verifies the configured OpenAI model with a real chat completion", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse({ choices: [{ message: { content: "pong" } }] }),
    );
    vi.stubGlobal("fetch", fetchMock);

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "OpenAI compatible",
      type: "openai-compatible",
      endpoint: "https://openai.example/v1",
      apiKey: "sk-test",
      model: "glm-5.2",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result).toEqual({
      success: true,
      status: 200,
      models: ["glm-5.2"],
      testedModel: "glm-5.2",
      verification: "chat_completion",
    });
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls[0][0]).toBe("https://openai.example/v1/chat/completions");
    expect(JSON.parse(String(fetchMock.mock.calls[0][1]?.body)).model).toBe("glm-5.2");
  });

  it("rejects an HTTP 200 response that carries a model error", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(
      jsonResponse({ error: { message: "model not found" } }),
    ));

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "OpenAI compatible",
      type: "openai-compatible",
      endpoint: "https://openai.example/v1",
      apiKey: "sk-test",
      model: "glm-5.2",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result.success).toBe(false);
    expect(result.status).toBe(200);
    expect(result.error).toContain("model not found");
  });

  it("rejects a response without choices instead of claiming the model is usable", async () => {
    vi.stubGlobal("fetch", vi.fn().mockResolvedValue(jsonResponse({ id: "chatcmpl-empty" })));

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "OpenAI compatible",
      type: "openai-compatible",
      endpoint: "https://openai.example/v1",
      apiKey: "sk-test",
      model: "glm-5.2",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result.success).toBe(false);
    expect(result.error).toContain("未返回有效 choices");
  });

  it("does not issue a model-list probe before the actual model call", async () => {
    const fetchMock = vi.fn().mockResolvedValue(
      jsonResponse({ choices: [{ message: { content: "pong" } }] }),
    );
    vi.stubGlobal("fetch", fetchMock);

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "OpenAI compatible",
      type: "openai-compatible",
      endpoint: "https://openai.example/v1",
      apiKey: "sk-test",
      model: "glm-5.2",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result.success).toBe(true);
    expect(result.models).toEqual(["glm-5.2"]);
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls[0][0]).toBe("https://openai.example/v1/chat/completions");
  });

  it("reports affected default roles when connectivity fails", async () => {
    const fetchMock = vi.fn().mockResolvedValue(jsonResponse({ error: "invalid key" }, 401));
    vi.stubGlobal("fetch", fetchMock);

    const result = await testProviderConnectivity({
      id: "provider-1",
      name: "OpenAI compatible",
      type: "openai-compatible",
      endpoint: "https://openai.example/v1",
      apiKey: "bad-key",
      model: "glm-5.2",
      supportsToolUse: true,
      enabled: true,
    }, defaults);

    expect(result.success).toBe(false);
    expect(result.status).toBe(401);
    expect(result.affectedRoles).toEqual(["main"]);
    expect(result.warning).toContain("main");
  });
});
