/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.record;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.tools.DaJson;
import com.openjiuwen.da.tools.DaSkillTools;
import com.openjiuwen.service.spec.dto.QueryChunk;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;

/**
 * 技能调用遥测（FEAT-069 §3.2）——tool_call chunk 命中 skill_invoke 主工具
 * 时按列分写 upsert skill_usage（仅 use_count+1、last_used_at 两列；生命
 * 周期字段归 agentevolving，禁整行覆盖）。
 *
 * <p>skill_id 按 agent_skills.name 经生效行口径解析（skill_run 口径）；
 * 解析不到行时跳过并记 DEBUG（不虚构遥测行）。遥测 upsert 归<b>可丢弃类</b>
 * （L2 v2 第 6 点：遥测计数允许丢失——持续故障下不得挤占免丢弃类内容量）；
 * 丢弃与写失败按观察时刻的租户×workflow 记账；重试滞留的双计数为已声明
 * 遥测误差。</p>
 *
 * @since 0.1.4
 */
public class DaSkillUsageRecorder {
    /** 技能调用主工具名（单源＝DaSkillTools.SkillInvokeTool.TOOL_ID）。 */
    public static final String SKILL_INVOKE_TOOL = DaSkillTools.SkillInvokeTool.TOOL_ID;

    private static final Logger LOGGER = LoggerFactory.getLogger(DaSkillUsageRecorder.class);

    private final DaAgentSkillStore skillStore;

    private final DaExecutionRecordWriter writer;

    private final DaChunkEventMapper mapper;

    private final String tenantId;

    private final String workflowId;

    /**
     * 构造遥测器（per-workflow——记账维度随观察上下文固化）。
     *
     * @param skillStore 技能仓储
     * @param writer 记录写者（可丢弃通道）
     * @param mapper chunk 映射器
     * @param tenantId 任务租户（记账维度）
     * @param workflowId 所属 workflow（记账维度）
     */
    public DaSkillUsageRecorder(final DaAgentSkillStore skillStore,
            final DaExecutionRecordWriter writer, final DaChunkEventMapper mapper,
            final String tenantId, final String workflowId) {
        this.skillStore = skillStore;
        this.writer = writer;
        this.mapper = mapper;
        this.tenantId = tenantId;
        this.workflowId = workflowId;
    }

    /**
     * 观察 chunk：tool_call 且 tool_name=skill_invoke 时提取技能名并入队遥测 upsert
     * （可丢弃类）；载荷经 {@link DaJson#argsMap} 归一（Map 原样、JSON 字符串解析）。
     *
     * @param chunk 规范化 chunk
     */
    public void onChunk(final QueryChunk chunk) {
        if (!mapper.innerType(chunk).filter("tool_call"::equals).isPresent()) {
            return;
        }
        Map<?, ?> call = DaJson.argsMap(mapper.innerPayload(chunk).orElse(null));
        if (!SKILL_INVOKE_TOOL.equals(call.get("tool_name"))) {
            return;
        }
        extractSkillName(call).ifPresent(name -> writer.enqueueDroppableOp(
                () -> skillStore.bumpUsageIfResolved(name), tenantId, workflowId));
    }

    /**
     * 从 tool_call 载荷提取技能名（#471：真实键是 {@code arguments} 的 JSON 字符串，此前只读
     * {@code tool_args} 且断言 Map 致遥测永不命中）。双键取值走 {@link DaJson#callArguments}
     * （与 DaEventTranslator 同一维护点），技能名口径走 {@link DaSkillTools.SkillInvokeTool#skillName}
     * （与技能调用入参同一维护点）；提取不到留 DEBUG。
     *
     * @param call tool_call 载荷 Map
     * @return 技能名（提取不到为空）
     */
    static Optional<String> extractSkillName(final Map<?, ?> call) {
        String name = DaSkillTools.SkillInvokeTool.skillName(DaJson.argsMap(DaJson.callArguments(call)));
        Optional<String> extracted = name.isBlank() ? Optional.empty() : Optional.of(name);
        if (extracted.isEmpty()) {
            LOGGER.debug("skill_usage telemetry skipped: skill name not resolvable from tool_call payload keys={}",
                    call.keySet());
        }
        return extracted;
    }
}
