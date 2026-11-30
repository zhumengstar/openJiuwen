"""远端委派的三上限与取消传播开关从配置段到达装配根（Feat-Func-004b §6.2，G-03）。

段名对齐上游 `openjiuwen.service.a2a.remote-invocation.*`。此前三个上限只在装配根形参上，
环境桥读出的宿主意图（`MAX_CALL_DEPTH`／`MAX_CONCURRENT_SUB_AGENTS`）零消费方——
宿主把存量 `.env` 原样迁过来，这两项静默不生效。

判据从**配置文件**进、看**执行器上真正生效的取值**：
- 装配根收下配置段却不分发 → 「到达执行器」那条转红
- 环境桥的键名与配置段字段对不上 → 「存量变量落到真字段」那条转红
- 显式形参被配置盖掉 → 「显式传参优先」那条转红
"""
# pylint: disable=protected-access
from __future__ import annotations

import pathlib

import pytest

from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import RemoteInvocationConfig, RuntimeConfig
from agent_runtime.bootstrap.remote_wiring import build_remote_batch_runner
from agent_runtime.domain.result import QueryChunk
from agent_runtime.tests.doubles import RecordingTaskStore

_CONFIG = """
openjiuwen:
  service:
    a2a:
      remote_invocation:
        max_concurrency: 7
        max_queue_size: 11
        max_call_depth: 5
        cancel_on_failure: false
"""


class _Task:
    def __init__(self, task_id: str = "") -> None:
        self.id = task_id
        self.metadata: dict = {}


class _Coordinator:
    @staticmethod
    def call(  # noqa: ANN201
        agent_id, message, *, context_id="", metadata=None,  # noqa: ANN001
        session_context=None, on_remote_task_id=None, cancel_signal=None,  # noqa: ANN001
        event_rail=None, parts=(), task_id="",  # noqa: ANN001
    ):
        async def _gen():
            yield QueryChunk.of_event("answer", content="ok")

        return _gen()


def _loaded(tmp_path: pathlib.Path) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(_CONFIG, encoding="utf-8")
    return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    )


def _wire(remote_invocation=None, **explicit):  # noqa: ANN001, ANN003, ANN202
    return build_remote_batch_runner(
        _Coordinator(), task_store=RecordingTaskStore(),
        task_factory=lambda: _Task(),  # 执行器以零参调用工厂（参考宿主传 `Task`）
        remote_invocation=remote_invocation, **explicit,
    )


def test_the_section_binds_with_upstream_aligned_names(tmp_path) -> None:  # noqa: ANN001
    """配置段按上游属性路径绑定，四项都到配置根。"""
    section = _loaded(tmp_path).a2a.remote_invocation

    assert isinstance(section, RemoteInvocationConfig)
    assert (section.max_concurrency, section.max_queue_size, section.max_call_depth) == (7, 11, 5)
    assert section.cancel_on_failure is False


def test_the_limits_reach_the_executor_through_the_wiring_root(tmp_path) -> None:  # noqa: ANN001
    """三上限落到执行器上真正生效的字段，不是停在配置根。"""
    runner = _wire(remote_invocation=_loaded(tmp_path).a2a.remote_invocation)

    assert runner._budget == 7, runner._budget  # noqa: SLF001
    assert runner._queue_limit == 11, runner._queue_limit  # noqa: SLF001
    assert runner._max_call_depth == 5, runner._max_call_depth  # noqa: SLF001


def test_an_explicit_argument_still_wins_over_the_section(tmp_path) -> None:  # noqa: ANN001
    """宿主逐项传参的既有装配不因读配置而静默改变。"""
    runner = _wire(remote_invocation=_loaded(tmp_path).a2a.remote_invocation, max_call_depth=9)

    assert runner._max_call_depth == 9  # noqa: SLF001
    assert runner._budget == 7  # noqa: SLF001


def test_an_explicit_argument_equal_to_the_default_still_wins() -> None:
    """显式传入的值**恰好等于默认值**时，同样不被配置段推翻。

    上一条判据传的是 9（与默认值 3 不同），分辨不出「按有没有传判」与
    「按是不是默认值判」——后者在宿主显式写成默认值时会让配置段静默盖掉它。
    本条四项都显式传默认值，配置段四项都给不同的值（队列 0、排队超时 1 秒），
    执行器上必须仍是显式传入的那四个数。
    """
    section = RemoteInvocationConfig(
        max_concurrency=7, max_queue_size=0, queue_timeout_seconds=1, max_call_depth=5,
    )
    runner = _wire(
        remote_invocation=section,
        concurrency=16, queue_limit=256, queue_timeout_s=30, max_call_depth=3,
    )

    assert (  # noqa: SLF001
        runner._budget, runner._queue_limit, runner._queue_timeout_s, runner._max_call_depth
    ) == (16, 256, 30.0, 3), "显式传入的默认值被配置段推翻"


