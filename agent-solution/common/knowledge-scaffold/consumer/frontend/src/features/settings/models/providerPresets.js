// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
export const MODEL_PROVIDERS = Object.freeze({
  glm: Object.freeze({
    label: 'GLM（智谱）',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
  }),
  deepseek: Object.freeze({
    label: 'DeepSeek',
    baseUrl: 'https://api.deepseek.com',
  }),
  openai_compatible: Object.freeze({
    label: 'OpenAI 兼容',
    baseUrl: '',
  }),
});

export function applyProviderPreset(profile, provider) {
  const preset = MODEL_PROVIDERS[provider];
  if (!preset) {
    return { ...profile, provider };
  }
  const knownPreset = Object.values(MODEL_PROVIDERS).some(
    (item) => item.baseUrl === profile.base_url,
  );
  return {
    ...profile,
    provider,
    base_url:
      !profile.base_url || knownPreset ? preset.baseUrl : profile.base_url,
  };
}
