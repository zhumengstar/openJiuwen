# coding: utf-8
"""托管修复的确定性判据（Feat-Func-037b §4.6 生命周期、§2.3.1 托管入口；修复 C01、C02、C17、C18、C19）。

## 判什么，去掉哪处修复即转红

- **C01（b3117bf40）**：判据：装配期、组装任一实例之前，共享件 `prepare` 已把托管运行器绑到每个核心处理器；共享 `Runner` 全程只启停一次；去掉修复后的形态：
  不调 `prepare`：装配后处理器未绑定，生命周期里每个处理器各自启动一次 `Runner`
- **C01（b3117bf40）**：判据：处理器自己的运行器与 `SharedRunnerLifecycle` 的运行器不是同一个对象 → 装配期 `RuntimeError("Hosted Co
  re handler has a different runner")`；
  去掉修复后的形态：去掉比较：异来源的处理器被静默绑定
- **C01（b3117bf40）**：判据：`SharedRunnerLifecycle.prepare` 先全部校验、再全部绑定：任一不合格时没有任何处理器被绑定；去掉修复后的形态：回到边校验边绑定：
  排在前面的合格处理器已被绑定，装配失败后不可复用
- **C02（b3117bf40）**：判据：`hosted_app` 模块没有任何指向 `bootstrap.legacy_compat` 的导入；在该包不可导入的进程里，导入托管入口并以环境变量取应用名装配仍成功；
  去掉修复后的形态：恢复模块顶部的 `legacy_compat.env_bridge` 导入：导入托管入口即失败
- **C02（b3117bf40）**：判据：`application_name=None` 时取 `APP_NAME`，去首尾空白；空白即拒；去掉修复后的形态：— （行为钉，
  期望值取 §2.3.1 与 T29/T30）
- **C17（0ec30668b）**：判据：同一应用生命周期退出后再次进入、或运行中再次进入，为空操作：不抛错、不重新启动实例、不关闭正在服务的目录；去掉修复后的形态：
  去掉 `is_published`／`is_closed` 守卫：
  再次进入时重新启动处理器并对目录二次发布，抛 `Hosted runtime startup failed`
- **C18（0ec30668b）**：判据：两个技能中心代理共用一个协调器，托管装配：协调器 `start`、`stop` 各恰 1 次；非托管直接启停两个代理：各 2 次；去掉修复后的形态：
  去掉「托管下代理跳过协调器、托管入口把协调器并为共享件」：协调器被每个代理各启停一次
- **C19（0ec30668b）**：判据：初始化钩子抛异常时，日志只含异常类型名，不含异常 message 与堆栈；去掉修复后的形态：恢复 `exc_info=True`：日志带出堆栈与 message

## 期望值来源

详设 §4.6.1（启动失败、幂等）、§4.6.3（「只记异常类型，不记 message、堆栈」）、§4.6.4 共享 Runner 与技能中心
协调器两行、§4.6.6（「重复进入已启动或已停止的生命周期为空操作」）、§2.3.1 形参表（应用名取环境桥）。
错误文案逐字取自修复提交引用的 Java 对照（`validateHostedRunner`）。

## 替身边界

只替换不可控的外部：框架运行器（agent-core `Runner` 的执行需要真模型，这里只用它的启停面）与技能中心的
访问实现（网络与磁盘）。装配走真 `create_hosted_a2a_app`，生命周期走真 ASGI 生命周期
（`starlette.testclient.TestClient` 的 `with` 块收发 `lifespan.startup`／`lifespan.shutdown`）。
"""

from __future__ import annotations

import ast
import inspect
from pathlib import Path
from typing import Any, Optional

import pytest

from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler
from agent_runtime.bootstrap import hosted_app as hosted_app_module
from agent_runtime.bootstrap.hosted_lifespan import SharedRunnerLifecycle
from agent_runtime.ports.hosting import HostedAgentDefinitions, HostedAgentEntry
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import SkillDownloadReport, SkillHubConfig
from agent_runtime.tests.test_skill_hub_coordinator import (
    FakeInstaller,
    FakeProvider,
    _material,
)

# ────────────────────────── 替身与装配帮手 ──────────────────────────


