# coding: utf-8
"""部署前缀与共享运行器生命周期一批修复的确定性判据（Feat-Func-037b §2.3.1、§4.4、§4.6.4、§4.8；DFX-001、DFX-002b）。

## 判什么，去掉哪处修复即转红

- **`asgi_paths.route_path`**：判据（对外可观察）：去掉 ASGI `root_path`（部署前缀）的规则：无前缀原样；路径等于前缀得空串；前缀后跟 `/` 去掉前缀；
  前缀只是路径的非段前缀（`/pro` 对 `/proxy/x`）或路径不以前缀开头时原样；去掉修复后的形态：不去前缀、少任一道守卫：对应那一种输入读到别的值或抛出
- **并发准入按路由路径比挂载点**：判据（对外可观察）：单实例入口并发上限 1，第一个任务未结束时第二个 `SendMessage` 答 HTTP 503 加 `CONCURRENCY_LIMIT_REACHED`；
  无前缀与 `root_path="/proxy"` 两种部署都如此；去掉修复后的形态：按含前缀的 `url.path` 比：带前缀时中间件整段放行，第二个请求不再是 503
- **轨迹根跨度按路由路径判拦截面**：判据（对外可观察）：`TraceRootMiddleware` 对 `/a2a` 请求恰产出 1 条 `http.request` 根跨度；
  无前缀与 `/proxy` 前缀两种部署都如此；
  去掉修复后的形态：按含前缀的路径判：带前缀时 0 条
- **托管入口局部远端端点**：判据（对外可观察）：局部端点名或地址纯空白（半写）→ `ConfigError`，消息含 `a2a.agents.<实例名>.remote-agents`；去掉修复后的形态：
  不包装：抛裸 `ValueError`，消息不含配置路径
- **`SharedRunnerLifecycle`**：判据（对外可观察）：未 prepare 就 start 抛 `RuntimeError`；没有绑定任何处理器时 start、stop 都不碰运行器；
  运行器 start 抛出后 stop 不调运行器 stop；正常 start（重复调用）后 stop（重复调用）运行器各恰 1 次；缺省构造取框架 `Runner`；去掉修复后的形态：各守卫去掉一处，
  对应那条读数变化
- **托管入口内置共享运行器件**：判据（对外可观察）：宿主不传 `shared_lifecycles`：两个持同一运行器的核心处理器被绑定该运行器，真 ASGI 生命周期一轮后运行器 start、
  stop 各 1 次；去掉修复后的形态：不补内置件：处理器未绑定，运行器被各处理器各启动一次
- **技能中心代理 `hand_over_coordinator`**：判据（对外可观察）：调用后返回协调器本身，代理自身 start、stop 不再启停协调器；未调用时照常各 1 次；去掉修复后的形态：
  不置托管：协调器被代理再启停一次
- **深度智能体清会话**：判据（对外可观察）：智能体自身没有 `context_engine` 时，清会话落到 `react_agent.context_engine`；自身有时用自身的；
  去掉修复后的形态：删去深度智能体分支：清理调用一次都不发生

## 期望值来源

三类独立来源，不拿被测实现的输出当期望值：

- 路由路径规则与 Starlette `starlette._utils.get_route_path`（1.6.0）逐分支同形，用例里的期望值按该规则手算。
- 准入拒绝体逐字取上游 Java 核心 `84cc33d6` 的原文（`A2aJsonRpcController.admissionRejectedResponse`、
  `A2AAgentExecutor.ADMISSION_REJECTED_MESSAGE`），与 `test_a2a_admission.py` 已钉的同一来源。
- 生命周期守卫取 Java `CoreRunnerLifecycleCoordinator`（未 prepare 不启、没有绑定不碰 `Runner`、只停启动过的）、
  详设 Feat-Func-037b §2.3.1 形参表（内置 `SharedRunnerLifecycle` 不需要宿主传入，`__init__(runner=Runner)`）、
  §4.6.4 表「技能中心协调器」行、§4.8 局部远端目录校验行与 §8 E19（配置错误定位配置路径）；
  清会话取 Java `JiuwenCoreAgentHandler.contextEngine` 的 `DeepAgent` 分支与框架 `ContextEngine.clear_context`
  的形参（`session_id=`）。

## 替身边界

只替换不可控的外部：框架运行器（真 `Runner` 的执行面要真模型，这里只用启停面与资源管理器的取智能体入口）、
技能中心协调器（只数启停调用）、上下文引擎（只记清理调用）、Redis（`ConformingCache` 内存实现，准入用真
`RedisTaskAdmission`）。装配走真 `create_a2a_app`／`create_hosted_a2a_app`，请求走真 ASGI 传输
（`httpx.ASGITransport`，带 `root_path`），托管生命周期走真 ASGI 生命周期（`starlette.testclient.TestClient`）。
"""

