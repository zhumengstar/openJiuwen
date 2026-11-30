/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.openjiuwen.core.session.stream.OutputSchema;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 叙述轮次分段探针词法锁（2026-10-15）：llm_output 逐 token 流里，模型每轮工具调用前后各说一段，
 * 两段之间只夹工具/回答类信封 chunk。命中即补段落分隔——不命中则不切段（宁少勿多，
 * 防把逐 token 流切成碎段）。用户实录：质检优化时过程内容「堆成一大堆，无换行无分段，混在一起」。
 */
class OrchestratorNarrationSegmentTest {
    private static OutputSchema os(String type) {
        return new OutputSchema(type, 0, Map.of("content", "x"));
    }

    @Test
    void toolAndAnswerEnvelopesHit() {
        assertTrue(OrchestratorController.isNarrationTurnBoundaryChunk(os("tool_call")), "模型发起工具调用");
        assertTrue(OrchestratorController.isNarrationTurnBoundaryChunk(os("tool_calls")), "复数形态别名");
        assertTrue(OrchestratorController.isNarrationTurnBoundaryChunk(os("tool_result")), "工具结果回填");
        assertTrue(OrchestratorController.isNarrationTurnBoundaryChunk(os("answer")), "回答信封");
    }

    @Test
    void textAndMetadataDoNotHit() {
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(os("llm_output")),
            "叙述本体——切它会毁掉打字机流式");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(os("llm_reasoning")),
            "思考流走独立 thinking 通道，不参与对话气泡分段");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(os("usage")),
            "token 用量元数据不算轮次边界");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(os("unknown_type")),
            "未知类型一律不切（宁少勿多）");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(new OutputSchema()),
            "type=null 不切");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(null), "null 不切");
        assertFalse(OrchestratorController.isNarrationTurnBoundaryChunk(Map.of("content", "x")),
            "非 OutputSchema（裸 Map）不切");
    }
}
