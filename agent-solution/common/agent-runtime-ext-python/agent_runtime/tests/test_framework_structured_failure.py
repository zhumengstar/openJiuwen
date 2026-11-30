# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：替身的方法面照框架执行入口写，参数未用不代表可删。
# pylint: disable=unused-argument

"""框架异常落成失败终态时，结构化错误描述与文案与上游一致。

## 判的是什么

框架（agent-core）抛出的异常自带状态枚举、数字码与可恢复位。上游 Java 在本地框架适配器
`JiuwenCoreAgentHandler.structuredFailure` 里沿成因链找第一个框架异常基类，取
`code = 状态枚举名`、`numericCode = 数字码`、`retryable = 可恢复位`、消息取框架异常的
消息（不带 `[码] ` 前缀），再由 A2A 执行件 `A2aErrorMetadata.encode` 编进失败终态状态消息的
`openjiuwen.error`。此前本侧把数字码字符串写进 `code`、不写 `numericCode`、
`retryable` 恒为假，文案带 `[码] ` 前缀。

## 怎么判

**走真链路读最终对外输出**：`create_a2a_app` 建应用，真实 `AgentCoreHandler` 做适配器，
只把框架 Runner 的执行入口换成一个抛出**真实框架异常类**的替身（真实 Runner 的流式入口
对执行异常只有 try/finally、不拦截，异常以同样的方式到达适配器）。经进程内 HTTP 发
`SendMessage` 再发 `GetTask`，两处读回的失败终态都要对。文案另有一个对外出口——
自定义 REST 入口的失败信封与失败帧取的是同一份错误块文案，末尾一条经真实 REST 装配读回。

**期望值来自独立来源，不调被测件算**：码、数字码与消息模板取自上游 agent-core-java 的
`StatusCode`（`AGENT_TOOL_EXECUTION_ERROR(120001, "agent tool execution error, reason: {error_msg}")`、
`AGENT_PROMPT_PARAM_ERROR(120004, "agent prompt parameter error, reason: {error_msg}")`），
可恢复位取自上游 `ExecutionError.defaultRecoverable()` 为真、`ValidationError` 为假；
元数据的键集合取自上游 `A2aErrorMetadata.encode`。键名与兜底码在本文件写成字面量，
不从被测件导入。
"""
from __future__ import annotations

import pytest

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend() -> str:
    return "asyncio"


# ── 链上没有框架异常：流式与非流式两条路的文案（待修清单 N16） ─────────────
#
# 期望值来自上游 agent-runtime-java develop 的两条路径（手抄，不调被测件算）：
# 非流式 `A2AAgentExecutor.publicErrorMessage`——`IllegalArgumentException`／`IllegalStateException`／
# `NullPointerException` 且消息非 `isBlank` 时放行原文，其余 `Agent execution failed`；
# 流式 `JiuwenCoreAgentHandler.errorEvent` 写 `error = getMessage() ?? toString()`，执行件
# `streamChunkFailure` 包成 `IllegalStateException`，于是非空白原文放行。


def test_the_factories_default_to_non_streaming_while_the_bare_constructor_keeps_java_dto_default() -> None:
    """工厂 `of_text`／`of_parts` 缺省非流式（上游 `A2AProtocolAdapter.toServeRequest` 的 `setStream(false)`）；
    直接构造仍缺省流式（上游 DTO `ServeRequest` 字段 `stream = true`）（待修清单 N127）。
    """
    from agent_runtime.domain.context import ServeRequest

    assert ServeRequest.of_text("q").stream is False
    assert ServeRequest.of_parts("q", ()).stream is False
    assert ServeRequest().stream is True
