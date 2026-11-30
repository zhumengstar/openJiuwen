# coding: utf-8

"""委派中断轨：远端代理工具 → 委派中断（FEAT-004 §4.2；清单 B16）。

形态照扩展仓 `agent-solution@common`：`RemoteA2aInterruptRail extends BaseInterruptRail` 对应
`RemoteDelegationRail(BaseInterruptRail)`，`RemoteA2aToolInstaller.install(agent)` 对应
`RemoteToolInstaller.install_remote_tools(agent)`（方法名避开技能材料移交端口的 `install`）。
不在工具函数体内挂起：框架把工具函数里抛出的中断当普通工具异常转成「Tool execution error」，只在
执行工具前的回调上把中断当中断（中断轨基类抛 `AbortError(cause=ToolInterruptException)`，
`ability_manager` 特判后进入中断通道）。判据：`test_remote_delegation_rail_real_framework.py`。

两个阶段都在工具执行之前：

- 首轮：返回中断决定。消息取模型给的 `remoteInput`（取不到取原始参数串，照上游 `extractMessage`），
  元数据带 `agentName`、`_interrupt_kind=a2a_delegate`（上游 L2 `Feat-Func-004` 协作方表的要求）
  以及本仓的委派标记载荷。
- 续接：框架按工具调用标识把回灌值放进回调上下文，取到即 `reject(回灌值)`，不执行工具，回灌值直接
  成为工具结果与工具消息（上游 `resumeInput != null` 即 `reject(resumeInput)`）。

工具函数因此永远不会被调用，工具卡片只给模型看，上游同样只登记卡片。委派中断须与纯用户交互中断
可区分，否则会把委派投影给用户（撞 FEAT-008 边界）：识别靠显式标记键
`delegation_codec.DELEGATION_MARKER`，翻译件 `agentcore/stream_adapter.py` 在中断请求元数据里认它。
一条轨服务同一智能体上的全部远端工具（上游同法），只持不可变的规格表，并发调用互不污染。
沿革见台账 NAR-0362。
"""
from __future__ import annotations

import json
import logging
import weakref
from typing import Any, Optional

from openjiuwen.core.foundation.tool import ToolCard
from openjiuwen.core.single_agent.interrupt.response import InterruptRequest
from openjiuwen.harness.rails.interrupt.interrupt_base import (
    BaseInterruptRail,
    InterruptDecision,
)

# **编解码已下沉到出站层的公共件**：它被本包（构造）与 `agentcore` 包（识别）共用，
# 不属于任何一侧。留在本包时，`agentcore/stream_adapter.py` 要反向导入 `remote` 包——
# 一个适配器依赖另一个适配器。此处再导出，既有导入点不必改。
from agent_runtime.adapters.outbound.delegation_codec import (
    DELEGATION_MARKER,
    build_delegation_payload,
    is_delegation_interrupt,
    parse_delegation,
)
from agent_runtime.adapters.outbound.remote.tools import card_to_tool

__all__ = [
    "DELEGATION_MARKER",
    "INTERRUPT_KIND_A2A_DELEGATE",
    "RemoteDelegationRail",
    "RemoteToolInstaller",
    "build_delegation_payload",
    "is_delegation_interrupt",
    "parse_delegation",
]

_logger = logging.getLogger(__name__)

#: 委派中断的种类标记，取值照上游 `RemoteA2aInterruptRail`（`_interrupt_kind`）。
INTERRUPT_KIND_A2A_DELEGATE = "a2a_delegate"

#: 模型填发往远端的文本所用的参数名，照上游 `RemoteA2aToolInstaller.INPUT_SCHEMA`。
_REMOTE_INPUT = "remoteInput"


def _extract_message(tool_call: Any) -> str:
    """发往远端的消息文本：`remoteInput` 是非空白字符串就用它，否则用原始参数串。

    逐条照上游 `RemoteA2aInterruptRail.extractMessage`：参数不是 JSON、没有该字段、
    该字段为空白，一律退回原始参数串——**不退回空串**，远端收到空输入会产出无意义答复，
    而那会被父智能体当作真实结果。字段值本身是 JSON 形态的字符串时原样透传，不再解析。
    """
    arguments = getattr(tool_call, "arguments", None) if tool_call is not None else None
    if arguments is None:
        return ""
    # 框架的 `ToolCall.arguments` 是字符串（模型给的原始参数串），上游同样只处理字符串。
    raw = str(arguments)
    try:
        parsed: Any = json.loads(raw)
    except (TypeError, ValueError, RecursionError):
        # 嵌套极深的参数串让 json.loads 抛 RecursionError（不是 ValueError）。上游 Jackson 同一输入超出
        # 嵌套上限抛 `StreamConstraintsException`（`JsonProcessingException` 的子类），被 `extractMessage`
        # 的同一个捕获接住、退回原始参数串；这里同样当作「不是 JSON」处理。
        parsed = None
    if isinstance(parsed, dict):
        remote_input = parsed.get(_REMOTE_INPUT)
        if isinstance(remote_input, str) and remote_input.strip():
            return remote_input
    return raw