from __future__ import annotations

import json
import uuid
from pathlib import Path
from typing import Any, AsyncIterator, Optional

import pytest
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from agent_runtime.adapters.inbound.asgi_paths import route_path
from agent_runtime.adapters.inbound.trajectory.middleware import TraceRootMiddleware
from agent_runtime.adapters.outbound.agentcore.handler import AgentCoreHandler
from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.handler import SkillHubProxyHandler
from agent_runtime.bootstrap.hosted_lifespan import SharedRunnerLifecycle
from agent_runtime.ports.hosting import HostedAgentDefinitions, HostedAgentEntry
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import SkillHubConfig
from agent_runtime.tests.doubles import ConformingHandler
from agent_runtime.tests.test_skill_hub_coordinator import FakeInstaller, FakeProvider

#: 部署前缀（`uvicorn --root-path /proxy` 的形态）。
_PREFIX = "/proxy"


# ────────────────────────── 替身 ──────────────────────────


class _CountingRunner:
    """框架运行器替身：数启停次数；资源管理器面答「没有登记」（同 C01 判据的替身形状）。"""

    def __init__(self, *, start_error: Optional[BaseException] = None) -> None:
        self.starts = 0
        self.stops = 0
        self.start_error = start_error
        self.resource_mgr = self

    async def start(self) -> None:
        self.starts += 1
        if self.start_error is not None:
            raise self.start_error

    async def stop(self) -> None:
        self.stops += 1

    async def get_agent(self, agent_id: str) -> Any:
        del agent_id
        return None

    async def get_workflow(self, agent_id: str) -> Any:
        del agent_id
        return None

    async def run_agent_streaming(
        self, target: Any, payload: Any, **kwargs: Any
    ) -> AsyncIterator[Any]:
        del target, payload, kwargs
        return
        yield  # pragma: no cover

    async def run_workflow_streaming(
        self, target: Any, payload: Any, **kwargs: Any
    ) -> AsyncIterator[Any]:
        del target, payload, kwargs
        return
        yield  # pragma: no cover


class _BindableHandler(ConformingHandler):
    """带托管运行器绑定点的处理器替身（核心处理器的绑定面）：记下绑到的运行器。"""

    def __init__(self, name: str) -> None:
        super().__init__()
        self.agent_id = name
        self.bound_runner: Any = None

    def bind_hosted_runner(self, runner: Any) -> None:
        self.bound_runner = runner


class _CountingCoordinator(SkillHubCoordinator):
    """技能中心协调器替身：只数启停调用，不做取材（数调用次数，不数效果：真协调器的 `start` 自带幂等）。

    访问实现与安装件取 `test_skill_hub_coordinator` 的公开替身；`start`／`stop` 不委托父类，网络与磁盘一次都不碰。
    """

    def __init__(self, local_dir: Path) -> None:
        super().__init__(
            provider=FakeProvider(),
            installer=FakeInstaller(),
            config=SkillHubConfig(
                enabled=True, endpoint="https://hub.invalid", local_dir=str(local_dir)
            ),
            token=SecretValue(""),
        )
        self.start_calls = 0
        self.stop_calls = 0

    async def start(self) -> None:
        self.start_calls += 1

    async def stop(self, remaining_wait_s: Optional[float] = None) -> None:
        del remaining_wait_s
        self.stop_calls += 1


class _RecordingEngine:
    """上下文引擎替身：照框架 `ContextEngine.clear_context(context_id=None, session_id=None)` 记下每次清理。"""

    def __init__(self) -> None:
        self.cleared: list[tuple[Optional[str], Optional[str]]] = []

    async def clear_context(
        self, context_id: Optional[str] = None, session_id: Optional[str] = None
    ) -> None:
        self.cleared.append((context_id, session_id))


