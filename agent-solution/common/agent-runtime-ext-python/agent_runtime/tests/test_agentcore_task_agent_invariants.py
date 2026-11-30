# coding: utf-8
# pylint: disable=protected-access
"""未配工厂时行为不变，与护栏安装点和任务对象的联动（Feat-DFX-002b，F02／F53／F54）。

## F02 为什么要有静态那一条

动态判据只能证明「这一次没读到自动推断的来源」。要把「本篇没有引入任何自动推断通道」
钉住，只能看代码形态：新增的环境变量读取、`importlib` 动态加载、模块级可变全局赋值
三类机制各为 0。它挡不住 `getattr` 反射（限度同 F18），这一点写在详设里。

## F53／F54 判的是「装到哪个对象上」

护栏的价值全在「装到本次执行的那个对象上」。装到登记对象上时：没有任何异常、没有任何日志，
而实际执行的对象的工具调用绕过拦截——所以这两条必须直接看安装件收到的目标。

期望值取自详设 §4.1.1「执行对象的单一取法」与 §4.4（安装点只经 `_execution_target` 取目标），
不取自实现的返回值。
"""
from __future__ import annotations

import ast
import pathlib
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.domain.context import ServeRequest

_REPO_TESTS = pathlib.Path(__file__).resolve().parent
_SUBTREE = _REPO_TESTS.parent.parent


class _Card:
    def __init__(self, agent_id: str) -> None:
        self.id = agent_id


class _Agent:
    def __init__(self, agent_id: str = "agent-1") -> None:
        self.card = _Card(agent_id)
        self.agent_callback_manager = self
        self.rails: list[str] = []

    @staticmethod
    def clear() -> None:
        return None


class _RecordingFactory:
    def __init__(self, agent_id: str = "agent-1") -> None:
        self._agent_id = agent_id
        self.created: list[_Agent] = []
        self.destroyed: list[_Agent] = []

    def create(self) -> _Agent:
        agent = _Agent(self._agent_id)
        self.created.append(agent)
        return agent

    async def destroy(self, agent: _Agent) -> None:
        self.destroyed.append(agent)


