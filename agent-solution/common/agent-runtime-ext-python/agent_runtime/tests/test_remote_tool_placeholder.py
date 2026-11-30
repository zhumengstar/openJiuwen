# coding: utf-8

"""一个 Card 一个工具占位判据（FEAT-004 §4.1 红线，§8 待补 ④）。

**红线原文**：「无 skills 的 Card **不**生成工具、对 LLM 不可见；一个 Card **至多一个**
Tool（不按 skill 逐个生成）」。此前实现按 skill 逐个生成，与红线相反——skills 多的远端会
往 LLM 工具表里塞一堆条目，稀释工具选择、并与 Java Feat-Func-004 对齐关系破裂。

占位工具的描述依次取 `skills[].description`、Card 的 `description`、固定句（§4.1；回落顺序与
固定句照上游 `RemoteA2aToolInstaller.description`），供 LLM 判断是否委派。**它只是占位**——
真正的 A2A 调用在 runtime 编排层，不在 agent-core 工具线程内同步阻塞。
"""
from __future__ import annotations

from agent_runtime.adapters.outbound.remote.directory import RemoteAgentEntry
from agent_runtime.adapters.outbound.remote.tools import card_to_tool


def _entry(skills, *, agent_id="billing-agent", url="https://remote/a2a", name="", description=""):
    return RemoteAgentEntry(
        agent_id=agent_id, url=url, skills=skills, name=name, description=description
    )


def test_multiple_skills_yield_exactly_one_tool():
    """红线：Card 有 N 个 skill → 仍只生成**一个**工具占位。"""
    entry = _entry([
        {"id": "query_balance", "description": "查询账户余额"},
        {"id": "transfer", "description": "转账"},
        {"id": "bill", "description": "账单查询"},
    ])
    tool = card_to_tool(entry)
    assert tool is not None
    assert isinstance(tool, dict), "返回单个工具，不是列表——列表形状本身就在诱导逐 skill 生成"


def test_no_skills_yields_no_tool():
    """红线：无 skills 的 Card 不生成工具、对 LLM 不可见。"""
    assert card_to_tool(_entry([])) is None


def test_unavailable_entry_yields_no_tool():
    """降级中的远端不生成工具——目录已置不可用，不得冒充可用远端。"""
    entry = _entry([{"id": "s", "description": "d"}])
    entry.available = False
    assert card_to_tool(entry) is None


def test_skill_descriptions_take_precedence_over_the_card():
    """有技能描述时描述只由技能描述构成，Card 的 name/description 不进描述。

    期望来源：上游 `RemoteA2aToolInstaller.description` 先取技能描述、非空即返回，不读 Card；
    文字形态沿用本版（「可提供的能力：」加各描述以「；」连接，手算）。生产装配此前不把 Card
    名称与描述记进目录，这一支对模型的输出修前修后逐字相同。

    怎样会失败：仍按行拼接 Card 名称、Card 描述与技能描述——装配把 Card 描述记进目录之后，
    模型看到的描述会凭空多出两行。
    """
    entry = _entry(
        [{"id": "query_balance", "description": " 查询账户余额 "},
         {"id": "transfer", "description": "转账"},
         {"id": "bill", "description": "   "}],
        name="账务智能体", description="处理账务相关请求",
    )
    assert card_to_tool(entry)["description"] == "可提供的能力：查询账户余额；转账"


def test_without_skill_descriptions_the_card_description_is_used():
    """技能都没有描述时回落到去掉首尾空白的 Card 描述（上游 `card.description().trim()`）。

    怎样会失败：只看技能描述——模型看到的描述是空串（修前经真实装配实测）。
    """
    entry = _entry(
        [{"id": "query_balance"}, {"id": "transfer", "description": "  "}],
        name="账务智能体", description="  处理账务相关请求\n",
    )
    assert card_to_tool(entry)["description"] == "处理账务相关请求"


def test_without_any_description_the_fixed_sentence_names_the_remote():
    """技能与 Card 都没有描述时用固定句，其中的远端名是配置的远端标识，不是 Card 的 name。

    期望值逐字抄自上游 `RemoteA2aToolInstaller.description` 的末支
    `"Delegate this request to remote A2A agent '" + remoteAgentName + "'."`；
    `remoteAgentName` 是登记名（上游 `A2AAgentCardDiscovery` 以配置的远端名登记）。
    """
    entry = _entry([{"id": "query_balance"}], name="账务智能体", description=" ")
    assert card_to_tool(entry)["description"] == (
        "Delegate this request to remote A2A agent 'billing-agent'."
    )


def test_tool_carries_routing_identity():
    """工具携带远端路由身份——委派中断据此定位远端（agentId/toolName 贯穿）。"""
    entry = _entry([{"id": "s", "description": "d"}])
    tool = card_to_tool(entry)
    assert tool["remote_agent_id"] == "billing-agent"
    assert tool["remote_url"] == "https://remote/a2a"
    assert tool["name"], "工具名不得为空——它是 toolName 关联身份的载体"


def test_skills_without_identifier_still_count_toward_capability():
    """无 id 的 skill 不再被整条丢弃——它的 description 仍是这个远端的能力事实。

    逐 skill 生成时无 id 就无法成名故必须丢弃；一个 Card 一个工具后，工具名来自 Card，
    skill 只贡献描述，因此不该因缺 id 而抹掉能力信息。
    """
    entry = _entry([{"description": "无 id 但有能力描述"}])
    tool = card_to_tool(entry)
    assert tool is not None
    assert "无 id 但有能力描述" in tool["description"]