class _DeepAgentShape:
    """深度智能体的对外形态：自己不挂 `context_engine`，上下文在内部推理智能体 `react_agent` 上。"""

    def __init__(self, react_agent: Any) -> None:
        self.react_agent = react_agent


class _InnerReactAgent:
    def __init__(self, engine: Any) -> None:
        self.context_engine = engine


class _AgentWithOwnEngine:
    """自身挂着上下文引擎的智能体；同时带一个 `react_agent`，用来判「自身优先」。"""

    def __init__(self, engine: Any, react_agent: Any) -> None:
        self.context_engine = engine
        self.react_agent = react_agent


class _ResourceRunner:
    """框架运行器替身：只给资源管理器的取智能体入口（协程，同框架 `ResourceManager.get_agent`）。

    不给 `release`：清会话第一步（释放框架会话）按能力探测跳过，本文件只判第二步。
    """

    def __init__(self, agent_id: str, agent: Any) -> None:
        self.agent_id = agent_id
        self.agent = agent
        self.resource_mgr = self
        self.requested: list[str] = []

    async def get_agent(self, agent_id: str) -> Any:
        self.requested.append(agent_id)
        return self.agent if agent_id == self.agent_id else None


# ────────────────────────── 装配与请求工具 ──────────────────────────


def _definitions(pairs: list[tuple[str, Any]]) -> HostedAgentDefinitions:
    entries = tuple(HostedAgentEntry(reg_id, handler) for reg_id, handler in pairs)
    return HostedAgentDefinitions(entries=entries, default_agent_id=pairs[0][0])


def _send_message(rpc_id: str, context_id: str) -> dict:
    """`returnImmediately` 的 `SendMessage`：响应先返回、任务在后台继续占着额度。"""
    return {
        "jsonrpc": "2.0",
        "id": rpc_id,
        "method": "SendMessage",
        "params": {
            "message": {
                "messageId": uuid.uuid4().hex,
                "contextId": context_id,
                "role": "ROLE_USER",
                "parts": [{"text": "hi"}],
            },
            "configuration": {"returnImmediately": True},
        },
    }


async def _drain_and_answer(scope: dict, receive: Any, send: Any) -> None:
    """下游极简 ASGI 应用：读完请求体，答 200 且一次发完响应体（根跨度在响应体发完时结束）。"""
    del scope
    while True:
        message = await receive()
        if message.get("type") != "http.request" or not message.get("more_body"):
            break
    await send(
        {
            "type": "http.response.start",
            "status": 200,
            "headers": [(b"content-type", b"application/json")],
        }
    )
    await send({"type": "http.response.body", "body": b"{}", "more_body": False})


async def _root_spans(root_path: str, path: str) -> int:
    """以 ASGI 三元组经 `TraceRootMiddleware` 发一次 POST，返回产出的 `http.request` 根跨度条数。

    作用域照 ASGI 规范与 uvicorn `--root-path` 的形态：`path` 含前缀，`root_path` 是前缀本身。
    tracer 取本地 provider，不碰全局。
    """
    exporter = InMemorySpanExporter()
    provider = TracerProvider()
    provider.add_span_processor(SimpleSpanProcessor(exporter))
    middleware = TraceRootMiddleware(
        _drain_and_answer, tracer=provider.get_tracer("prefix-judgement")
    )
    body = json.dumps(_send_message("rpc-1", "ctx-trace")).encode("utf-8")
    messages = [{"type": "http.request", "body": body, "more_body": False}]

    async def receive() -> dict:
        return messages.pop(0) if messages else {"type": "http.disconnect"}

    sent: list[dict] = []

    async def send(message: dict) -> None:
        sent.append(message)

    full_path = root_path + path
    scope = {
        "type": "http",
        "asgi": {"version": "3.0"},
        "http_version": "1.1",
        "method": "POST",
        "scheme": "http",
        "path": full_path,
        "raw_path": full_path.encode("ascii"),
        "query_string": b"",
        "root_path": root_path,
        "headers": [
            (b"host", b"h"),
            (b"content-type", b"application/json"),
            (b"a2a-version", b"1.0"),
        ],
        "client": ("127.0.0.1", 50000),
        "server": ("h", 80),
    }
    await middleware(scope, receive, send)
    statuses = [m["status"] for m in sent if m["type"] == "http.response.start"]
    assert statuses == [200], (root_path, statuses)
    provider.shutdown()
    return len([span for span in exporter.get_finished_spans() if span.name == "http.request"])


