# coding: utf-8

"""【已废弃】旧集成模型：远端工具在 agent-core 工具线程内同步调 A2A。

**废弃原因（FEAT-004 §4.2）**：本模块把真正的 A2A 调用放在 agent-core 工具线程内同步阻塞，
而 §4.2 明令「真正的 A2A 调用在 runtime 编排层，**不**在 agent-core 工具线程内同步阻塞」。
后果：工具线程被远端 RTT 占住整条 rail 卡住；远端 INPUT_REQUIRED 还要在工具线程里再嵌套
一层 session.interact，把"远端等待"与"本地工具等待"压在同一调用栈上，取消/超时/影子任务
都无处安放。

**替代**：`delegation_rail.RemoteDelegationRail`（执行工具前的中断轨只产委派，工具体不执行）+
`delegation_rail.RemoteToolInstaller`（按远端目录把代理工具装到智能体上）+
`ServeOrchestrator` 的委派拦截与批次执行。代理工具**无从**发起远端调用——它只有卡片、没有执行体。

保留至部署级 E2E 切换到新链路为止（旧链路已由部署级 E2E 验证过 wire 契约，
新链路的部署级验证补齐前不删，避免验证真空）。**新代码不得使用本模块。**

---

原文档：远端 Card skills → agent-core 可调用工具（FEAT-004 §2 card skills 生成本地工具）。

RemoteToolInvoker：本地 Agent LLM 调该工具时，invoke 驱动 RemoteCallCoordinator 向远端发起
A2A 流式调用并归一结果：
  - 远端 COMPLETED → 返回结果文本给本地 Agent（继续推理）；
  - 远端 FAILED → **把失败作为工具结果回灌**（FEAT-004/009：异常 outcome 不直接 raise/置 Task
    FAILED，由 Agent 判断）；
  - 远端 INPUT_REQUIRED → 经 agent-core session.interact() **挂起本地 Agent** 并投影远端提示，
    等用户续接（远端等待映射为本地父 Task 中断，§5.1.2）。

build_remote_tool 把 invoker 包成 agent-core LocalFunction（供 Agent 消费，执行面归 FEAT-002）。
agent-core 绑定 lazy import（本模块可裸导；invoker 的 COMPLETED/FAILED 路径不触 agent-core）。
"""
from __future__ import annotations

from typing import Any

from agent_runtime.domain.result import QueryChunk


class RemoteToolInvoker:
    """远端工具调用体：驱动 coordinator，归一为工具结果文本。"""

    def __init__(self, remote_agent_id: str, coordinator: Any) -> None:
        self._agent_id = remote_agent_id
        self._coord = coordinator

    async def invoke(self, query: str = "", *, context_id: str = "") -> str:
        outcome = ""
        async for result in self._coord.call(self._agent_id, query, context_id=context_id):
            if result.is_answer:
                # 终答块（Feat-Func-002b §4.4）；完成由流正常结束表达。
                outcome = result.content
            elif result.is_completion and result.content and not outcome:
                # 完成信号的正文只作回落：远端只给 COMPLETED 状态文本、没有终答块时用它
                # （上游远端客户端同法：artifact 优先、状态正文回落）。
                outcome = result.content
            elif result.type == QueryChunk.TYPE_ERROR:
                # 异常 outcome 作工具结果回灌（不直接 raise/置 FAILED，由 Agent 判断）。
                outcome = f"[远端调用失败] {result.message}"
            elif result.type == QueryChunk.TYPE_INTERRUPT:
                # 远端等待输入 → 挂起本地 Agent、投影远端提示（session.interact 需 agent-core）。
                await self._suspend(result.content)
        return outcome

    @staticmethod
    async def _suspend(prompt: str) -> Any:
        from openjiuwen.core.session import get_current_session  # lazy：仅中断路径需 agent-core

        session = get_current_session()
        if session is None:
            return None
        return await session.interact(prompt)


def build_remote_tool(tool_desc: dict, coordinator: Any) -> Any:
    """把远端工具占位（card_to_tool 产出，一个 Card 一个）包成 agent-core LocalFunction。"""
    from openjiuwen.core.foundation.tool import ToolCard, tool

    invoker = RemoteToolInvoker(tool_desc["remote_agent_id"], coordinator)

    async def _fn(query: str = "") -> str:  # agent-core 工具入口（schema 自 query 抽取）
        return await invoker.invoke(query)

    return tool(
        _fn,
        card=ToolCard(
            id=tool_desc["name"],
            name=tool_desc["name"],
            description=tool_desc.get("description", ""),
        ),
    )
