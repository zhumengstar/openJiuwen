# coding: utf-8

"""托管实例声明与共享生命周期契约（Feat-Func-037b §2.3、§4.2，端口层）。

**端口层只放数据与校验，不依赖任何实现**：`HostedAgentEntry`、
`HostedAgentDefinitions`、builder、名字合法性判定与 `SharedLifecycle` 协议。
对照上游 `spec.hosting.HostedAgentDefinitions`（builder、正则、四种构建期异常）
与 `spec.hosting.HostedSharedLifecycle`（prepare/start/stop）。

**注册 ID 是全篇的路由键与存储隔离键**：URL 路径、Card、清单、Runtime 存储前缀、
逐实例日志、托管模式下的执行器身份都用它。合法性只有一条正则
`[A-Za-z0-9][A-Za-z0-9_-]*`——首字符限字母数字（URL 段不能以 `-`/`_` 开头被误读），
大小写敏感，`a` 与 `A` 是两个实例。校验放在**登记的入口**（`add`、`default_agent`、
`hosted_namespace`），不放在消费侧：拼错的 ID 越早死越好。

**对象身份而非相等**：「同一处理器登两个名」按 `is`（对象身份）判，不按 `==`——
两个「相等但不同一」的处理器对象是合法的两个实例（各自状态各自隔离）；反过来，
同一对象登两个名才是真冲突（两个路由共享一份处理器内部状态，隔离承诺作废）。

**builder 构建后可继续用**：`build()` 不冻结 builder，只冻结它当时的快照
（`entries` 是元组、数据类冻结）。已构建的声明集合与 builder 后来的变化无关。
"""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Mapping, Optional, Protocol, runtime_checkable

from agent_runtime.ports.handler import AgentHandler

#: 注册 ID 的唯一合法性：首字符字母数字，其余字母数字横杠下划线。
_AGENT_ID_RE = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]*")


def is_valid_agent_id(agent_id: object) -> bool:
    """注册 ID 是否合法（§4.2 构建期校验共用这一处判定）。

    非字符串一律不合法：`None`、数字键（YAML 里裸写的数字）拼进来的 ID 到 URL
    路径与存储前缀都无处安放，启动期失败优于运行期错选。
    """
    return isinstance(agent_id, str) and _AGENT_ID_RE.fullmatch(agent_id) is not None


@dataclass(frozen=True)
class HostedAgentEntry:
    """一条托管实例登记：注册 ID 与处理器对象（原对象引用，不复制、不包装）。

    构造即校验：名字非法 → `ValueError("Invalid hosted agent ID")`；
    处理器不满足 `AgentHandler` 端口 → `TypeError("Hosted agent handler is required")`。
    """

    agent_id: str
    handler: AgentHandler

    def __post_init__(self) -> None:
        if not is_valid_agent_id(self.agent_id):
            raise ValueError("Invalid hosted agent ID")
        if not isinstance(self.handler, AgentHandler):
            raise TypeError("Hosted agent handler is required")


@dataclass(frozen=True)
class HostedAgentDefinitions:
    """冻结的托管实例声明集合（登记顺序、默认实例）。

    不变量（§4.2 数据表）：至少一项；名字互异；处理器对象互异（按身份）；
    默认实例在集内。经 `builder()` 构建时这些已由 builder 保证；直接构造
    同样受同一套校验约束，两条路不产生不同强度的对象。
    """

    entries: tuple[HostedAgentEntry, ...]
    default_agent_id: str

    def __post_init__(self) -> None:
        if not self.entries:
            raise ValueError("At least one hosted agent is required")
        seen_names: set[str] = set()
        handler_name: dict[int, str] = {}
        for entry in self.entries:
            if not is_valid_agent_id(entry.agent_id):
                raise ValueError("Invalid hosted agent ID")
            if not isinstance(entry.handler, AgentHandler):
                raise TypeError("Hosted agent handler is required")
            if entry.agent_id in seen_names:
                raise ValueError(f"Duplicate hosted agent ID: {entry.agent_id}")
            seen_names.add(entry.agent_id)
            handler_id = id(entry.handler)
            if handler_id in handler_name:
                raise ValueError(f"Handler already registered as: {handler_name[handler_id]}")
            handler_name[handler_id] = entry.agent_id
        if self.default_agent_id not in seen_names:
            raise ValueError(f"Default hosted agent is not registered: {self.default_agent_id}")

    @staticmethod
    def builder() -> "HostedAgentDefinitionsBuilder":
        """新建一个空 builder（§4.2 唯一构建入口）。"""
        return HostedAgentDefinitionsBuilder()


