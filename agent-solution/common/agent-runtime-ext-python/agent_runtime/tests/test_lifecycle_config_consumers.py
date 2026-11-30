# coding: utf-8

"""三个配置项的消费方判据（Feat-Func-000b §13）。

## 判什么

`runtime.lifecycle.init_fail_fast`、`runtime.lifecycle.shutdown_timeout_s`、
`runtime.credential.decryptor` 三项在配置模型里已定义，此前生产代码无任何读取点——
配置基座能加载它们，加载后没人用。

**「配置项有消费方」这件事本身要能被判据发现**：光有配置定义、没有消费方时，
配置文件里改它不会有任何效果，而那种失效**不报错**——部署方以为配置生效了。

## 期望值来源

三项的语义取自设计原文（§4.2.2 的钩子失败处置、§9 的配置属性表），
不是我方在判据里现定的。
"""
from __future__ import annotations

import asyncio
import inspect

import pytest

from agent_runtime.bootstrap.config.loader import (
    CREDENTIAL_DECRYPTOR_EXTENSION_POINT,
    PassthroughDecryptor,
    resolve_decryptor,
)
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.lifespan import (
    DEFAULT_INIT_FAIL_FAST,
    runtime_lifespan,
)
from agent_runtime.tests.doubles import ConformingHandler


class _BoomHook:
    """必然失败的初始化钩子。"""

    def __init__(self) -> None:
        self.called = 0

    async def __call__(self) -> None:
        self.called += 1
        raise RuntimeError("钩子炸了")


class _Handler(ConformingHandler):
    def __init__(self) -> None:
        super().__init__()   # 基类的调用痕迹表要初始化
        self.started = False

    async def start(self) -> None:
        self.started = True

    async def stop(self) -> None:
        return None


# ── init_fail_fast ─────────────────────────────────────────


@pytest.mark.anyio
async def test_fail_fast_true_aborts_startup() -> None:
    """`init_fail_fast` 为真时，钩子失败**终止启动**。

    装配失败被带进运行期，服务会以「看起来正常、实则少了资源」的状态对外提供服务——
    那比起不来更难排查。

    **这条判据能失败**：把开关判断去掉（改为一律吞掉）立刻转红。
    """
    hook, handler = _BoomHook(), _Handler()
    with pytest.raises(RuntimeError, match="钩子炸了"):
        async with runtime_lifespan(
            handlers=(handler,), init_hooks=(hook,), init_fail_fast=True
        ):
            pass
    assert hook.called == 1
    assert handler.started is False, "终止启动时不应再启动处理器"


@pytest.mark.anyio
async def test_fail_fast_false_degrades_and_continues() -> None:
    """`init_fail_fast` 为假时，钩子失败**降级启动**，处理器照常启动。

    这是显式选择的降级路径——宿主明确表示「少了这个资源也要起」。

    **这条判据能失败**：改成一律抛出立刻转红。
    """
    hook, handler = _BoomHook(), _Handler()
    async with runtime_lifespan(
        handlers=(handler,), init_hooks=(hook,), init_fail_fast=False
    ):
        pass
    assert hook.called == 1
    assert handler.started is True, "降级启动时处理器仍须启动"


@pytest.mark.anyio
async def test_degraded_startup_leaves_a_log_record(caplog) -> None:  # noqa: ANN001
    """降级启动**必须留痕**。

    没有日志的降级等于静默吞掉——运行期无从知道少了什么资源，
    直到某个依赖它的调用失败，而那时线索已经断了。

    **这条判据能失败**：去掉日志立刻转红。
    """
    import logging

    with caplog.at_level(logging.ERROR):
        async with runtime_lifespan(
            handlers=(_Handler(),), init_hooks=(_BoomHook(),), init_fail_fast=False
        ):
            pass
    assert any("降级启动" in r.getMessage() for r in caplog.records)


def test_fail_fast_default_is_abort() -> None:
    """默认值是**终止启动**，不是降级。

    默认值是宿主不配时的实际行为。默认降级会让装配错误静默通过。
    """
    assert DEFAULT_INIT_FAIL_FAST is True
    assert (
        inspect.signature(runtime_lifespan).parameters["init_fail_fast"].default
        is DEFAULT_INIT_FAIL_FAST
    )


@pytest.mark.anyio
async def test_hooks_run_serially_in_order() -> None:
    """钩子按注册顺序**串行**执行。

    后一个钩子可能依赖前一个准备好的资源，并发会让这种依赖时灵时不灵。
    """
    order: list[int] = []

    def _mk(idx: int):
        async def _hook() -> None:
            await asyncio.sleep(0.01 * (3 - idx))   # 先注册的睡更久
            order.append(idx)

        return _hook

    async with runtime_lifespan(
        handlers=(_Handler(),), init_hooks=(_mk(1), _mk(2), _mk(3))
    ):
        pass
    assert order == [1, 2, 3], f"并发执行会打乱顺序，实际 {order}"


# ── shutdown_timeout_s ─────────────────────────────────────


def test_shutdown_timeout_is_a_parameter_not_a_constant() -> None:
    """关停宽限**可配**，不是写死的常量。

    写死时配置文件里改它不会有任何效果，而那种失效不报错。
    """
    param = inspect.signature(runtime_lifespan).parameters["drain_grace_s"]
    assert param.default is not inspect.Parameter.empty


# ── credential.decryptor ───────────────────────────────────


def test_empty_name_uses_builtin_passthrough() -> None:
    """留空用内建透传实现。

    留空是宿主明确表示「配置里没有密文」，不是没配好。
    """
    assert isinstance(resolve_decryptor(""), PassthroughDecryptor)


def test_named_but_missing_raises_not_falls_back() -> None:
    """指定了名字却找不到实现时**抛出**，不静默回落到透传。

    静默回落会让宿主以为密文已解密，而实际把密文原样传给了下游连接——
    失败发生在运行期、表现为认证失败，排查时不会有人想到解密器压根没装上。

    **这条判据能失败**：改成找不到就回落透传立刻转红。
    """
    with pytest.raises(ConfigError, match="找不到"):
        resolve_decryptor("宿主的解密器", discovered=[])


def test_named_and_found_loads_that_implementation() -> None:
    """按名找到时加载**那一个**实现，不是随便一个。"""

    class _Entry:
        name = "宿主的解密器"
        priority = 0
        extension_point = CREDENTIAL_DECRYPTOR_EXTENSION_POINT

        @staticmethod
        def loader():
            class _HostDecryptor:
                @staticmethod
                def decrypt(ciphertext: str, *, scene: str = "") -> str:
                    return f"已解密:{ciphertext}"

            return _HostDecryptor

    resolved = resolve_decryptor("宿主的解密器", discovered=[_Entry()])
    assert resolved.decrypt("密文") == "已解密:密文"


def test_error_message_lists_what_was_discovered() -> None:
    """报错信息列出**已发现了什么**。

    只说「找不到」时，部署方无从判断是名字拼错了还是包没装上。
    """
    class _Other:
        name = "别的实现"
        priority = 0
        extension_point = CREDENTIAL_DECRYPTOR_EXTENSION_POINT
        loader = None

    with pytest.raises(ConfigError, match="别的实现"):
        resolve_decryptor("宿主的解密器", discovered=[_Other()])