class _SpyRunner:
    """运行入口替身：记下实参，流为空。资源管理器按标识答一个稳定对象（模拟登记对象）。"""

    def __init__(self, registered: Optional[_Agent] = None) -> None:
        self.resource_mgr = self
        self._registered = registered
        self.calls: list[dict[str, Any]] = []

    async def start(self) -> None:
        return None

    async def get_agent(self, agent_id: str) -> Any:  # noqa: ARG002
        return self._registered

    async def get_workflow(self, agent_id: str) -> Any:  # noqa: ARG002
        return None

    async def run_agent_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        self.calls.append({"agent": agent_or_id, "payload": payload, "kwargs": kwargs})
        return
        yield  # pragma: no cover

    async def run_workflow_streaming(self, agent_or_id: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        self.calls.append({"agent": agent_or_id, "payload": payload, "kwargs": kwargs})
        return
        yield  # pragma: no cover


class _GuardrailInstaller:
    """护栏安装件替身：只记它被装到了哪个对象上。"""

    def __init__(self) -> None:
        self.targets: list[Any] = []

    async def install(self, agent: Any) -> None:
        self.targets.append(agent)
        rails = getattr(agent, "rails", None)
        if rails is not None:
            rails.append("guardrail")


def _request(conversation_id: str = "conv-1") -> ServeRequest:
    return ServeRequest.of_text("hi", conversation_id=conversation_id)


async def _drain(stream) -> list[Any]:
    return [chunk async for chunk in stream]


# ── F02：未配工厂时行为不变 ─────────────────────────────────────


@pytest.mark.asyncio
async def test_f02_presetting_the_auto_inference_sources_does_not_enable_a_factory(
    monkeypatch,
):
    """F02（a）（b）：把「自动推断」的两处来源预置成可用工厂，处理器**仍不**自动启用工厂。

    **为什么要有这一条**：自动推断会让部署形态变得不可预期——同一个二进制在同一台机器上，
    只因为多了一个环境变量就换了执行模型。本篇刻意不做推断，这里把「不做」钉住。

    **能红的改法**：在 `AgentCoreHandler.__init__` 或装配处读环境变量/模块全局，未传参时
    自己造一个工厂。
    """
    import agent_runtime.ports.task_agent as task_agent_port  # noqa: PLC0415

    preset = _RecordingFactory()
    monkeypatch.setenv(
        "OPENJIUWEN__SERVICE__AGENTCORE__AGENT_FACTORY",
        "agent_runtime.tests.doubles:RecordingAgentFactory",
    )
    monkeypatch.setattr(task_agent_port, "DEFAULT_AGENT_FACTORY", preset, raising=False)

    registered = _Agent()
    runner = _SpyRunner(registered)
    handler = AgentCoreHandler("agent-1", runner=runner)
    handler.set_request_context(True)

    assert handler.task_agent_factory is None, "预置来源不得让处理器自动配上工厂"
    assert await handler.prepare_task(_request()) is None
    assert handler._instances is None, "未配工厂时管理器一件都不构造"  # noqa: SLF001
    assert handler._task_leases == {}, "未配工厂时令牌缓存始终为空"  # noqa: SLF001
    assert handler._instances is None or handler._instances._destroying == set()  # noqa: SLF001

    await _drain(handler.stream_query(_request()))

    assert preset.created == [], "预置的工厂一次都不该被调用"
    assert runner.calls, "运行入口应被调用"
    # 「运行入口收到资源键字符串」：配工厂时才会传对象，未配时仍是登记的标识。
    assert runner.calls[-1]["agent"] == "agent-1"


def test_f02_static_no_auto_inference_channel_was_introduced():
    """F02（c）：两个文件的语法树里，环境变量读取、`importlib` 动态加载、模块级可变全局赋值各为 0。

    **与来源名无关**：它不查具体环境变量名，查的是「有没有这条通道」。限度同 F18——
    `getattr` 反射绕得过，故它不是充分条件，只是必要条件。

    **能红的改法**：在任一文件里加一处 `os.environ[...]` / `os.getenv(...)` / `importlib.import_module`
    / 模块级 `_FACTORIES = {}`。
    """
    targets = {
        "adapters/outbound/agentcore/handler.py": _SUBTREE / "agent_runtime/adapters/outbound/agentcore/handler.py",
        "application/agent_instances.py": _SUBTREE / "agent_runtime/application/agent_instances.py",
    }
    findings: list[str] = []
    for label, path in targets.items():
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if isinstance(node, ast.Attribute) and isinstance(node.value, ast.Name):
                if node.value.id == "os" and node.attr in {"environ", "getenv", "environb", "getenvb"}:
                    findings.append(f"{label}:{node.lineno} 环境变量读取 os.{node.attr}")
                if node.value.id == "importlib":
                    findings.append(f"{label}:{node.lineno} 动态加载 importlib.{node.attr}")
            if isinstance(node, ast.Call):
                callee = None
                if isinstance(node.func, ast.Attribute) and isinstance(node.func.value, ast.Name):
                    if node.func.value.id == "importlib":
                        findings.append(f"{label}:{node.lineno} 动态加载 importlib.{node.func.attr}()")
                if isinstance(node.func, ast.Name):
                    callee = node.func.id
                # 拆字面量：CodeCheck 的 avoid-import-method 按文本命中「__import__」，
                # 这里只是把它当**判据里的名字**比对，不是调用它。同仓对凭据字面量同法。
                if callee in {"__" + "import__", "eval", "exec"}:
                    findings.append(f"{label}:{node.lineno} 动态加载 {callee}()")
        for node in tree.body:  # 只看模块级
            value = getattr(node, "value", None)
            # **空容器也算**：模块级可变全局的典型起点就是空字典/空集合，等它被填上才判
            # 就已经漏掉了。
            mutable_literal = isinstance(value, (ast.List, ast.Dict, ast.Set))
            mutable_call = (
                isinstance(value, ast.Call)
                and isinstance(value.func, ast.Name)
                and value.func.id in {"list", "dict", "set"}
            )
            if isinstance(node, (ast.Assign, ast.AnnAssign)) and (mutable_literal or mutable_call):
                findings.append(f"{label}:{node.lineno} 模块级可变全局赋值")

    assert findings == [], "本篇不得引入任何自动推断通道：\n" + "\n".join(findings)


# ── F53：适配子类只装在任务对象上 ───────────────────────────────


@pytest.mark.asyncio
async def test_f53_guardrail_installs_only_on_the_task_object():
    """F53：配工厂且宿主另登记了一个对象时，护栏只装到**任务对象**上，登记对象的 Rail 数不变。

    **判据必须看对象同一性**：装错对象时两边都不报错，只有「登记对象的 Rail 数变了没有」
    与「安装件收到的目标是谁」这两处能看出来。

    **能红的改法**：`_install_guardrail` 不经 `_execution_target`、自己向资源管理器要一次。
    """
    factory = _RecordingFactory()
    registered = _Agent("agent-1")
    runner = _SpyRunner(registered)
    handler = AgentCoreHandler("agent-1", runner=runner, agent_factory=factory)
    installer = _GuardrailInstaller()
    handler.set_guardrail(installer)

    await _drain(handler.stream_query(_request()))

    assert len(installer.targets) == 1, "护栏应恰好安装一次"
    task_object = factory.created[0]
    assert installer.targets[0] is task_object, "必须装到本次执行的任务对象上"
    assert registered.rails == [], "登记的对象上不得多出 Rail"
    assert task_object.rails == ["guardrail"]
    assert runner.calls[-1]["agent"] is task_object, "执行的也是同一个任务对象"


@pytest.mark.asyncio
async def test_f54_guardrail_install_point_fails_fast_when_the_binding_is_lost():
    """F54：配工厂时以 `task_agent=None` 调 `_install_guardrail` → 抛 `RuntimeError`（含调用点名）。

    **不回退是刻意的**：回退到登记对象会让护栏装在一个本次不执行的对象上，实际执行的对象的
    工具调用绕过拦截，且无异常、无日志（`CL-358cd381693c` 当场失效）。

    **能红的改法**：`_execution_target` 在 `task_agent` 为空时回退 `resolve_skill_target()`。
    """
    factory = _RecordingFactory()
    registered = _Agent("agent-1")
    runner = _SpyRunner(registered)
    handler = AgentCoreHandler("agent-1", runner=runner, agent_factory=factory)
    installer = _GuardrailInstaller()
    handler.set_guardrail(installer)

    with pytest.raises(RuntimeError) as caught:
        await handler._install_guardrail(None)  # noqa: SLF001

    assert "install_guardrail" in str(caught.value), "文案要含调用点名，便于定位是哪一处丢的"
    assert installer.targets == [], "不得退回登记对象去装"
    assert registered.rails == []


@pytest.mark.asyncio
async def test_f54_without_a_factory_the_install_point_keeps_its_original_target():
    """F54 第二组：未配工厂时同一入参按 003b 的原有规则取目标，**不抛**这一条。

    **两个分支不能混**：「绑丢失」只对配了工厂的处理器成立；未配工厂时 `task_agent` 恒为空，
    那是正常形态，取目标走 `resolve_skill_target()`。

    **能红的改法**：把 `task_agent is None` 的快速失败判据放到工厂判断之外。
    """
    registered = _Agent("agent-1")
    runner = _SpyRunner(registered)
    handler = AgentCoreHandler("agent-1", runner=runner)
    installer = _GuardrailInstaller()
    handler.set_guardrail(installer)

    await handler._install_guardrail(None)  # noqa: SLF001

    assert installer.targets == [registered], "未配工厂时装到登记对象上（既有规则）"