class HostedAgentDefinitionsBuilder:
    """声明集合的链式构建器。非线程安全：构建在构建应用时单线程完成。

    每个失败都**不改变已登记状态**：校验失败的 `add` 不留条目，
    失败的 `default_agent` 不动此前的选择。
    """

    def __init__(self) -> None:
        self._entries: list[HostedAgentEntry] = []
        self._default: Optional[str] = None

    def add(self, agent_id: str, handler: AgentHandler) -> "HostedAgentDefinitionsBuilder":
        """登记一个实例（§4.2 方法表）。

        次序：条目校验（名字、处理器端口符合）→ 查重名
        （`Duplicate hosted agent ID: <名>`）→ 按对象身份查同一处理器已登过名
        （`Handler already registered as: <已登记名>`）。全部通过才落条目。
        """
        entry = HostedAgentEntry(agent_id, handler)
        for existing in self._entries:
            if existing.agent_id == entry.agent_id:
                raise ValueError(f"Duplicate hosted agent ID: {entry.agent_id}")
        for existing in self._entries:
            if existing.handler is entry.handler:
                raise ValueError(f"Handler already registered as: {existing.agent_id}")
        self._entries.append(entry)
        return self

    def default_agent(self, agent_id: str) -> "HostedAgentDefinitionsBuilder":
        """指定默认实例（§4.2 方法表）。

        语法非法立即失败（`Invalid default hosted agent ID`）；多次调用后者覆盖
        前者；**此处不校验是否已登记**——「登记的默认不在集内」由 `build` 报，
        那时集合已定，错误归因才准确。
        """
        if not is_valid_agent_id(agent_id):
            raise ValueError("Invalid default hosted agent ID")
        self._default = agent_id
        return self

    def build(self) -> HostedAgentDefinitions:
        """构建冻结的声明集合（§4.2 方法表）。

        空集合 → `ValueError("At least one hosted agent is required")`；
        未指定默认 → 登记首项；指定但不在集内 →
        `ValueError("Default hosted agent is not registered: <名>")`。
        builder 后续的变化不影响已构建结果。
        """
        if not self._entries:
            raise ValueError("At least one hosted agent is required")
        default = self._default if self._default is not None else self._entries[0].agent_id
        if default not in {entry.agent_id for entry in self._entries}:
            raise ValueError(f"Default hosted agent is not registered: {default}")
        return HostedAgentDefinitions(
            entries=tuple(self._entries), default_agent_id=default
        )


@runtime_checkable
class SharedLifecycle(Protocol):
    """进程级共享资源的启停契约（§4.6；上游 `HostedSharedLifecycle`）。

    实现者必须保证：①`prepare` 在装配期由外壳同步调用**恰好一次**，只做校验
    与绑定、不占外部资源、不启动后台任务，重复调用 → `RuntimeError`；
    ②`start` 与 `stop` 只在生命周期内由协调器调用，`stop` 容忍「只完成了一部分
    `start`」且幂等；③`stop` 不抛出会阻断其余共享件清理的异常（要抛由协调器
    记录类型后继续，见 §4.4.3 关停时序）。
    """

    def prepare(self, application_name: str, definitions: HostedAgentDefinitions) -> None:
        """装配期绑定（同步）：只做校验与绑定，不启动任何东西。"""
        ...

    async def start(self) -> None:
        """生命周期内启动（全部实例装配完成后才调用）。"""
        ...

    async def stop(self, remaining_wait_s: Optional[float] = None) -> None:
        """生命周期内关停；`remaining_wait_s` 是共用截止时间的剩余量。"""
        ...


