# coding: utf-8

"""端侧工具的 agent-core 绑定（FEAT-009）。

端侧工具:Agent 调用时 runtime 挂起当前 Task、经响应投影把工具请求返回 client、client 提交
outcome 后恢复 Task。机制与 FEAT-004 远端工具同源:工具 invoke 经 agent-core
get_current_session().interact() 挂起 Agent + 投影请求 + 收 client 回传 outcome(复用 FEAT-008
中断续接机制)。**异常 outcome 透传**:拒绝/超时/失败均作工具结果,不置 Task FAILED（§2 MUST）。

agent-core 绑定 lazy import（本模块可裸导）。runtime 不直接访问 client 工具/DOM/文件（§2 边界）。
"""
from __future__ import annotations

import json
import logging
from typing import Any

from agent_runtime.adapters.outbound.trajectory.rail_binding import (
    callback_manager_of,
    unregister_rail_quietly,
)
from agent_runtime.domain.client_tool import ClientToolOutcome, ClientToolRequest
from agent_runtime.domain.client_tool_view import ClientToolView

_logger = logging.getLogger(__name__)


class ClientToolInvoker:
    """端侧工具调用体:session.interact 挂起 + 投影请求 + client outcome 归一为工具结果。"""

    def __init__(self, tool_name: str) -> None:
        self._name = tool_name

    async def invoke(self, **args: Any) -> str:
        from openjiuwen.core.session import get_current_session  # lazy：需 agent-core session

        session = get_current_session()
        request = ClientToolRequest(tool_name=self._name, args=dict(args))
        if session is None:
            # 无会话上下文（不应发生）→ 工具不可用 outcome，不 raise。
            return ClientToolOutcome.from_raw({"status": "unavailable"}).as_tool_result()
        raw = await session.interact(request.to_projection())  # 挂起+投影+等 client outcome
        outcome = ClientToolOutcome.from_raw(raw)
        if outcome.raw_status:
            # 可观测埋点：客户端回传了闭集之外的结果分类（`CL-9bb3e58896b9` 七项事实里
            # 的「结果接收」一项）。**归一对外仍按执行失败**，前缀是 `[failed]`，
            # 所以这条日志是唯一能回答「客户端当时到底发的是什么分类」的痕迹——
            # 少了它，运维分不清是客户端确实失败，还是它发来一个我方不认的取值。
            # **切片而不是截断函数**：本方法的出边受分层判据约束（白名单只放行
            # 投影与归一那几项），调用一个helper 会被它算成新出边。切片不是调用。
            _logger.warning(
                "端侧工具 %s 回传的结果分类不在闭集内，已按执行失败归一：原值前 80 字符 %r",
                self._name, outcome.raw_status[:80],
            )
        return outcome.as_tool_result()


#: 替身的入参面。**固定为单个文本参数**，与执行体 `_fn(query)` 逐字对应。
#:
#: 详设 §13 已登记这是一条缺口：上位的投影语义允许任意 JSON 对象参数
#: （`CL-542e6bea39fc`），而本版的装配入口只产出单文本入参。**卡片声明必须与执行体
#: 一致**——照抄客户端声明的结构会让模型按那份生成参数，执行时被入参校验拒掉，
#: 且失败发生在工具调用里，对外表现为这个工具「总是报错」。
#: 缺口下的临时方案照详设：复杂参数由客户端与 Agent 约定编码进这一个文本参数。
_STAND_IN_INPUTS = {
    "type": "object",
    "properties": {"query": {"type": "string", "description": "交给客户端工具的入参文本"}},
}


#: 端侧工具声明的标识前缀。
#:
#: **它只活在本次模型调用的入参里**：轨把声明并进 `ModelCallInputs.tools`，
#: 不注册进能力管理器、也不进资源管理器，故标识不会被框架重写
#: （能力管理器的 `add_ability` 对有状态工具会改写成 `f"{name}_{owner_id}"`——
#: 那条路径本实现已不再走）。前缀因此是稳定的，作用是让排障时一眼看出
#: 这次调用的工具面里哪些是调用方声明的、哪些是部署方装的。
_CLIENT_TOOL_ID_PREFIX = "client-tool:"


def build_client_tool(
    tool_name: str, *, description: str = "", input_schema: Any = None
) -> Any:
    """把端侧工具包成 agent-core LocalFunction（供本地 Agent LLM 消费；执行在 client）。

    参数 input_schema：客户端声明的入参结构。**不作为卡片入参面**（见
        `_STAND_IN_INPUTS` 的理由），而是附进描述——模型据描述知道该把什么内容
        编码进那个文本参数。丢掉它则模型只知道有这个工具、不知道它要什么。
    """
    from openjiuwen.core.foundation.tool import ToolCard, tool

    invoker = ClientToolInvoker(tool_name)

    async def _fn(query: str = "") -> str:
        return await invoker.invoke(query=query)

    if isinstance(input_schema, dict) and input_schema:
        description = (
            f"{description}（客户端声明的入参结构：{json.dumps(input_schema, ensure_ascii=False, sort_keys=True)}）"
        )
    return tool(
        _fn,
        card=ToolCard(
            id=_CLIENT_TOOL_ID_PREFIX + tool_name,
            name=tool_name,
            description=description,
            input_params=_STAND_IN_INPUTS,
        ),
    )


