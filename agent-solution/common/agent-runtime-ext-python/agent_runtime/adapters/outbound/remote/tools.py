# coding: utf-8

"""远端 Card → 本地工具占位（FEAT-004 §4.1）。

**红线（§4.1，对齐 Java Feat-Func-004）**：
- 无 skills 的 Card **不**生成工具、对 LLM 不可见；
- 一个 Card **至多一个** Tool——**不按 skill 逐个生成**。

为什么不逐 skill 生成：skills 多的远端会往 LLM 工具表里塞一堆条目，稀释工具选择；而远端
本就是**一个**可委派对象，其内部技能划分是远端的实现细节，不该外泄成本地工具粒度。占位工具
的描述依次取各 `skills[].description`、Card 的 `description`、固定句，第一个非空的即是
（照上游 `RemoteA2aToolInstaller.description`），让 LLM 有信息判断是否委派，同时保持
"一个远端 = 一个委派入口"。

**这只是占位**：真正的 A2A 调用在 runtime 编排层（经中断轨 → 委派中断 → 远端调用），
不在 agent-core 工具线程内同步阻塞（§4.2，对齐 Feat-Func-026 §1.1）。中断轨见
`delegation_rail.RemoteDelegationRail`，本模块只产出工具规格（对应上游 `RemoteA2aToolSpec`）。
"""
from __future__ import annotations

from typing import Any, Optional

from agent_runtime.adapters.outbound.remote.directory import RemoteAgentEntry

#: 代理工具的入参结构，逐项照上游 `RemoteA2aToolInstaller.INPUT_SCHEMA`：对象类型、必填字符串字段
#: `remoteInput` 承载发往远端的用户消息文本、允许附加属性。不能留空：空结构对模型公布「不收任何
#: 参数」，模型一传参就被框架拒绝，也无从知道该把委派内容放在哪个参数里。沿革见台账 NAR-0398。
REMOTE_TOOL_INPUT_SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {
        "remoteInput": {
            "type": "string",
            "description": "Text to send as the remote A2A user message.",
        },
    },
    "required": ["remoteInput"],
    "additionalProperties": True,
}


def card_to_tool(entry: RemoteAgentEntry) -> Optional[dict]:
    """把远端目录项映射为**至多一个**本地工具占位；无 skills / 不可用 → ``None``。

    工具名取 `agent_id`——它同时是委派中断里的 `agentId`/`toolName` 关联身份载体。
    """
    if not entry.available or not entry.skills:
        return None  # 红线：无 skills 不注入；降级中的远端不冒充可用
    return {
        "name": entry.agent_id,
        "description": _describe(entry),
        "remote_agent_id": entry.agent_id,
        "remote_url": entry.url,
        # 每个规格一份副本：规格会被装进各智能体的工具卡片，共用同一个字典会让
        # 一处改动串到所有已装的卡片上。
        "input_schema": _schema_copy(),
    }


def _schema_copy() -> dict[str, Any]:
    """入参结构的深副本（两层字典，逐层复制）。"""
    schema = dict(REMOTE_TOOL_INPUT_SCHEMA)
    schema["properties"] = {
        key: dict(value) for key, value in REMOTE_TOOL_INPUT_SCHEMA["properties"].items()
    }
    schema["required"] = list(REMOTE_TOOL_INPUT_SCHEMA["required"])
    return schema


def _describe(entry: RemoteAgentEntry) -> str:
    """代理工具的描述：技能描述 → Card 描述 → 固定句，取第一个非空的（§4.1 消费面）。

    回落顺序与固定句逐字照上游 `RemoteA2aToolInstaller.description`：有非空白的技能描述就用它；
    否则用去掉首尾空白的 Card 描述；再否则用
    「Delegate this request to remote A2A agent '<远端名>'.」，远端名是配置里的远端标识
    （上游取登记名 `RemoteAgentEntry.name()`，不是 Card 的 `name`）。**描述永不为空**：
    空描述的工具，模型无从判断该不该委派。

    技能描述那一支沿用本版文字（「可提供的能力：」加各描述以「；」连接），与上游的换行连接不同；
    Card 的 `name` 不进描述（上游同样不用）。无 id 的 skill 不整条丢弃——工具名来自 Card 而非
    skill，skill 只需贡献描述。
    """
    capabilities = [(skill.get("description") or "").strip() for skill in entry.skills]
    capabilities = [c for c in capabilities if c]
    if capabilities:
        return "可提供的能力：" + "；".join(capabilities)
    card_description = (entry.description or "").strip()
    if card_description:
        return card_description
    return f"Delegate this request to remote A2A agent '{entry.agent_id}'."