# ── Card 工厂的配置面（ports 数据，Feat-Func-037b §4.4.3）──────────────────
#
# `adapters/inbound/a2a/hosted_card.py` 的 `HostedCardFactory` 要在装配期读配置：
# 全局 Card 面（版本、模态、能力位、公开地址、JSON-RPC 路径）与逐实例覆盖项。
# 以前它直接 import `bootstrap.config.runtime_config.RuntimeConfig`——adapters 依赖
# bootstrap 是反向边（arch 门禁 `DEP-DIRECTION`，宪法 §二 INV-1/INV-5）。
#
# 这里放的是**数据**，不是协议：端口层「只放数据与校验」（模块文档首段），且
# 配置面由装配层解出后注入是唯一合法方向（bootstrap→ports）。转换件
# `bootstrap/config/hosted_card_settings.py::hosted_card_settings` 只做逐字段搬运，
# **不做任何校验**——公开地址规范化、JSON-RPC 路径白名单、「配置键 ⊆ 登记 ID」
# 三条校验留在工厂原地，既有行为判据钉的仍是原逻辑。
#
# 三个字段面只取工厂实际读到的项。`remote_agents`（实例局部远端目录）**不进**：
# 端点合并在装配层另处完成，Card 工厂不读它。


@dataclass(frozen=True)
class HostedSkillSettings:
    """配置里的单个技能项（工厂把它翻成 Card 的技能字典）。"""

    id: str
    name: str
    description: str
    tags: tuple[str, ...] = ()
    examples: tuple[str, ...] = ()
    input_modes: tuple[str, ...] = ()
    output_modes: tuple[str, ...] = ()


@dataclass(frozen=True)
class HostedInstanceSettings:
    """单个实例的覆盖项（配置 `openjiuwen.service.a2a.agents.<注册ID>` 段）。

    `None` 与空元组的区别是**有意义的**：`None` 表示「没写这一项」，按 §4.4.3
    的继承规则从全局面取值；空元组是「写了空列表」，在配置绑定阶段即被拒收。
    转换件必须原样保留这个区别，否则继承规则静默改义。
    """

    agent_name: Optional[str] = None
    agent_description: str = ""
    version: Optional[str] = None
    skills: tuple[HostedSkillSettings, ...] = ()
    default_input_modes: Optional[tuple[str, ...]] = None
    default_output_modes: Optional[tuple[str, ...]] = None
    streaming: Optional[bool] = None
    push_notifications: Optional[bool] = None


@dataclass(frozen=True)
class HostedCardSettings:
    """`HostedCardFactory` 读配置的全部面（全局 Card 面 + 逐实例覆盖项）。

    构造形参名在工厂里仍叫 `config`（详设 §2.3.2 的签名不变），类型是这份数据。
    """

    # 无缺省：JSON-RPC 路径由装配层从配置解出（内层的字符串字面量不得含外层协议名，
    # arch 门禁 OUTER-NAME-LITERAL——默认值写成那个字面量同样算）。
    json_rpc_path: str
    public_url: str = ""
    version: str = "1.0.0"
    streaming: bool = True
    default_input_modes: tuple[str, ...] = ()
    default_output_modes: tuple[str, ...] = ()
    instances: Mapping[str, HostedInstanceSettings] = field(default_factory=dict)


__all__ = [
    "HostedAgentDefinitions",
    "HostedAgentDefinitionsBuilder",
    "HostedAgentEntry",
    "HostedCardSettings",
    "HostedInstanceSettings",
    "HostedSkillSettings",
    "SharedLifecycle",
    "is_valid_agent_id",
]
