# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,protected-access


"""材料移交实现的判据（Feat-Func-005b §4.2.1、§13 的三个取值点）。

覆盖详设 §12.2 的 T-28（接收面缺失时退化）、T-29（同名重复判幂等），以及 §4.2.1
「计数比对的三种读数与处置」判定表的每一行。

**期望值来源是实际安装的框架包的行为原文**（详设 §13 要求「三个取值点在实现时对着
该包确定」）：

| 取值点 | 该包里的落点 |
|---|---|
| 接收方法 | `openjiuwen/core/single_agent/base.py` 的 `BaseAgent.register_skill`，**协程**，入参 `str | List[str]` |
| 计数读取路径 | 同包 `skills/skill_util.py` 的 `SkillUtil.skill_manager` → `skills/skill_manager.py` 的 `SkillManager.count()`；`BaseAgent` 上**没有公开的 skill_util 属性**，只有私有字段 |
| 同名判定 | 同文件 `SkillManager.has(name)`；技能名取材料目录名（`_create_skill_from_path` 里 `Skill(name=skill_dir.name, ...)`） |

**与 Java 侧的一处真实差异**：Java 的注册表对同名重复是「记一行日志、计数不涨」，
Python 这一版是 `_add_to_registry` 抛 `ValueError`（`overwrite` 默认假）。故「计数没涨」
在两侧的成因不同，判定要按本包的行为写，不能照抄 Java 的分支。

**这组判据必须能红**：把「计数没涨即判失败」改成恒不失败、把同名判定去掉、
或把接收面缺失当成失败上抛，对应判据立刻失败。
"""
from __future__ import annotations

from pathlib import Path

import pytest

from agent_runtime.adapters.outbound.agentcore.skill_install import AgentCoreSkillInstaller
from agent_runtime.ports.skill_hub import (
    LocalSkillEntry,
    SkillHubError,
    SkillHubErrorCategory,
)


class FakeSkillManager:
    """技能注册表替身，按本包 `SkillManager` 的语义实现 `count` 与 `has`。"""

    def __init__(self) -> None:
        self.names: set[str] = set()

    def count(self) -> int:
        return len(self.names)

    def has(self, name: str) -> bool:
        return name in self.names


class FakeSkillUtil:
    def __init__(self) -> None:
        self._manager = FakeSkillManager()

    @property
    def skill_manager(self) -> FakeSkillManager:
        return self._manager


class FakeAgent:
    """框架实例替身：**接收方法是协程**，与本包的 `BaseAgent.register_skill` 一致。"""

    def __init__(self, *, private_only: bool = True) -> None:
        util = FakeSkillUtil()
        # 本包的 BaseAgent 只有私有字段 `_skill_util`，没有公开属性；
        # 判据默认按真实形态给私有字段，另有用例验公开属性也认。
        if private_only:
            self._skill_util = util
        else:
            self.skill_util = util
        self._util = util
        #: 每次接收到的入参，判据据此断言「交出去的是目录路径的字符串形式」。
        self.received: list[object] = []
        #: 置真即让接收方法「收下了但一个也没注册」——静默丢弃那种形态。
        self.silently_drop = False
        #: 置一个异常即让接收方法抛出。
        self.raises: BaseException | None = None

    async def register_skill(self, skill_path):
        self.received.append(skill_path)
        if self.raises is not None:
            raise self.raises
        if not self.silently_drop:
            self._util.skill_manager.names.add(Path(str(skill_path)).name)


class BareAgent:
    """既没有接收方法、也没有计数读取路径的实例——这类本就不承载 skill。"""


class CountlessAgent:
    """有接收方法但读不到计数：技能设施尚未初始化的形态。"""

    def __init__(self) -> None:
        self.received: list[object] = []

    async def register_skill(self, skill_path):
        self.received.append(skill_path)


def _entry(tmp_path: Path, name: str) -> LocalSkillEntry:
    material = tmp_path / "asset" / name
    material.mkdir(parents=True, exist_ok=True)
    (material / "SKILL.md").write_text("---\ndescription: x\n---\n", encoding="utf-8")
    return LocalSkillEntry(skill_id="asset", local_path=material)


# ── 计数比对判定表的三行 ────────────────────────────────────────────────