class RemoteDelegationRail(BaseInterruptRail):
    """远端代理工具的中断轨：首轮产委派中断，续接时以回灌值短路。

    构造参数 specs：`card_to_tool` 产出的工具规格（每个远端一个），至少含
    `name`／`description`／`remote_agent_id`／`input_schema`。
    """

    def __init__(self, specs: list[dict]) -> None:
        super().__init__(tool_names=[spec["name"] for spec in specs])
        self._specs: dict[str, dict] = {spec["name"]: dict(spec) for spec in specs}
        self._cards: list[ToolCard] = []

    def init(self, agent: Any) -> None:
        """把工具卡片登记进智能体的能力表——模型据它看到工具。

        **只登记卡片、不登记执行体**，照上游（轨的 `getTools().add(toToolCard(spec))`）：
        本轨在执行前的回调里要么中断、要么短路，工具体没有被调用的路径。
        """
        self._cards = [
            ToolCard(
                id=name,
                name=name,
                description=spec.get("description", ""),
                input_params=dict(spec.get("input_schema") or {}),
            )
            for name, spec in self._specs.items()
        ]
        for card in self._cards:
            agent.ability_manager.add(card)

    def uninit(self, agent: Any) -> None:
        for card in self._cards:
            agent.ability_manager.remove(card.name)
        self._cards = []

    async def resolve_interrupt(
        self,
        ctx: Any,
        tool_call: Any,
        user_input: Optional[Any],
        auto_confirm_config: Optional[dict] = None,
    ) -> InterruptDecision:
        """首轮返回中断；续接取到本次调用的回灌值即短路（上游 `resolveInterrupt`）。"""
        del auto_confirm_config  # 委派没有「自动确认」语义
        if user_input is not None:
            return self.reject(user_input)
        tool_name = self._resolve_tool_name(ctx, tool_call)
        spec = self._specs[tool_name]
        message = _extract_message(tool_call)
        tool_call_id = str(getattr(tool_call, "id", "") or "")
        # **关联键与回灌定位键都取框架的工具调用标识**：框架把本次中断登记在这个标识下，
        # 续接时也按它把回灌值交回本轨。另生成一个标识会让回灌对不上号。
        payload = build_delegation_payload(
            agent_id=spec["remote_agent_id"],
            tool_name=tool_name,
            arguments={"query": message},
            node_id=tool_call_id,
            tool_call_id=tool_call_id,
        )
        metadata: dict[str, Any] = {
            "agentName": spec["remote_agent_id"],
            "_interrupt_kind": INTERRUPT_KIND_A2A_DELEGATE,
            **payload,
        }
        request = InterruptRequest(message=message, metadata=metadata)
        return self.interrupt(request)

    @staticmethod
    def _resolve_tool_name(ctx: Any, tool_call: Any) -> str:
        """回调入参上的工具名优先，其次取调用本身的名字（上游 `resolveToolName`）。"""
        inputs = getattr(ctx, "inputs", None)
        name = getattr(inputs, "tool_name", None)
        if name:
            return str(name)
        return str(getattr(tool_call, "name", "") or "")


def _resolve_target(agent: Any) -> Any:
    """取要装轨的智能体实例：深度型取其内部推理型，其余智能体取自身；认不出返回 None。

    照上游 `resolveBaseAgent`。**深度型要先判**：本框架里深度型也是通用智能体的子类，
    先判通用会把轨装在外层——上游明确装进内部实例（`deepAgent.getAgent()`）。
    """
    from openjiuwen.core.single_agent.base import BaseAgent  # noqa: PLC0415
    from openjiuwen.harness.deep_agent import DeepAgent  # noqa: PLC0415

    if isinstance(agent, DeepAgent):
        return agent.react_agent
    if isinstance(agent, BaseAgent):
        return agent
    return None


class RemoteToolInstaller:
    """把远端目录里可用的远端装成智能体上的代理工具（上游 `RemoteA2aToolInstaller`）。

    **每次执行前调用，增量且幂等**：按目标实例记下已装的远端名，只为新出现的远端
    再装一条轨；没有技能声明或不可用的远端不装、也不记，之后获得技能即可装上
    （上游判据 `installsToolAfterSkippedRegistryEntryGainsSkills`）。

    **登记表按实例弱引用**：实例被回收时条目随之消失，同上游 `WeakHashMap`。

    构造参数 directory：远端目录（`RemoteAgentDirectory`），读其 `available_entries()`。
    """

    def __init__(self, directory: Any) -> None:
        self._directory = directory
        self._installed: "weakref.WeakKeyDictionary[Any, set[str]]" = weakref.WeakKeyDictionary()

    async def install_remote_tools(self, agent: Any) -> None:
        """把尚未装过的远端装到该智能体上；目标认不出时记日志后返回。"""
        target = _resolve_target(agent) if agent is not None else None
        if target is None:
            _logger.info(
                "该智能体形态不承载远端代理工具，本次不装：%s",
                type(agent).__name__ if agent is not None else "无实例",
            )
            return
        installed = self._installed.setdefault(target, set())
        specs = []
        for entry in self._directory.available_entries():
            if entry.agent_id in installed:
                continue
            spec = card_to_tool(entry)
            if spec is not None:
                specs.append(spec)
        if not specs:
            return
        names = {spec["remote_agent_id"] for spec in specs}
        # **先记后装**：从算出待装清单到记账之间没有挂起点，同一实例上并发进来的
        # 第二个请求看得见这次记账，不会再装一条同名的轨（上游用同步块达成同一件事）。
        installed.update(names)
        rail = RemoteDelegationRail(specs)
        try:
            await target.register_rail(rail)
        except BaseException:
            installed.difference_update(names)
            raise
        _logger.info(
            "已安装远端委派中断轨：目标=%s 工具=%s",
            type(target).__name__, sorted(rail.get_tools()),
        )
