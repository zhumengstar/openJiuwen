// Copyright 2025-2026 钟河东 <zhonghedong@qq.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import type { ProviderConfig, ProviderDefaults } from "../store/repos/index.js";

export interface ProviderConnectivityResult {
  success: boolean;
  status?: number;
  models: string[];
  error?: string;
  warning?: string;
  affectedRoles?: string[];
  testedModel?: string;
  verification?: "chat_completion" | "messages";
}

const REQUEST_TIMEOUT_MS = 15_000;

function endpointUrl(endpoint: string, path: string): string {
  return `${endpoint.replace(/\/+$/, "")}${path}`;
}

async function fetchWithTimeout(
  url: string,
  init: RequestInit,
  timeoutMs: number,
): Promise<Response> {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), timeoutMs);
  try {
    return await fetch(url, { ...init, signal: controller.signal });
  } finally {
    clearTimeout(timeout);
  }
}

async function responseError(response: Response): Promise<string> {
  const body = await response.text().catch(() => "");
  return `HTTP ${response.status}: ${body.slice(0, 200)}`;
}

function affectedRolesForProvider(
  providerId: string,
  defaults: ProviderDefaults,
): { warning?: string; affectedRoles?: string[] } {
  const affectedRoles = Object.entries(defaults)
    .filter(([, defaultProviderId]) => defaultProviderId === providerId)
    .map(([role]) => role);
  if (affectedRoles.length === 0) return {};

  return {
    affectedRoles,
    warning: `此 Provider 是以下角色的默认模型: ${affectedRoles.join(", ")}。建议更换默认模型或修复 API Key。`,
  };
}

export async function testProviderConnectivity(
  provider: ProviderConfig,
  defaults: ProviderDefaults,
): Promise<ProviderConnectivityResult> {
  const targetModel = provider.model.trim();
  if (!targetModel) {
    return {
      success: false,
      models: [],
      error: "未配置模型名称，无法验证模型调用",
      ...affectedRolesForProvider(provider.id, defaults),
    };
  }

  if (provider.type === "anthropic-compatible") {
    const response = await fetchWithTimeout(
      endpointUrl(provider.endpoint, "/messages"),
      {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          "x-api-key": provider.apiKey,
          "anthropic-version": "2023-06-01",
        },
        body: JSON.stringify({
          model: targetModel,
          messages: [{ role: "user", content: "ping" }],
          max_tokens: 5,
        }),
      },
      REQUEST_TIMEOUT_MS,
    );

    if (response.ok) {
      return {
        success: true,
        status: response.status,
        models: [targetModel],
        testedModel: targetModel,
        verification: "messages",
      };
    }

    return {
      success: false,
      status: response.status,
      models: [],
      error: await responseError(response),
      ...affectedRolesForProvider(provider.id, defaults),
    };
  }

  const headers: Record<string, string> = { "Content-Type": "application/json" };
  if (provider.apiKey) headers.Authorization = `Bearer ${provider.apiKey}`;

  const chatResponse = await fetchWithTimeout(
    endpointUrl(provider.endpoint, "/chat/completions"),
    {
      method: "POST",
      headers,
      body: JSON.stringify({
        model: targetModel,
        messages: [{ role: "user", content: "ping" }],
        max_tokens: 16,
      }),
    },
    REQUEST_TIMEOUT_MS,
  );

  if (chatResponse.ok) {
    const payload = await chatResponse.json().catch(() => null) as {
      choices?: unknown[];
      error?: unknown;
    } | null;
    if (payload?.error) {
      const detail = typeof payload.error === "string" ? payload.error : JSON.stringify(payload.error);
      return {
        success: false,
        status: chatResponse.status,
        models: [],
        error: `模型调用返回错误: ${detail.slice(0, 200)}`,
        ...affectedRolesForProvider(provider.id, defaults),
      };
    }
    if (!Array.isArray(payload?.choices) || payload.choices.length === 0) {
      return {
        success: false,
        status: chatResponse.status,
        models: [],
        error: "模型调用未返回有效 choices，无法确认当前模型可用",
        ...affectedRolesForProvider(provider.id, defaults),
      };
    }
    return {
      success: true,
      status: chatResponse.status,
      models: [targetModel],
      testedModel: targetModel,
      verification: "chat_completion",
    };
  }

  return {
    success: false,
    status: chatResponse.status,
    models: [],
    error: await responseError(chatResponse),
    ...affectedRolesForProvider(provider.id, defaults),
  };
}