@pytest.mark.parametrize(
    "explicit_concurrency,admitted",
    [(16, 16), (3, 3), (None, 7)],
    ids=["explicit-default", "explicit-nondefault", "omitted"],
)
def test_concurrency_argument_priority_reaches_the_local_agent(explicit_concurrency, admitted) -> None:
    """配置并发 7、队列 0、17 个委派：显式 16/3 与省略参数分别回灌 16/3/7 个成功结果。

    通过真实装配根、批次执行器与编排层消费；若把「未传」错判成「等于默认值」，
    显式 16 会被配置段的 7 覆盖，后九个本应成功的委派回灌过载失败。
    """
    from agent_runtime.tests.test_remote_overload_reaches_the_local_agent import (  # noqa: PLC0415
        _drive,
        _Remote,
    )
    from agent_runtime.tests.test_remote_overload_reaches_the_local_agent import (
        _Store as ConsumerStore,
    )
    from agent_runtime.tests.test_remote_overload_reaches_the_local_agent import (
        _Task as ConsumerTask,
    )

    remote = _Remote()
    store = ConsumerStore()
    explicit = {} if explicit_concurrency is None else {"concurrency": explicit_concurrency}
    runner = build_remote_batch_runner(
        remote, task_store=store, task_factory=ConsumerTask,
        remote_invocation=RemoteInvocationConfig(max_concurrency=7, max_queue_size=0),
        **explicit,
    )

    backfill, _, _ = _drive(runner, 17, store=store)

    assert len(backfill) == 17
    for index in range(admitted):
        assert backfill[f"n{index}"] == f"answer-from-sub-{index}"
    for index in range(admitted, 17):
        assert backfill[f"n{index}"] == {
            "ok": False, "code": "REMOTE_OVERLOADED", "message": "Remote invocation queue is full",
            "remoteAgentId": f"sub-{index}",
        }
    assert remote.calls == [f"sub-{index}" for index in range(admitted)]


def test_the_section_fills_only_what_was_not_passed() -> None:
    """只显式传一部分时，其余几项仍取配置段——显式优先不能变成「传了一项就整段失效」。"""
    section = RemoteInvocationConfig(
        max_concurrency=7, max_queue_size=0, queue_timeout_seconds=1, max_call_depth=5,
    )
    runner = _wire(remote_invocation=section, queue_limit=256)

    assert (  # noqa: SLF001
        runner._budget, runner._queue_limit, runner._queue_timeout_s, runner._max_call_depth
    ) == (7, 256, 1.0, 5)


def test_no_section_keeps_the_defaults() -> None:
    """不给配置段时是既定默认：深度 3 取存量，并发 16、队列 256、排队超时 30 秒取上游。

    后三个数取自上游 `A2AProperties.RemoteInvocationProperties`（`maxConcurrency = 16`、
    `maxQueueSize = 256`、`queueTimeoutSeconds = 30L`）：并发由用户 2026-09-24 裁定照 Java（待修清单 B29），
    队列由问题台账 P2-04b 裁定取 256。
    """
    runner = _wire()

    assert (runner._budget, runner._queue_limit, runner._max_call_depth) == (16, 256, 3)  # noqa: SLF001
    assert runner._queue_timeout_s == 30  # noqa: SLF001


def test_the_legacy_env_lands_on_the_section_fields() -> None:
    """存量 `MAX_CALL_DEPTH` 的键名与配置段字段逐字相同；`MAX_CONCURRENT_SUB_AGENTS` 不承接、不出现在结果里。"""
    from agent_runtime.bootstrap.legacy_compat import env_bridge

    out = env_bridge.delegation_limits({"MAX_CALL_DEPTH": "4", "MAX_CONCURRENT_SUB_AGENTS": "6"})
    for key in out:
        assert hasattr(RemoteInvocationConfig(), key), f"配置段无字段 {key}"
    # **按字段名逐个构造**，不用 `**out`：那样静态检查看不出键名对不对，
    # 而这条判据要证的正是「键名与配置段字段逐字相同」。
    section = RemoteInvocationConfig(max_call_depth=out["max_call_depth"])
    assert section.max_call_depth == 4
    assert "max_concurrency" not in out, out


