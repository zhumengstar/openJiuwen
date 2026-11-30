/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.da.security.DaFileWhitelistValidator;
import com.openjiuwen.da.skill.DaSkillMaterializer;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.AgentInstanceManager;

import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.ExecutorService;

/**
 * 兼容端点控制面与数据面依赖组（门禁方法参数上限纪律的收拢载体）。
 *
 * @param taskExecutorService 任务执行线程池
 * @param agentManagerProvider per-Task Agent 管理器
 * @param pgRepositoryProvider 共享 PG 仓储
 * @param mediaStoreProvider 媒体库
 * @param providerTester provider 连通性探测器
 * @param providersConfig providers 宿主配置
 * @param teamServices 团队执行服务
 * @param fileWhitelistValidator 文件类型白名单校验器
 * @param answerWaits 用户回答等待注册表（wait-user-answer 与 /answer 配对面）
 * @param initResultProvider 宿主初始化结果（模板 Agent——tools manifest 数据源）
 * @param skillMaterializerProvider 技能物化器（写后即时对账面；共享 PG 未配置时缺席）
 * @since 0.1.3
 */
public record DaCompatControl(ExecutorService taskExecutorService,
        ObjectProvider<AgentInstanceManager> agentManagerProvider,
        ObjectProvider<DaSharedPgRepository> pgRepositoryProvider,
        ObjectProvider<DaMediaStore> mediaStoreProvider, DaProviderTester providerTester,
        com.openjiuwen.da.autoconfigure.DaProvidersProperties providersConfig,
        org.springframework.beans.factory.ObjectProvider<com.openjiuwen.da.team.DaTeamExecutionService> teamServices,
        DaFileWhitelistValidator fileWhitelistValidator, DaAnswerWaitRegistry answerWaits,
        ObjectProvider<com.openjiuwen.da.config.DaInitResult> initResultProvider,
        ObjectProvider<DaSkillMaterializer> skillMaterializerProvider) {
}