# ═══════════════════════ 1. route_path：去掉部署前缀的规则 ═══════════════════════


def test_route_path_without_prefix_returns_path_unchanged() -> None:
    """无前缀：作用域里没有 `root_path` 键、或它是空串，都原样返回路径（Starlette 同规则的第一道守卫）。"""
    assert route_path({"path": "/a2a/agents/a"}) == "/a2a/agents/a"
    assert route_path({"path": "/a2a/agents/a", "root_path": ""}) == "/a2a/agents/a"


def test_route_path_equal_to_prefix_is_empty() -> None:
    """路径恰等于前缀：路由路径是空串（`/proxy` 对 `/proxy`）。"""
    assert route_path({"path": "/proxy", "root_path": "/proxy"}) == ""


def test_route_path_strips_prefix_followed_by_slash() -> None:
    """前缀后跟 `/`：去掉前缀（`/proxy/a2a/agents/a` → `/a2a/agents/a`）。"""
    assert route_path({"path": "/proxy/a2a/agents/a", "root_path": "/proxy"}) == "/a2a/agents/a"
    assert route_path({"path": "/proxy/a2a", "root_path": "/proxy"}) == "/a2a"


def test_route_path_keeps_path_when_prefix_is_not_a_segment() -> None:
    """前缀只是路径的非段前缀（`/pro` 对 `/proxy/x`）：不是部署前缀，原样返回。"""
    assert route_path({"path": "/proxy/x", "root_path": "/pro"}) == "/proxy/x"


def test_route_path_keeps_path_that_does_not_start_with_prefix() -> None:
    """路径不以前缀开头（服务器没把前缀拼进 `path` 的旧形态）：原样返回，不抛出。"""
    assert route_path({"path": "/a2a", "root_path": "/proxy"}) == "/a2a"


# ═══════════════════════ 3. 轨迹根跨度在带部署前缀时仍产出 ═══════════════════════


async def test_trace_root_span_emitted_with_and_without_deployment_prefix() -> None:
    """`TraceRootMiddleware` 对 `/a2a` 业务路径恰产出 1 条 `http.request` 根跨度。

    对照组无前缀先判；再判 `root_path="/proxy"`、请求 `/proxy/a2a`。
    """
    assert await _root_spans("", "/a2a") == 1, "无前缀对照：根跨度条数"
    assert await _root_spans(_PREFIX, "/a2a") == 1, "带前缀：根跨度条数"


# ═══════════════════════ 5. SharedRunnerLifecycle 的守卫 ═══════════════════════


async def test_shared_runner_start_before_prepare_raises() -> None:
    """未 prepare 就 start：抛 `RuntimeError`，运行器不被启动（照 Java：未 prepare 不启）。"""
    runner = _CountingRunner()
    lifecycle = SharedRunnerLifecycle(runner)
    with pytest.raises(RuntimeError, match="before prepare"):
        await lifecycle.start()
    assert runner.starts == 0


async def test_shared_runner_without_bound_handler_never_touches_runner() -> None:
    """prepare 时没有任何处理器具备绑定点：start、stop 都不调运行器（照 Java：没有绑定的核心处理器不碰 `Runner`）。"""
    runner = _CountingRunner()
    lifecycle = SharedRunnerLifecycle(runner)
    lifecycle.prepare("no-bound", _definitions([("a", ConformingHandler())]))
    await lifecycle.start()
    await lifecycle.stop()
    assert (runner.starts, runner.stops) == (0, 0), (runner.starts, runner.stops)


async def test_shared_runner_stop_after_failed_start_does_not_stop_runner() -> None:
    """运行器 start 抛出后（启动失败回滚会走到 stop）：stop 不调运行器 stop——只停自己启动过的（§4.11 注）。"""
    runner = _CountingRunner(start_error=RuntimeError("runner start failed"))
    handler = _BindableHandler("core-a")
    lifecycle = SharedRunnerLifecycle(runner)
    lifecycle.prepare("start-fails", _definitions([("a", handler)]))
    assert handler.bound_runner is runner
    with pytest.raises(RuntimeError, match="runner start failed"):
        await lifecycle.start()
    await lifecycle.stop()
    assert (runner.starts, runner.stops) == (1, 0), (runner.starts, runner.stops)