@pytest.mark.anyio
async def test_the_cancel_switch_reaches_the_coordinator(tmp_path) -> None:  # noqa: ANN001
    """取消传播开关从**配置段**到达协调件真正读的那个配置对象。

    此前该字段在配置模型里有、配置文档 §2.8b 也写着它，而协调件读的是宿主直接构造的
    `RemoteAgentConfig`——**配置段零消费方**，宿主照文档写一份配置一个字都不生效、
    也不报错。这正是 G-03 那类缺陷在同一段配置上的残留（2026-08-27 补齐）。
    """
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: PLC0415
    from agent_runtime.bootstrap.remote_wiring import build_remote_coordinator  # noqa: PLC0415

    section = _loaded(tmp_path).a2a.remote_invocation
    assert section.cancel_on_failure is False, "判据前提：本份配置把开关配成关"

    coordinator, _directory = await build_remote_coordinator(
        RemoteAgentConfig(endpoints=()),
        httpx_client=_httpx_double(),
        remote_invocation=section,
    )

    assert coordinator._config.cancel_on_failure is False, (  # noqa: SLF001
        "配置段里的取消传播开关没到达协调件——它在配置模型里存在而无人消费"
    )


@pytest.mark.anyio
async def test_an_explicit_cancel_switch_still_wins(tmp_path) -> None:  # noqa: ANN001
    """宿主在 `RemoteAgentConfig` 上显式关掉时，配置段不把它打开回来。

    反向也要判：只判「配置段生效」时，一个无条件覆盖的实现同样全绿，
    而宿主做的显式决定会被一份忘了清理的配置文件悄悄推翻。
    """
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: PLC0415
    from agent_runtime.bootstrap.remote_wiring import build_remote_coordinator  # noqa: PLC0415

    coordinator, _directory = await build_remote_coordinator(
        RemoteAgentConfig(endpoints=(), cancel_on_failure=False),
        httpx_client=_httpx_double(),
        remote_invocation=RemoteInvocationConfig(cancel_on_failure=True),
    )

    assert coordinator._config.cancel_on_failure is False  # noqa: SLF001


@pytest.mark.anyio
async def test_an_explicit_cancel_switch_equal_to_the_default_still_wins() -> None:
    """宿主在 `RemoteAgentConfig` 上**显式打开**时，配置段也不把它关掉。

    上一条判据只判了显式关、配置开；显式值恰好等于默认值（开）时，
    按「是不是默认值」判的实现会让配置段的「关」静默盖掉宿主的决定。
    """
    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: PLC0415
    from agent_runtime.bootstrap.remote_wiring import build_remote_coordinator  # noqa: PLC0415

    coordinator, _directory = await build_remote_coordinator(
        RemoteAgentConfig(endpoints=(), cancel_on_failure=True),
        httpx_client=_httpx_double(),
        remote_invocation=RemoteInvocationConfig(cancel_on_failure=False),
    )

    assert coordinator._config.cancel_on_failure is True, (  # noqa: SLF001
        "显式打开的取消传播开关被配置段关掉"
    )


@pytest.mark.anyio
async def test_a_null_cancel_switch_in_the_section_counts_as_not_configured() -> None:
    """配置段里取消传播开关为空值时按「没配」处理，生效值仍为开（待修清单 N114）。

    与同文件 `build_remote_batch_runner` 对配置段各项的处理一致：空值即未配置。**怎样才会失败**：此前按
    `bool(getattr(...))` 取值，宿主自传普通对象当配置段、该项为 `None` 时被转成 `False`（关）。
    """
    from types import SimpleNamespace  # noqa: PLC0415

    from agent_runtime.adapters.outbound.remote.config import RemoteAgentConfig  # noqa: PLC0415
    from agent_runtime.bootstrap.remote_wiring import build_remote_coordinator  # noqa: PLC0415

    coordinator, _directory = await build_remote_coordinator(
        RemoteAgentConfig(endpoints=()),
        httpx_client=_httpx_double(),
        remote_invocation=SimpleNamespace(cancel_on_failure=None),
    )

    assert coordinator._config.cancel_propagation_enabled is True, (  # noqa: SLF001
        "配置段里的空值被当成关"
    )


def _httpx_double():  # noqa: ANN202
    """出站客户端替身。

    **必须是真 httpx 客户端**：协议库的客户端工厂读它的 `headers`，
    链路头钩子读它的 `event_hooks`——给个空对象时抛的是
    `AttributeError: 'object' object has no attribute 'headers'`，
    一个与被测行为毫无字面关系的错。本判据不发任何请求，只要它能被装配。
    """
    import httpx  # noqa: PLC0415

    return httpx.AsyncClient()