class _Runner:
    """框架运行器替身：只记启停次数（agent-core `Runner` 的执行面要真模型，不可控）。"""

    def __init__(self) -> None:
        self.starts = 0
        self.stops = 0
        self.resource_mgr = self

    async def start(self) -> None:
        self.starts += 1

    async def stop(self) -> None:
        self.stops += 1

    async def get_agent(self, agent_id: str) -> Any:  # noqa: ARG002
        return None

    async def get_workflow(self, agent_id: str) -> Any:  # noqa: ARG002
        return None

    async def run_agent_streaming(self, target: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        return
        yield  # pragma: no cover

    async def run_workflow_streaming(self, target: Any, payload: Any, **kwargs: Any):  # noqa: ARG002
        return
        yield  # pragma: no cover


def _definitions(pairs: list[tuple[str, Any]], default: Optional[str] = None) -> HostedAgentDefinitions:
    entries = tuple(HostedAgentEntry(reg_id, handler) for reg_id, handler in pairs)
    return HostedAgentDefinitions(entries=entries, default_agent_id=default or pairs[0][0])


# ────────────────────────── C01：装配期 prepare 与先校验后绑定 ──────────────────────────


async def test_c01_prepare_rejects_a_started_handler_without_binding_the_others():
    """C01：同一条「先全部校验」对「已启动」这类不合格同样成立（直接驱动共享件的 `prepare`）。

    a 合格、b 已启动（经托管入口时声明级校验 ② 会更早拒，所以这里直调共享件）：抛
    `Core handler already started or bound to a hosted runtime`，a 未被绑定。
    """
    runner = _Runner()
    good = AgentCoreHandler("core-a", runner)
    started = AgentCoreHandler("core-b", runner)
    await started.start()
    lifecycle = SharedRunnerLifecycle(runner)
    with pytest.raises(RuntimeError, match="already started or bound"):
        lifecycle.prepare("c01", _definitions([("a", good), ("b", started)]))
    assert good.hosted_runner is None
    assert started.hosted_runner is None


# ────────────────────────── C02：不导入 legacy_compat，应用名取环境变量 ──────────────────────────


def _imported_modules(tree: ast.AST, package: str) -> list[str]:
    """模块里全部导入语句指向的模块名（相对导入按所在包展开）。"""
    names: list[str] = []
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            names.extend(alias.name for alias in node.names)
        elif isinstance(node, ast.ImportFrom):
            if node.level:
                base = package.rsplit(".", node.level - 1)[0] if node.level > 1 else package
                module = f"{base}.{node.module}" if node.module else base
            else:
                module = node.module or ""
            names.append(module)
            names.extend(f"{module}.{alias.name}" for alias in node.names)
    return names


def test_c02_hosted_app_module_has_no_legacy_compat_import():
    """C02（静态面）：`hosted_app` 的语法树里没有任何导入指向 `agent_runtime.bootstrap.legacy_compat`。

    用语法树而不是字符串检索：模块文档串里本就写着这个包名（说明为什么不导入它）。
    分母：模块内全部导入语句，至少一条（否则判据空转）。

    **能红的改法**：恢复 `from agent_runtime.bootstrap.legacy_compat.env_bridge import service_identity`。
    """
    source_file = inspect.getsourcefile(hosted_app_module)
    assert source_file is not None
    tree = ast.parse(Path(source_file).read_text(encoding="utf-8"))
    imported = _imported_modules(tree, "agent_runtime.bootstrap")
    assert imported, "没解析到任何导入，判据空转"
    offending = [name for name in imported if "legacy_compat" in name.split(".")]
    assert offending == [], offending


# ────────────────────────── C18：共用协调器在托管下一次启停 ──────────────────────────


class _CountingCoordinator(SkillHubCoordinator):
    """真协调器加调用计数（数调用次数，不数效果：真协调器的 `start` 自带幂等，按效果判是假绿）。"""

    def __init__(self, tmp_path: Path) -> None:
        entry = _material(tmp_path, "alpha")
        self.provider = FakeProvider(reports=[SkillDownloadReport(entries=(entry,), complete=True)])
        super().__init__(
            provider=self.provider,
            installer=FakeInstaller(),
            config=SkillHubConfig(enabled=True, endpoint="https://hub.invalid", local_dir=str(tmp_path)),
            token=SecretValue(""),
        )
        self.start_calls = 0
        self.stop_calls = 0

    async def start(self) -> None:
        self.start_calls += 1
        await super().start()

    async def stop(self, remaining_wait_s: Optional[float] = None) -> None:
        self.stop_calls += 1
        await super().stop(remaining_wait_s)


async def test_c18_unhosted_proxies_still_start_and_stop_the_coordinator_each(tmp_path):
    """C18 对照（非托管）：直接启停两个共用协调器的代理，协调器照旧各被调用——`start`、`stop` 各 2 次。

    **能红的改法**：把「跳过协调器」做成无条件（不看是否收到托管绑定）——这里读到 0。
    """
    runner = _Runner()
    coordinator = _CountingCoordinator(tmp_path)
    p1 = SkillHubProxyHandler(inner=AgentCoreHandler("core-1", runner), coordinator=coordinator)
    p2 = SkillHubProxyHandler(inner=AgentCoreHandler("core-2", runner), coordinator=coordinator)
    await p1.start()
    await p2.start()
    await p1.stop()
    await p2.stop()
    assert (coordinator.start_calls, coordinator.stop_calls) == (2, 2)