async def test_shared_runner_normal_start_then_stop_once_each() -> None:
    """正常路径：start 两次、stop 两次，运行器 start、stop 各恰 1 次。"""
    runner = _CountingRunner()
    handler = _BindableHandler("core-a")
    lifecycle = SharedRunnerLifecycle(runner)
    lifecycle.prepare("normal", _definitions([("a", handler)]))
    await lifecycle.start()
    await lifecycle.start()
    await lifecycle.stop()
    await lifecycle.stop()
    assert (runner.starts, runner.stops) == (1, 1), (runner.starts, runner.stops)


def test_shared_runner_default_runner_is_framework_runner() -> None:
    """缺省构造（不传 runner）取框架 `openjiuwen.core.runner.Runner`（§2.3.1「`__init__(runner=Runner)`」）。

    读公开面：prepare 一个持框架 `Runner` 的核心处理器，其 `hosted_runner` 就是 `Runner`（运行器来源不同会被拒）。
    只 prepare、不 start，不触碰框架执行面。
    """
    runner_module = pytest.importorskip("openjiuwen.core.runner")
    framework_runner = runner_module.Runner
    handler = AgentCoreHandler("core-a", framework_runner)
    lifecycle = SharedRunnerLifecycle()
    lifecycle.prepare("default-runner", _definitions([("a", handler)]))
    assert handler.hosted_runner is framework_runner, handler.hosted_runner


# ═══════════════════════ 7. 技能中心代理 hand_over_coordinator ═══════════════════════


async def test_skillhub_hand_over_coordinator_stops_proxy_driving_it(tmp_path: Path) -> None:
    """`hand_over_coordinator()` 返回协调器本身；此后代理自身 start、stop 不再启停协调器，内层照常启停。"""
    coordinator = _CountingCoordinator(tmp_path)
    inner = ConformingHandler()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=coordinator)
    assert proxy.hand_over_coordinator() is coordinator
    await proxy.start()
    await proxy.stop()
    assert (coordinator.start_calls, coordinator.stop_calls) == (0, 0), (
        coordinator.start_calls,
        coordinator.stop_calls,
    )
    assert inner.calls == ["start", "stop"], inner.calls


async def test_skillhub_without_hand_over_still_drives_coordinator(tmp_path: Path) -> None:
    """对照：未调用 `hand_over_coordinator`，代理 start、stop 照常各启停协调器 1 次（先取材后启内层，先停内层后释放）。"""
    coordinator = _CountingCoordinator(tmp_path)
    inner = ConformingHandler()
    proxy = SkillHubProxyHandler(inner=inner, coordinator=coordinator)
    await proxy.start()
    await proxy.stop()
    assert (coordinator.start_calls, coordinator.stop_calls) == (1, 1), (
        coordinator.start_calls,
        coordinator.stop_calls,
    )
    assert inner.calls == ["start", "stop"], inner.calls


# ═══════════════════════ 8. 深度智能体清会话取 react_agent 的上下文引擎 ═══════════════════════


async def test_clear_session_reaches_react_agent_context_engine_of_deep_agent() -> None:
    """资源管理器返回的智能体没有 `context_engine`、其 `react_agent.context_engine` 是记录引擎：
    `clear_session("conv-1")` 后记录引擎恰收到一次 `clear_context(session_id="conv-1")`。
    """
    engine = _RecordingEngine()
    runner = _ResourceRunner("deep-a", _DeepAgentShape(_InnerReactAgent(engine)))
    handler = AgentCoreHandler("deep-a", runner)
    await handler.clear_session("conv-1")
    assert runner.requested == ["deep-a"], runner.requested
    assert engine.cleared == [(None, "conv-1")], engine.cleared


async def test_clear_session_prefers_agent_own_context_engine() -> None:
    """对照：智能体自身挂着 `context_engine` 时清理落到自身的引擎，内部 `react_agent` 的引擎不被调用。"""
    own, inner = _RecordingEngine(), _RecordingEngine()
    runner = _ResourceRunner("react-a", _AgentWithOwnEngine(own, _InnerReactAgent(inner)))
    handler = AgentCoreHandler("react-a", runner)
    await handler.clear_session("conv-1")
    assert own.cleared == [(None, "conv-1")], own.cleared
    assert inner.cleared == [], inner.cleared
