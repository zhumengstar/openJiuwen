/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaSessionMemoryRepo;
import com.openjiuwen.da.ownstore.DaWorkflowRepo;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 记录装饰工厂（FEAT-069 §4.5）——在 Handler 出口把下游观察者包装为
 * 记录装饰观察者（A2A 与 compat 两路径同点生效）。
 *
 * <p>taskCtx 从 ServeRequest.metadata 提取：taskId 取
 * runtime.parentTaskId（A2A）或 da.run.task_id（compat）；tenantId 取
 * da.run.tenant_id 缺省 default-user；sessionId 取 conversationId。
 * started 行 id 在 wrap 时固化（重试幂等身份）。</p>
 *
 * @since 0.1.4
 */
public class DaRecordingObserverFactory {
    /** runtime 注入的 A2A taskId 保留键。 */
    static final String META_A2A_TASK_ID = "runtime.parentTaskId";

    private final DaExecutionRecordWriter writer;

    private final DaChunkEventMapper mapper;

    private final DaWorkflowRepo workflowRepo;

    private final DaSessionMemoryRepo sessionMemoryRepo;

    private final com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore;

    private final boolean sessionMemoryEnabled;

    private final String tenantMetaKey;

    private final String compatTaskIdMetaKey;

    /**
     * 构造工厂。
     *
     * @param writer 记录写者
     * @param mapper chunk 映射器
     * @param workflowRepo workflows 仓储
     * @param sessionMemoryRepo session_memory 仓储
     * @param skillStore 技能仓储（skill_usage 遥测）
     * @param sessionMemoryEnabled 会话记忆写开关（deepanalyze.record.session-memory-enabled）
     * @param tenantMetaKey 租户 metadata 键（da.run.tenant_id）
     * @param compatTaskIdMetaKey compat taskId metadata 键（da.run.task_id）
     */
    public DaRecordingObserverFactory(final DaExecutionRecordWriter writer,
            final DaChunkEventMapper mapper, final DaWorkflowRepo workflowRepo,
            final DaSessionMemoryRepo sessionMemoryRepo,
            final com.openjiuwen.da.ownstore.DaAgentSkillStore skillStore,
            final boolean sessionMemoryEnabled,
            final String tenantMetaKey, final String compatTaskIdMetaKey) {
        this.writer = writer;
        this.skillStore = skillStore;
        this.sessionMemoryEnabled = sessionMemoryEnabled;
        this.mapper = mapper;
        this.workflowRepo = workflowRepo;
        this.sessionMemoryRepo = sessionMemoryRepo;
        this.tenantMetaKey = tenantMetaKey;
        this.compatTaskIdMetaKey = compatTaskIdMetaKey;
    }

    /**
     * 包装下游观察者：固化行 id、入队 started（免丢弃）、返回装饰观察者。
     *
     * @param downstream 下游观察者
     * @param request 服务请求（taskCtx 提取源）
     * @return 装饰观察者
     */
    public QueryStreamObserver wrap(final QueryStreamObserver downstream, final ServeRequest request) {
        DaTaskCtx ctx = extractCtx(request);
        String workflowId = UUID.randomUUID().toString();
        writer.enqueueNonDroppable(() -> workflowRepo.insertStarted(
                new com.openjiuwen.da.ownstore.DaWorkflowStart(workflowId, ctx.sessionId(),
                        ctx.taskId(), null, null, goalOf(request).orElse(null), 1)), ctx.tenantId(), workflowId);
        return new DaRecordingObserver(downstream, writer, mapper, workflowRepo,
                sessionMemoryRepo, ctx, workflowId,
                new DaSkillUsageRecorder(skillStore, writer, mapper, ctx.tenantId(), workflowId),
                sessionMemoryEnabled);
    }

    // goal 取首条用户消息 String 类型 content（前端卡片展示，截断至 512 字符）
    private static Optional<String> goalOf(final ServeRequest request) {
        if (request.getMessages().isEmpty()) {
            return Optional.empty();
        }
        Object content = request.getMessages().get(0).get("content");
        if (!(content instanceof String text) || text.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(text.length() > 512 ? text.substring(0, 512) : text);
    }

    private DaTaskCtx extractCtx(final ServeRequest request) {
        Map<String, Object> metadata = request.getMetadata();
        java.util.Optional<String> taskId = str(metadata.get(META_A2A_TASK_ID));
        if (taskId.isEmpty()) {
            taskId = str(metadata.get(compatTaskIdMetaKey));
        }
        return new DaTaskCtx(taskId.orElse(null), request.getConversationId(),
                str(metadata.get(tenantMetaKey))
                        .orElse(com.openjiuwen.da.toolcontext.DaTenantResolver.defaultTenant()));
    }

    private static java.util.Optional<String> str(final Object value) {
        return value instanceof String text && !text.isBlank()
                ? java.util.Optional.of(text) : java.util.Optional.empty();
    }
}
