/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.openjiuwen.edp.rail;

/**
 * EDPA 错误分类枚举。
 *
 * <p>对齐 BUG 修复建议 + 框架层 ExternalServiceError / ExternalDataError 语义。
 * 当前 {@link EdpaEventRail} 中的 classify 系列方法暂使用字符串字面量，
 * 后续 P2 阶段统一替换为本枚举引用以消除魔法字符串。</p>
 *
 * @since 2026-01-01
 */
public enum EdpaErrorType {
    // —— 模型侧 ——
    /** LLM 调用超时 */
    LLM_TIMEOUT,
    /** LLM 认证失败 */
    LLM_AUTH_ERROR,
    /** 下游服务不可用（HTTP 503 / 429 限流） */
    DEPENDENCY_UNAVAILABLE,
    /** 下游网关错误（HTTP 502） */
    BAD_GATEWAY,
    /** 下游内部错误（HTTP 500） */
    UPSTREAM_INTERNAL,
    /** 下游返回畸形数据（Jackson 解析异常） */
    MALFORMED_RESPONSE,
    /** 网络断流 / 连接重置 */
    NETWORK_ERROR,
    /** 流式传输中断 */
    STREAM_INTERRUPTED,
    // —— 工具侧 ——
    /** 工具执行超时 */
    TOOL_TIMEOUT,
    /** 工具返回数据格式错误 */
    INVALID_TOOL_OUTPUT,
    /** 任务依赖校验失败 */
    DEPENDENCY_VIOLATION,
    // —— 通用兜底 ——
    /** SUT 内部代码缺陷（仅此一类为真正的"内部错误"） */
    INTERNAL_ERROR
}