class ClientToolBinding:
    """一次请求的端侧工具绑定：**注册一条轨，关闭即注销**。

    落点是框架的回调轨（`AgentCallbackManager.register_rail`），不是能力管理器——
    权威 `CL-156d64d312ce` 明写「不把它注册为平台全局工具、服务端工具目录、Skill Hub、
    MCP 或 agent-middleware 工具」，而能力管理器正是进程内、跨请求共享的工具目录。

    形态对齐上游 `agent-solution@common` 的 `ClientToolRail.java`：`registerRail`
    → 回调按 `belongsToCurrentRequest` 过滤 → `Binding.close()` 里 `unregisterRail`。

    不注销的后果不是资源泄漏，而是**跨请求污染**：轨留在实例上，下一个请求的
    模型调用会被它并进上一个客户端声明的工具面。单请求判据永远看不见这条。
    """

    def __init__(self, target: Any, rail: Any) -> None:
        self._target = target
        self._rail = rail
        self._closed = False

    async def close(self) -> None:
        """注销本次绑定的轨。**幂等**——请求路径上的清理常写在两处。"""
        if self._closed or self._rail is None:
            self._closed = True
            return
        self._closed = True
        await unregister_rail_quietly(
            self._target, self._rail, _logger, "端侧工具轨注销失败，可能影响后续请求的工具面"
        )


async def bind_client_tool_view(
    target: Any,
    view: ClientToolView,
    conversation_id: str = "",
    *,
    resume_anchor: str = "",
    pending_calls: dict[str, str] | None = None,
    wait_kinds: dict[str, str] | None = None,
) -> ClientToolBinding:
    """把一次调用的端侧工具视图绑成一条请求级轨（`CL-653e3ecd9129`、`CL-156d64d312ce`）。

    参数 conversation_id：本次调用的会话标识。轨用它做归属校验——注册期间任何
        并发请求触发的回调都会进到轨的方法里，不校验就会把 A 请求的工具面
        并进 B 的模型调用。对齐上游 `belongsToCurrentRequest`。
    参数 pending_calls：续接时本等待点上待决的调用 `{调用标识: 工具名}`（FEAT-009）。
        **视图为空而待决非空时照样绑**——上游 `ClientToolRail.bind` 只在两者都空时
        才返回空绑定。续接轮客户端可能不再声明工具面，不绑的话框架重新执行的
        待决调用落进常规执行路径，而服务端没有它的执行体。
    参数 wait_kinds：续接时本等待点上各待决项的中断种类 `{调用标识: 种类}`（Feat-DFX-003b）。
        种类已知而不是端侧工具的调用（权限确认等）挂在别的等待机制上，轨不把同一调用标识上的
        恢复输入当作客户端交回的工具结果（T90）。

    **不再往能力管理器里装工具**：那样做同时违反 `CL-653e3ecd9129`（要求绑到 Task
    执行上下文）与 `:80`（禁止注册为服务端工具目录），且会让同名端侧工具的
    第二个并发请求被误判成「与服务端工具重名」而失败——那个「服务端工具」
    正是第一个请求刚装进去的。

    合并次序与冲突检查仍由领域层的 `merge_tool_faces` 决定（规则框架中立），
    轨只在 `before_model_call` 里取值与写回。
    """
    if (view is None or view.is_empty()) and not pending_calls:
        return ClientToolBinding(target, None)
    if view is None:
        # 只有待决、没有工具面：轨仍要一个视图对象可问，给空视图而不是 None。
        view = ClientToolView()

    manager = callback_manager_of(target)
    if manager is None:
        _logger.warning("框架实例无回调管理器，端侧工具面本次不生效")
        return ClientToolBinding(target, None)

    from agent_runtime.adapters.outbound.agentcore.client_tool_rail import (  # noqa: PLC0415
        ClientToolRail,
    )

    rail = ClientToolRail(
        conversation_id=conversation_id,
        view=view,
        resume_anchor=resume_anchor,
        pending_calls=pending_calls,
        wait_kinds=wait_kinds,
    )
    await manager.register_rail(rail, target)
    # 可观测埋点：工具视图进入（`CL-9bb3e58896b9` 点名的第一项）。
    # **它是七项事实里唯一发生在执行链路之前的**——其余六项都在链路内、各有既有埋点。
    # 缺了它，「客户端到底声明了哪些工具」在链路上没有任何痕迹，而排查
    # 「模型为什么没调那个端侧工具」时第一个要问的就是它。
    _logger.info(
        "端侧工具视图进入：会话 %s，工具 %s（共 %d 个），待决调用 %s",
        conversation_id or "(未提供)",
        "、".join(view.names()),
        len(view.names()),
        "、".join(pending_calls or {}) or "无",
    )
    return ClientToolBinding(target, rail)