async def test_count_grows_means_the_handover_took_effect(tmp_path):
    """计数增长 → 移交成功（判定表第三行）。"""
    agent, entry = FakeAgent(), _entry(tmp_path, "demo")

    await AgentCoreSkillInstaller().install(agent, [entry])

    assert agent._util.skill_manager.count() == 1


async def test_the_material_directory_is_handed_over_as_a_path_string(tmp_path):
    """交出去的是目录路径的**字符串形式**。

    本包的接收方法签名收 `str | List[str]`，随后自己转成 `Path`；直接把 `Path` 对象
    递进去在类型上不属于它声明的入参面。上游对同一件事有逐字记载：
    传路径对象会**静默什么都不做**。
    """
    agent, entry = FakeAgent(), _entry(tmp_path, "demo")

    await AgentCoreSkillInstaller().install(agent, [entry])

    assert agent.received == [str(entry.local_path)]
    assert all(isinstance(x, str) for x in agent.received)


async def test_count_unchanged_without_a_duplicate_is_a_handover_failure(tmp_path):
    """计数未增长且不是同名重复 → 移交失败（判定表第二行的后半）。

    这正是「收下了但实际没生效」那种形态：不判失败的话，Agent 会带着一个自己以为
    有、实际没有的能力进入服务。
    """
    agent, entry = FakeAgent(), _entry(tmp_path, "demo")
    agent.silently_drop = True

    with pytest.raises(SkillHubError) as caught:
        await AgentCoreSkillInstaller().install(agent, [entry])

    assert caught.value.category is SkillHubErrorCategory.INSTALL_FAILED


async def test_t29_duplicate_name_counts_as_idempotent_success(tmp_path):
    """同名重复 → **幂等成功，不抛失败**（T-29、判定表第二行的前半）。

    多个资产的压缩包可能带同名的技能目录，接收方对同名的第二次接收是「已存在」
    而非「失败」。判成失败会让一次请求因为一个重名而整体失败。
    """
    agent = FakeAgent()
    first = _entry(tmp_path / "a", "shared-name")
    second = _entry(tmp_path / "b", "shared-name")
    installer = AgentCoreSkillInstaller()
    await installer.install(agent, [first])

    agent.silently_drop = True  # 第二次「计数没涨」
    await installer.install(agent, [second])  # 不得抛出

    assert agent._util.skill_manager.count() == 1


async def test_duplicate_signalled_by_exception_counts_as_idempotent_success(tmp_path):
    """接收方以异常表达同名重复时同样判幂等成功。

    **这一条是本包与 Java 侧的真实差异**：Java 的注册表对同名是记一行日志、计数不涨；
    本包的 `_add_to_registry` 在 `overwrite` 为假时直接抛。判定不能照抄 Java 的分支，
    否则一次重名会变成一次移交失败。**判据是「事后这个技能在不在注册表里」**，
    不是异常消息的文本——文本会因语言与版本而变。
    """
    agent = FakeAgent()
    agent._util.skill_manager.names.add("demo")  # 先前已注册过同名
    entry = _entry(tmp_path, "demo")
    agent.raises = ValueError("Skill already exists: demo")

    await AgentCoreSkillInstaller().install(agent, [entry])  # 不得抛出

    assert agent._util.skill_manager.count() == 1


async def test_receiver_raising_for_another_reason_is_a_handover_failure(tmp_path):
    """接收方因其他原因抛出 → 移交失败。"""
    agent, entry = FakeAgent(), _entry(tmp_path, "demo")
    agent.raises = RuntimeError("注册表内部错误")

    with pytest.raises(SkillHubError) as caught:
        await AgentCoreSkillInstaller().install(agent, [entry])

    assert caught.value.category is SkillHubErrorCategory.INSTALL_FAILED


# ── T-28 接收面缺失时的退化 ─────────────────────────────────────────────


async def test_t28_agent_without_a_receiver_is_skipped_not_failed(tmp_path):
    """目标实例没有接收方法：**记诊断并返回，不抛失败**（T-28）。

    那不是移交失败，是这类实例本就不承载 skill。抛出会让一个正常的部署形态
    （框架适配件拿不到可接收实例）表现为每次请求都失败。
    """
    entry = _entry(tmp_path, "demo")

    await AgentCoreSkillInstaller().install(BareAgent(), [entry])  # 不得抛出


