# coding: utf-8

"""材料移交实现 AgentCoreSkillInstaller（Feat-Func-005b §4.2.1、§13）。

## 为什么落在框架子包而不是 Skill Hub 子包

移交的对端是框架实例，用到的是框架的接收方法与计数读取路径，属框架差异；按总体设计
「每个外部系统一个子包，框架差异封在包内」，它归本子包。协调器与本模块之间只有端口
相连，两个出站子包互不导入。

## 它向框架索取三件事

| 需要什么 | 本包里的落点 |
|---|---|
| 一个**接收材料目录路径**的实例方法 | `BaseAgent.register_skill`，**协程**，入参是路径的字符串形式 |
| 一个**读技能条目数**的只读路径 | 实例的技能设施 → 技能注册表 → 计数 |
| 目标实例的**类型判定** | 有没有那个接收方法 |

**全程属性探测，不 import 框架包**——未安装该框架的部署不该因为导入失败而起不来，
与本子包其余部分一致。三条缺任何一条，移交都给不出「是否生效」的判断，
此时按「目标不承载 skill」处置并记诊断，**不抛失败**。

## 计数比对与同名重复

判定表三行：读不到计数 → 跳过校验不判失败；计数增长 → 成功；计数未增长 → 若成因是
同名已存在则判幂等成功，否则判移交失败。

**同名判定按本包的行为写，不照抄 Java 侧**：Java 的注册表对同名重复是「记一行日志、
计数不涨」，本包在不允许覆盖时直接抛。两侧「计数没涨」的成因不同，照抄 Java 的分支
会把本包的一次重名读成一次移交失败。本实现的判据是**事后这个技能在不在注册表里**——
不是异常消息的文本（文本会因语言与版本而变），也不是计数的差值。
"""
from __future__ import annotations

import logging
from typing import Optional, Sequence

from agent_runtime.ports.skill_hub import (
    LocalSkillEntry,
    SkillHubError,
    SkillHubErrorCategory,
    SkillMaterialInstaller,
)

_logger = logging.getLogger(__name__)

#: 接收方法名。**本设计固定的是契约而非名字**（详设 §4.2.1）：接收方法收目录路径。
_RECEIVER = "register_skill"

#: 技能设施的属性名候选。本包的实例只有私有字段，没有公开属性；两个都探是为了
#: 让该包补上公开属性时本实现不必跟着改。
_SKILL_UTIL_ATTRS = ("skill_util", "_skill_util")

#: 计数读不到时的哨兵值。用它而非 `None` 是为了让「读不到」与「计数为零」区分开——
#: 后者是合法读数（一个技能都没注册），前者是设施尚未初始化。
_UNREADABLE = -1


