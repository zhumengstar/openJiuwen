# coding: utf-8

"""Agent Card 构造（FEAT-001）。

把 runtime 的服务面身份物化为标准 A2A AgentCard（JSONRPC binding + streaming 能力）。
a2a-sdk protobuf 绑定隔离在本 inbound 包——application/domain 不见 AgentCard。
"""
from __future__ import annotations

from typing import List, Optional

from a2a.types.a2a_pb2 import AgentCapabilities, AgentCard, AgentInterface, AgentSkill
from a2a.utils.constants import PROTOCOL_VERSION_1_0, TransportProtocol

#: 技能项允许的键，逐字对齐上游 `SkillProperties` 的七个字段
#: （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
#: com/openjiuwen/service/app/config/A2AProperties.java` 的 `SkillProperties`）。
_SKILL_KEYS = frozenset(
    {"id", "name", "description", "tags", "examples", "inputModes", "outputModes"}
)

#: 模态默认值，同上游：不给默认值等于卡片声称不接受任何模态。
#: 卡片级默认模态。取自上游 `A2AProperties`（`List.of("text", "text/plain")`），
#: 比技能级的 `SkillProperties` 多一个 `text/plain`——两者在上游本就不同，照抄。
_CARD_DEFAULT_MODES = ("text", "text/plain")

_DEFAULT_MODES = ("text",)


def build_agent_card(
    *,
    name: str,
    description: str,
    version: str,
    url: str,
    streaming: bool = True,
    push_notifications: bool = False,
    skills: Optional[List[dict]] = None,
    #: 卡片级的默认输入／输出模态（`CL-2311ca1cd63c` 点名的七项公开事实之一）。
    #:
    #: **与技能级的 `inputModes` / `outputModes` 是两层**：技能级每个 skill 各一份，
    #: 卡片级说的是「这个 Agent 整体默认接受与产出什么模态」，调用方据它做能力协商。
    #: 不传（`None`）取卡片级默认模态，显式传空列表则不输出（见函数体内的说明）。
    #: 沿革见台账 NAR-0011。
    default_input_modes: Optional[List[str]] = None,
    default_output_modes: Optional[List[str]] = None,
) -> AgentCard:
    """构造单 Agent 的 A2A Card（对齐存量 _build_va_card：JSONRPC binding + capabilities）。"""
    card = AgentCard(name=name, description=description, version=version)
    card.supported_interfaces.append(
        AgentInterface(
            protocol_binding=TransportProtocol.JSONRPC,
            url=url,
            protocol_version=PROTOCOL_VERSION_1_0,
        )
    )
    card.capabilities.CopyFrom(
        AgentCapabilities(streaming=streaming, push_notifications=push_notifications)
    )
    # **卡片级模态默认输出，与技能级同一取向**（`Feat-Func-001b` §11.4）。
    #
    # 存量两个层级都不产、上游两个层级都产（卡片级默认
    # `List.of("text", "text/plain")`，见 `A2AProperties`）。卡片级与技能级取向不同时，
    # 同一份卡片上「本版对卡片模态的立场」说不清。
    #
    # 宿主显式传空列表即可关掉——那是宿主的选择，不是本版的默认形态。沿革见台账 NAR-0012。
    _in = _CARD_DEFAULT_MODES if default_input_modes is None else default_input_modes
    _out = _CARD_DEFAULT_MODES if default_output_modes is None else default_output_modes
    if _in:
        card.default_input_modes.extend(list(_in))
    if _out:
        card.default_output_modes.extend(list(_out))
    for spec in skills or []:
        unknown = set(spec) - _SKILL_KEYS
        if unknown:
            # **拼错的键不静默丢弃**。原实现只映射四个字段，宿主按上游的配置面
            # 传 examples / inputModes / outputModes 会被无声吃掉——产出的卡片少了
            # 三项而两端都不报错，只有比对 JSON 才看得出来。
            raise ValueError(
                f"技能项含未知键 {sorted(unknown)}；可用键：{sorted(_SKILL_KEYS)}"
            )
        card.skills.append(
            AgentSkill(
                id=spec.get("id", ""),
                name=spec.get("name", ""),
                description=spec.get("description", ""),
                tags=list(spec.get("tags", [])),
                examples=list(spec.get("examples", [])),
                # 输入输出模态的默认值取自上游 `SkillProperties`
                # （`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
                # com/openjiuwen/service/app/config/A2AProperties.java` 的 `SkillProperties`，两者都默认
                # `["text"]`）——默认空列表会让卡片声称「不接受任何模态」。
                input_modes=list(spec.get("inputModes", _DEFAULT_MODES)),
                output_modes=list(spec.get("outputModes", _DEFAULT_MODES)),
            )
        )
    return card