async def test_t28_unreadable_count_skips_the_count_check_without_failing(tmp_path):
    """计数读不到：跳过计数校验、记警告，**不判失败**（判定表第一行）。

    读不到说明该实例的技能设施尚未初始化，那与「收下了没生效」是两回事。
    """
    agent, entry = CountlessAgent(), _entry(tmp_path, "demo")

    await AgentCoreSkillInstaller().install(agent, [entry])  # 不得抛出

    assert agent.received == [str(entry.local_path)]


async def test_t28_receiver_raising_because_the_facility_is_uninitialised_is_not_a_failure(tmp_path):
    """技能设施尚未初始化时接收方抛出：**记诊断并返回，不判失败**（判定表第一行）。

    这一行此前被漏掉了，是端到端判据打出来的：真实的框架实例在未配置系统操作标识时
    `lazy_init_skill` 直接返回，技能设施留空，随后 `register_skill` 在空设施上取属性
    而抛。那与「收下了没生效」是两回事——实例根本还没准备好承载技能。

    判据的分界是**计数读不read得到**：读不到即设施未初始化，这一档不判失败；
    读得到而接收方仍抛出（另一条判据覆盖），才是真的移交失败。
    """
    agent, entry = CountlessAgent(), _entry(tmp_path, "demo")

    async def raising(_path):
        raise AttributeError("'NoneType' object has no attribute 'register_skills'")

    agent.register_skill = raising  # type: ignore[assignment]

    await AgentCoreSkillInstaller().install(agent, [entry])  # 不得抛出


async def test_public_skill_util_attribute_is_also_accepted(tmp_path):
    """公开的技能设施属性同样认——本设计固定的是**契约**（计数可读）而非名字。"""
    agent, entry = FakeAgent(private_only=False), _entry(tmp_path, "demo")

    await AgentCoreSkillInstaller().install(agent, [entry])

    assert agent._util.skill_manager.count() == 1


# ── 边界与职责边界 ──────────────────────────────────────────────────────


async def test_no_target_and_no_entries_are_both_no_ops(tmp_path):
    """空目标与空条目都直接返回。"""
    installer = AgentCoreSkillInstaller()

    await installer.install(None, [_entry(tmp_path, "demo")])
    await installer.install(FakeAgent(), [])


async def test_all_entries_are_handed_over(tmp_path):
    """一批材料逐条交出去，不是只交第一条。

    `FEAT-005:39`：通过校验的材料必须移交给 `agent-core` 或框架适配入口。判据不只看
    移交实现被调了几次，还看**接收方一侧的技能计数**——「调用发出去了」与「材料到了
    下游」是两件事，只判前者时一个吞掉入参的接收方照样全绿。
    """
    agent = FakeAgent()
    entries = [_entry(tmp_path / f"p{i}", f"demo-{i}") for i in range(3)]

    await AgentCoreSkillInstaller().install(agent, entries)

    assert len(agent.received) == 3
    assert agent._util.skill_manager.count() == 3


async def test_installer_never_reads_the_material_content(tmp_path):
    """移交实现**不解析材料内容**（上位明写 runtime 不解释 skill 包内容）。

    判法是把 SKILL.md 换成读一次就爆的东西：只要移交实现碰它，判据立刻转红。

    `FEAT-005:152` 的两条禁令在这里合成一条可判事实：不得把 skill instructions 注入
    运行时 prompt、不得绕过 `agent-core` 解释 skill 内容——**没读过的内容注入不了，
    也解释不了**。判「读没读」比判「注没注入」更硬：后者要枚举所有注入位置。
    """
    agent = FakeAgent()
    entry = _entry(tmp_path, "demo")
    unreadable = entry.local_path / "SKILL.md"
    unreadable.unlink()
    unreadable.mkdir()  # 目录不是文件：任何 read_text 都会抛 IsADirectoryError

    await AgentCoreSkillInstaller().install(agent, [entry])

    assert agent._util.skill_manager.count() == 1


# ── 目标解析：框架适配件的可选能力协议 ─────────────────────────────────


class FakeResourceMgr:
    def __init__(self, agent: object = None, *, raises: BaseException | None = None) -> None:
        self._agent = agent
        self._raises = raises
        self.asked: list[str] = []

    async def get_agent(self, agent_id: str):
        self.asked.append(agent_id)
        if self._raises is not None:
            raise self._raises
        return self._agent


