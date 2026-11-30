# coding: utf-8

"""推理型智能体调远端代理工具：真实框架上的委派与续接（FEAT-004 §4.2；清单 B16）。

## 判什么

远端代理工具被推理型智能体（真实 `ReActAgent`／`DeepAgent`）调用时：

1. **首轮**：运行时收到**恰好一个**委派中断，模型**只被调用一次**——
   不是一条「工具执行出错」交回模型、模型再答一遍；
2. **续接**：远端结果按工具调用标识回灌，中断轨以它短路，**不执行工具**，
   模型下一次调用看到的工具消息就是远端结果，终答里带着它；
3. **装配**：远端目录 → 安装件 → 处理器，每次执行前把代理工具装到智能体上，
   深度型装进其内部推理型实例；装配入口把同一个目录交给安装件与拉卡片的初始化钩子。

## 期望值从哪来

- 工具的入参结构、发往远端的消息取法、续接即短路：扩展仓 `agent-solution@common` 的
  `RemoteA2aToolInstaller.INPUT_SCHEMA`、`RemoteA2aInterruptRail.extractMessage`／
  `resolveInterrupt` 与其判据 `RemoteA2aInterruptRailTest`（本文件抄下字面量，不读被测代码）；
- 回灌按工具调用标识分项：Java 核心 `RemoteInvocationBatchMapper.resolution` 以 `toolCallId`
  为键、`JiuwenCoreAgentHandler.buildInputs` 把它放进 `query` 的 `InteractiveInput`；
- 终答文本：本文件脚本化模型的拼接规则（「终答：」加它看到的工具消息，按出现顺序以「|」连接），
  与被测链路无关，手算即得。

## 为什么不用替身

替身会话的 `interact` 直接返回回灌值，「在工具函数里挂起」在替身上恒成立；真实框架里
工具函数内抛出的中断被转成工具报错交回模型，委派一次都发不出去（框架 0.1.17.post1 实测）。
故本文件全部用真实框架，
只把模型换成确定性的脚本（经框架的 `set_llm` 注入），不连网络。
"""
from __future__ import annotations

import asyncio
import dataclasses
import logging
from typing import Any

import pytest

pytest.importorskip("openjiuwen")

from openjiuwen.core.foundation.llm.schema.tool_call import ToolCall  # noqa: E402

from agent_runtime.adapters.outbound.remote.delegation_rail import (  # noqa: E402
    RemoteDelegationRail,
    RemoteToolInstaller,
    parse_delegation,
)
from agent_runtime.adapters.outbound.remote.directory import RemoteAgentDirectory  # noqa: E402

WEATHER = "weather-agent"
CALL_ID = "call-remote-1"


def _call(call_id: str, name: str, arguments: str, index: int = 0) -> ToolCall:
    return ToolCall(id=call_id, type="function", name=name, arguments=arguments, index=index)


def _directory(*agent_ids: str) -> RemoteAgentDirectory:
    directory = RemoteAgentDirectory()
    for agent_id in agent_ids:
        directory.mark_available(
            agent_id, f"https://{agent_id}/a2a/", [{"id": "s", "description": f"{agent_id} 的能力"}]
        )
    return directory


# ───────────────────────────── 首轮：委派中断走对通道 ─────────────────────────────


def test_arguments_nested_beyond_the_parser_limit_fall_back_to_the_raw_string() -> None:
    """参数串嵌套 10 万层：发往远端的消息退回原始参数串，委派照常产出（待修清单 N69）。

    期望来源：扩展仓 `RemoteA2aInterruptRail.extractMessage` 以 Jackson `readValue` 解析，
    `catch (JsonProcessingException ignored)` 后退回原始参数串；jackson-core 2.21.5 的
    `StreamReadConstraints` 对嵌套超限抛 `StreamConstraintsException`，它是 `JsonProcessingException`
    的子类（类文件核实），故同一输入在上游退回原始串。

    **直接调轨，不经推理型智能体**：框架 0.1.17.post1 的 `ReActAgent._summarize_tool_args_for_log`
    在执行工具前自行 `json.loads` 参数、只接 `TypeError`／`ValueError`，同一输入在走到本轨之前就让
    智能体以 RecursionError 失败（实测）。本条判的是轨本身的取值规则，框架换版本后这一步可能先到本轨。

    怎样会失败：`_extract_message` 的捕获漏掉 `RecursionError`——轨把它抛给框架，本轮失败、委派发不出去。
    """
    rail = RemoteDelegationRail([
        {"name": WEATHER, "description": "d", "remote_agent_id": WEATHER, "input_schema": {}},
    ])
    arguments = "[" * 100_000

    decision = asyncio.run(rail.resolve_interrupt(None, _call(CALL_ID, WEATHER, arguments), None))

    delegation = parse_delegation(decision.request.metadata)
    assert delegation is not None, "应产出委派中断"
    assert (delegation.tool_call_id, delegation.query) == (CALL_ID, arguments)


# ───────────────────────────── 安装件：增量且幂等 ─────────────────────────────


def test_the_installer_leaves_targets_it_cannot_carry_alone(caplog) -> None:
    """认不出的目标（无实例、非智能体对象）：记日志后返回，不抛、不装（上游对未知类型同样只记日志）。

    处理器取不到实例时（工作流形态、替身执行后端）交进来的就是空——那不该让请求失败。
    """
    installer = RemoteToolInstaller(_directory(WEATHER))

    with caplog.at_level(logging.INFO, logger="agent_runtime.adapters.outbound.remote.delegation_rail"):
        asyncio.run(installer.install_remote_tools(None))
        asyncio.run(installer.install_remote_tools(object()))

    skipped = [r.getMessage() for r in caplog.records if "不承载远端代理工具" in r.getMessage()]
    assert len(skipped) == 2, skipped
    assert "无实例" in skipped[0] and "object" in skipped[1]


# ───────────────────────────── 装配入口：同一个目录，贯通到对外报文 ─────────────────────────────


def test_bootstrap_warns_when_the_handler_cannot_take_the_installer(caplog) -> None:
    """处理器没有注入入口：告警并照常装配批次执行器（与轨迹装配件的注入同一处置）。"""
    from agent_runtime.bootstrap.config.runtime_config import (  # noqa: PLC0415
        A2AConfig,
        RemoteEndpointConfig,
        RemoteInvocationConfig,
        RuntimeConfig,
    )
    from agent_runtime.bootstrap.remote_wiring import (  # noqa: PLC0415
        build_remote_batch_runner_with_init,
    )

    class _Store:
        async def get(self, *_a: Any, **_k: Any) -> None:
            return None

        async def save(self, *_a: Any, **_k: Any) -> None:
            return None

        async def delete(self, *_a, **_k):  # noqa: ANN002, ANN003, ANN201
            return None

    config = dataclasses.replace(RuntimeConfig(), a2a=A2AConfig(
        remote_invocation=RemoteInvocationConfig(endpoints=(
            RemoteEndpointConfig(agent_id=WEATHER, url="http://127.0.0.1:1"),
        )),
    ))
    with caplog.at_level(logging.WARNING, logger="agent_runtime.bootstrap.remote_wiring"):
        runner, init = build_remote_batch_runner_with_init(
            config, httpx_client=object(), task_store=_Store(), task_factory=object,
            handler=object(),
        )

    assert runner is not None and init is not None
    assert any("set_remote_tools" in r.getMessage() for r in caplog.records)