class AgentCoreSkillInstaller(SkillMaterialInstaller):
    """把本地材料目录交给框架实例。显式继承端口以获类型检查的结构符合性。"""

    async def install(self, agent: object, entries: Sequence[LocalSkillEntry]) -> None:
        """逐条移交。**不解析材料内容**——runtime 不解释 skill 包内容。

        参数 agent：框架实例；为空或不承载 skill 时记诊断并返回。
        参数 entries：待移交的材料条目，由协调器保证均已通过校验。
        抛出：移交确实未生效时抛移交失败分类，使调用方能在请求线上感知。
        """
        if agent is None or not entries:
            return
        receiver = getattr(agent, _RECEIVER, None)
        if not callable(receiver):
            _logger.warning(
                "Skill Hub 移交跳过：目标实例不承载 skill，类型=%s", type(agent).__name__
            )
            return
        # **逐条隔离**：一条失败不阻断其余，全部试完再报。
        #
        # 首条抛出即中断的写法有个隐蔽后果：协调器无论成败都记账（失败也算
        # 「该实例已处理」），于是批次里剩下的材料——它们通过了完整性与结构
        # 校验、就在池里——**从未交给框架实例，也永不会再交**，而第二次起的
        # 请求静默通过，没有一处诊断说这个实例缺着材料。一条材料的移交失败
        # 不构成其余材料不必交付的理由。
        failures: list[SkillHubError] = []
        for entry in entries:
            try:
                await self._install_one(agent, receiver, entry)
            except SkillHubError as exc:
                failures.append(exc)

        if not failures:
            return

        # 只报第一条会让运维以为只坏了一个，而实际可能整批都没生效。
        # 首条异常作为成因挂在链上，条数写进消息。
        raise SkillHubError(
            SkillHubErrorCategory.INSTALL_FAILED,
            f"{len(failures)}/{len(entries)} 条材料移交未生效；"
            f"首条成因：{failures[0].reason}",
        ) from failures[0]

    @staticmethod
    async def _install_one(agent: object, receiver: object, entry: LocalSkillEntry) -> None:
        material = entry.local_path
        name = material.name
        before = _skill_count(agent)

        try:
            # **交出去的是路径的字符串形式**：接收方的签名收字符串，随后自己转路径对象。
            # 直接递路径对象不在它声明的入参面上——上游对同一件事有记载：那会静默什么都不做。
            await receiver(str(material))  # type: ignore[operator]
        except Exception as exc:  # noqa: BLE001  下面按判定表分档，不一律判失败
            if _has_skill(agent, name):
                # 同名已存在：这是接收方已处理过的再次接收，不是移交失败。
                _logger.info(
                    "Skill Hub 移交判为幂等：材料=%s 成因=同名技能已在注册表内", name
                )
                return
            if before == _UNREADABLE:
                # **判定表第一行：技能设施尚未初始化，不判失败**。
                #
                # 真实的框架实例在未配置系统操作标识时不建技能设施，随后接收方在空设施上
                # 取属性而抛——那与「收下了没生效」是两回事，实例根本还没准备好承载技能。
                # 判失败会让一个正常的部署形态每次请求都失败。
                #
                # 这一档在异常分支里判，不只在「计数读数」那条路径上判：分段各自打桩时，
                # 段与段之间的缝没有判据覆盖。沿革见台账 NAR-0258。
                _logger.warning(
                    "Skill Hub 移交跳过：材料=%s 成因=技能设施尚未初始化（%s）",
                    name, type(exc).__name__,
                )
                return
            raise SkillHubError(
                SkillHubErrorCategory.INSTALL_FAILED,
                f"接收方拒绝了材料：材料={name} 异常类型={type(exc).__name__}",
            ) from exc

        after = _skill_count(agent)
        if _UNREADABLE in (before, after):
            # **不判失败**：读不到计数说明该实例的技能设施尚未初始化，
            # 那与「收下了没生效」是两回事。
            _logger.warning(
                "Skill Hub 移交跳过计数校验：材料=%s 成因=技能设施读不到计数", name
            )
            return
        if after > before:
            _logger.info(
                "Skill Hub 材料移交生效：材料=%s 计数 %d→%d", name, before, after
            )
            return
        if _has_skill(agent, name):
            _logger.info("Skill Hub 移交判为幂等：材料=%s 成因=同名技能已在注册表内", name)
            return
        # 计数没涨、注册表里也没有它——接收方**收下了但一个也没注册**。
        # 不判失败的话，Agent 会带着一个自己以为有、实际没有的能力进入服务。
        raise SkillHubError(
            SkillHubErrorCategory.INSTALL_FAILED,
            f"移交未生效：材料={name} 计数未增长且注册表内无同名技能（{before}→{after}）",
        )


def _skill_util(agent: object) -> Optional[object]:
    for attr in _SKILL_UTIL_ATTRS:
        util = getattr(agent, attr, None)
        if util is not None:
            return util
    return None


def _skill_manager(agent: object) -> Optional[object]:
    util = _skill_util(agent)
    if util is None:
        return None
    return getattr(util, "skill_manager", None)


def _skill_count(agent: object) -> int:
    """读技能条目数；读不到返回哨兵值。**任何异常都当读不到**，不上抛——
    读计数是诊断手段，它自己失败不该把一次移交变成一次失败。
    """
    manager = _skill_manager(agent)
    counter = getattr(manager, "count", None)
    if not callable(counter):
        return _UNREADABLE
    try:
        value = counter()
    except Exception:  # noqa: BLE001  见文档字符串
        return _UNREADABLE
    return value if isinstance(value, int) else _UNREADABLE


def _has_skill(agent: object, name: str) -> bool:
    """注册表里有没有这个名字的技能。

    技能名取材料目录名——那是本包自己的命名规则（从 SKILL.md 的所在目录取名）。
    读不到判定入口时返回假：**拿不准时按「没有」处置**，宁可把一次幂等重名报成
    移交失败，也不把一次真的没生效报成成功。前者是一次可诊断的请求失败，
    后者是一个静默缺能力的 Agent。
    """
    manager = _skill_manager(agent)
    probe = getattr(manager, "has", None)
    if not callable(probe):
        return False
    try:
        return bool(probe(name))
    except Exception:  # noqa: BLE001  同上
        return False


__all__ = ["AgentCoreSkillInstaller"]