class FakeRunner:
    def __init__(self, resource_mgr=None) -> None:
        if resource_mgr is not None:
            self.resource_mgr = resource_mgr

    @staticmethod
    async def run_agent_streaming(*args, **kwargs):  # 执行入口，本组判据不走
        raise AssertionError("本组判据不该触发执行")


def _handler(runner):
    from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler

    return AgentCoreHandler(agent_id="agent-1", runner=runner)


async def test_handler_resolves_the_target_instance_by_agent_id():
    """框架适配件按 agent 标识解析出可接收 skill 的实例（详设 §3.2 的可选能力协议）。

    **它是异步的**：本包按标识取实例的入口是协程，声明成同步会逼实现方在事件循环里
    阻塞等待。
    """
    from agent_runtime.ports.skill_hub import SkillTargetResolver

    target = FakeAgent()
    mgr = FakeResourceMgr(target)
    handler = _handler(FakeRunner(mgr))

    assert isinstance(handler, SkillTargetResolver)
    assert await handler.resolve_skill_target() is target
    assert mgr.asked == ["agent-1"]


async def test_handler_returns_none_when_the_runner_cannot_resolve():
    """执行后端给不出实例解析入口时返回空，**不抛出**。

    拿不到实例不是错误，是这个部署形态下没有移交对象；抛出会把「本次请求没有 skill」
    变成「本次请求失败」。
    """
    handler = _handler(FakeRunner())  # 没有资源管理器

    assert await handler.resolve_skill_target() is None


async def test_handler_returns_none_when_resolution_raises():
    """解析过程抛出时同样返回空。"""
    handler = _handler(FakeRunner(FakeResourceMgr(raises=RuntimeError("后端不可用"))))

    assert await handler.resolve_skill_target() is None


async def test_installer_does_not_import_the_framework_package(tmp_path):
    """移交实现**不 import 框架包**——与本仓框架适配件其余部分一致。

    未安装该框架的部署不该因为导入失败而起不来；框架接触面全部走属性探测。
    """
    import agent_runtime.adapters.outbound.agentcore.skill_install as mod

    source = Path(mod.__file__).read_text(encoding="utf-8")
    assert "import openjiuwen" not in source
    assert "from openjiuwen" not in source


# ── 批次内一条失败不得连累其余 ──────────────────────────────────────


async def test_one_failing_entry_does_not_block_the_rest_of_the_batch(tmp_path):
    """批次里一条移交失败时，**其余条目照样逐条试过**。

    此前的实现在第一条抛出即中断整个循环，而协调器无论成败都记账
    （失败也算「该实例已处理」），于是**其余通过了完整性与结构校验的材料
    从未交给框架实例，也永不会再交**——且第二次起的请求静默通过，
    没有任何诊断说这个实例缺着材料。

    与权威 `FEAT-005` 的「通过校验的材料须交付给执行实例」相抵：
    一条材料的移交失败不构成其余材料不必交付的理由。

    失败条件（实测）：把逐条隔离改回「首条抛出即中断」，本条转红。
    """
    agent = FakeAgent()
    first = _entry(tmp_path / "a", "alpha")
    second = _entry(tmp_path / "b", "beta")
    third = _entry(tmp_path / "c", "gamma")

    # 让首条「收下了但一个也没注册」——判定表里的移交失败形态。
    original = agent.register_skill

    async def _drop_first(skill_path):
        if Path(str(skill_path)).name == "alpha":
            agent.received.append(skill_path)
            return
        await original(skill_path)

    agent.register_skill = _drop_first  # type: ignore[method-assign]

    with pytest.raises(SkillHubError):
        await AgentCoreSkillInstaller().install(agent, [first, second, third])

    # 首条失败，但后两条必须都交出去且真的生效。
    assert agent._util.skill_manager.count() == 2
    assert agent._util.skill_manager.has("beta")
    assert agent._util.skill_manager.has("gamma")


async def test_the_raised_error_names_how_many_entries_failed(tmp_path):
    """批次有多条失败时，抛出的诊断要说清**失败了几条**。

    只报第一条会让运维以为只坏了一个，而实际可能整批都没生效。
    """
    agent = FakeAgent()
    entries = [_entry(tmp_path / f"p{i}", f"skill-{i}") for i in range(3)]
    agent.silently_drop = True  # 三条全部「计数没涨」

    with pytest.raises(SkillHubError) as caught:
        await AgentCoreSkillInstaller().install(agent, entries)

    assert "3" in str(caught.value)
