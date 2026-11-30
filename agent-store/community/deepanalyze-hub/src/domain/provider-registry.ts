// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

/**
 * Provider Registry — static metadata for known LLM providers.
 *
 * Used by the config template form editor (#23) to populate dropdown options
 * for provider type, endpoint, and model suggestions. The data is curated
 * from publicly available API docs — no API keys or private endpoints.
 *
 * This is a UNIVERSAL reference list. Adding a new provider only requires
 * adding an entry here — no other code changes needed.
 */

export interface ProviderMeta {
  /** Stable identifier (used as config key) */
  id: string;
  /** Display name for the dropdown */
  label: string;
  /** DA provider type */
  providerType: "anthropic-compatible" | "openai-compatible";
  /** Default API endpoint (users can override) */
  endpoint: string;
  /** Known model names for suggestions */
  models: string[];
  /** What this provider can do */
  capabilities: {
    toolUse: boolean;
    vision: boolean;
    streaming: boolean;
  };
  /** Where to get an API key */
  apiKeyUrl?: string;
}

export const PROVIDER_REGISTRY: ProviderMeta[] = [
  {
    id: "glm",
    label: "智谱 GLM (BigModel)",
    providerType: "anthropic-compatible",
    endpoint: "https://open.bigmodel.cn/api/anthropic/v1",
    models: ["glm-5.1", "glm-5.2", "glm-4-plus", "glm-4-long"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://open.bigmodel.cn/",
  },
  {
    id: "qwen",
    label: "通义千问 (DashScope)",
    providerType: "openai-compatible",
    endpoint: "https://dashscope.aliyuncs.com/compatible-mode/v1",
    models: ["qwen3.6-plus", "qwen3.6-27b", "qwen-max", "qwen-plus", "qwen-turbo"],
    capabilities: { toolUse: true, vision: true, streaming: true },
    apiKeyUrl: "https://dashscope.console.aliyun.com/",
  },
  {
    id: "minimax",
    label: "MiniMax",
    providerType: "openai-compatible",
    endpoint: "https://api.minimaxi.com/v1",
    models: ["MiniMax-M3", "MiniMax-Text-01", "abab6.5s-chat"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://www.minimaxi.com/",
  },
  {
    id: "deepseek",
    label: "DeepSeek",
    providerType: "openai-compatible",
    endpoint: "https://api.deepseek.com/v1",
    models: ["deepseek-chat", "deepseek-reasoner", "deepseek-coder"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://platform.deepseek.com/",
  },
  {
    id: "openai",
    label: "OpenAI",
    providerType: "openai-compatible",
    endpoint: "https://api.openai.com/v1",
    models: ["gpt-4o", "gpt-4o-mini", "gpt-4-turbo", "o1", "o1-mini"],
    capabilities: { toolUse: true, vision: true, streaming: true },
    apiKeyUrl: "https://platform.openai.com/api-keys",
  },
  {
    id: "anthropic",
    label: "Anthropic (Claude)",
    providerType: "anthropic-compatible",
    endpoint: "https://api.anthropic.com/v1",
    models: ["claude-opus-4-6", "claude-sonnet-4-5", "claude-haiku-3-5"],
    capabilities: { toolUse: true, vision: true, streaming: true },
    apiKeyUrl: "https://console.anthropic.com/",
  },
  {
    id: "moonshot",
    label: "月之暗面 (Kimi)",
    providerType: "openai-compatible",
    endpoint: "https://api.moonshot.cn/v1",
    models: ["moonshot-v1-8k", "moonshot-v1-32k", "moonshot-v1-128k"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://platform.moonshot.cn/",
  },
  {
    id: "baichuan",
    label: "百川智能 (Baichuan)",
    providerType: "openai-compatible",
    endpoint: "https://api.baichuan-ai.com/v1",
    models: ["Baichuan4-Turbo", "Baichuan3-Turbo"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://platform.baichuan-ai.com/",
  },
  {
    id: "yi",
    label: "零一万物 (Yi)",
    providerType: "openai-compatible",
    endpoint: "https://api.lingyiwanwu.com/v1",
    models: ["yi-large", "yi-medium", "yi-spark"],
    capabilities: { toolUse: false, vision: false, streaming: true },
    apiKeyUrl: "https://platform.lingyiwanwu.com/",
  },
  {
    id: "ollama",
    label: "Ollama (Local)",
    providerType: "openai-compatible",
    endpoint: "http://localhost:11434/v1",
    models: ["llama3.3", "qwen2.5", "deepseek-r1", "phi-4"],
    capabilities: { toolUse: true, vision: false, streaming: true },
  },
  {
    id: "vllm",
    label: "vLLM (Local)",
    providerType: "openai-compatible",
    endpoint: "http://localhost:8000/v1",
    models: [],
    capabilities: { toolUse: true, vision: false, streaming: true },
  },
  {
    id: "siliconflow",
    label: "SiliconFlow",
    providerType: "openai-compatible",
    endpoint: "https://api.siliconflow.cn/v1",
    models: ["Qwen/Qwen2.5-72B-Instruct", "deepseek-ai/DeepSeek-V3"],
    capabilities: { toolUse: true, vision: false, streaming: true },
    apiKeyUrl: "https://cloud.siliconflow.cn/",
  },
];

/**
 * Get all providers (for dropdown population).
 */
export function getAllProviders(): ProviderMeta[] {
  return PROVIDER_REGISTRY;
}

/**
 * Get a single provider by ID.
 */
export function getProviderById(id: string): ProviderMeta | undefined {
  return PROVIDER_REGISTRY.find((p) => p.id === id);
}

/**
 * Get just the provider type options (for the provider type dropdown).
 */
export function getProviderTypes(): { value: string; label: string }[] {
  return [
    { value: "anthropic-compatible", label: "Anthropic Compatible" },
    { value: "openai-compatible", label: "OpenAI Compatible" },
  ];
}
