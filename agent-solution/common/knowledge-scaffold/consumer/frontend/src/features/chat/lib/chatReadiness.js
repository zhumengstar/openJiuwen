// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
export function resolveAvailableModelId({ profiles, preferredId, defaultId }) {
  const available = (id) => profiles.some((profile) => profile.id === id);
  if (available(preferredId)) {
    return preferredId;
  }
  return available(defaultId) ? defaultId : profiles[0]?.id || '';
}

export function getChatReadiness({ workspaceReady, modelsLoading, modelsError,
  modelAvailable, lockedModelUnavailable, canConfigureModel,
  ontologiesLoading, ontologiesError, dataSourceStatus }) {
  const blocked = (kind, kicker, description, action = '', actionLabel = '') => ({
    kind, kicker, title: '从一个业务问题开始', description, action, actionLabel, canSend: false,
  });
  if (!workspaceReady) {
    return blocked('loading', '正在确认工作空间', '工作空间就绪后即可选择模型并开始问答。');
  }
  if (modelsLoading) {
    return blocked('loading', '正在加载模型', '正在确认当前工作空间可用的模型。');
  }
  if (modelsError) {
    return blocked('error', '模型加载失败', '暂时无法确认可用模型，请重试。', 'retry-models', '重新加载模型');
  }
  if (lockedModelUnavailable) {
    return blocked('blocked', '当前会话模型不可用',
      '该会话的模型已锁定，请联系管理员恢复模型，或新建会话选择其他可用模型。',
      'retry-models', '重新检查模型');
  }
  if (!modelAvailable) {
    return blocked('blocked', '模型尚未就绪', canConfigureModel ?
      '配置并分配可用模型后，即可开始知识问答。' :
      '当前工作空间暂无可用模型，请联系管理员配置并分配模型。',
    canConfigureModel ? 'configure-model' : 'retry-models',
    canConfigureModel ? '配置模型' : '重新检查模型');
  }
  if (ontologiesLoading) {
    return blocked('loading', '正在加载知识包', '知识包列表就绪后即可开始问答。');
  }
  if (ontologiesError) {
    return blocked('error', '知识包加载失败', '请重新加载知识包后继续。', 'retry-ontologies', '重新加载知识包');
  }
  return { ...dataSourceStatus, canSend: true, action: dataSourceStatus.actionLabel ? 'configure-data' : '' };
}
