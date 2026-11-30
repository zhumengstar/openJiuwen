/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import com.moaagent.agent.interaction.OutputEvent;
import com.moaagent.agent.support.MetadataSnapshot;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter.Context;

import java.util.Map;
import java.util.Objects;

/**
 * 定义结构化输出到前端协议响应的格式化扩展点。
 *
 * @since 0.1.0
 */
@FunctionalInterface
public interface FrontendResponseFormatter {
    /**
     * 将结构化输出事件转换为前端协议响应。
     *
     * @param request 结构化事件、协议上下文及响应元数据
     * @return 已封装的前端应答及其展示事件信息
     */
    Response format(Request request);

    record Request(OutputEvent output, boolean success, String error, String sseType,
            Map<String, Object> metadata, Context context) {
        public Request {
            Objects.requireNonNull(output);
            metadata = MetadataSnapshot.copy(metadata == null ? Map.of() : metadata, Integer.MAX_VALUE);
        }
    }

    record Response(String event, Object content, Object body, String sseType) {
        public Response {
            if (event == null || event.isBlank()) {
                throw new IllegalArgumentException("Missing presented event type");
            }
            Objects.requireNonNull(body);
        }
    }
}
