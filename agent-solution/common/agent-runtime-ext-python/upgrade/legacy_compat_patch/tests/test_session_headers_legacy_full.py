# coding: utf-8

"""`legacy-full` 补丁的行为判据（详设 `Feat-Func-043b` §4.7 模式表第三行、T97）。

判什么：

1. 只配 `session_headers: legacy-full`、没调 `install()`：生产装配入口 `build_remote_coordinator` 即失败（E17，
   `ConfigError` 带属性路径），不静默回落；
2. 调过 `install()` 再配 `legacy-full`：经装配函数装出的调用器把会话快照里的请求头**全部**发到南向
   数据片段，含 `Authorization`（存量 v0.1.1 的行为）；
3. `install()` 重复调用抛 `ValueError`（本体拒绝同名重复登记）。

期望值来源：详设 §4.7「`legacy-full` 全量，存量行为，由兼容补丁登记……缺省关、须显式启用」与 T97 行
「登记后装配成功，出站数据片段 `headers` 与快照逐项相同；未登记启动失败；重复登记 `ValueError`」。

登记表是本体模块级的一份：每条用例换一张空表，用例结束还原，不污染其他用例（本体判据里有「`legacy-full`
未登记即失败」的格）。
"""

from __future__ import annotations

import asyncio

import pytest

from agent_runtime.adapters.outbound.remote import session_headers as body_session_headers
from agent_runtime.bootstrap.config.loader import ConfigError
from agent_runtime.bootstrap.remote_wiring import build_remote_coordinator
from agent_runtime.domain.remote.delegation import RemoteDelegation
from agent_runtime.tests.test_member_caller_session_headers import _drive, _wire
from agent_runtime.tests.test_tls_material import _coordinator_config, _ri_stub
from upgrade.legacy_compat_patch import session_headers as patch


@pytest.fixture(autouse=True)
def _fresh_registry(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setattr(body_session_headers, "_REGISTERED_MODES", {})


def _delegation() -> RemoteDelegation:
    return RemoteDelegation(tool_call_id="c1", agent_id="remote", node_id="n1")


def test_legacy_full_without_install_fails_at_build_time() -> None:
    with pytest.raises(ConfigError) as exc:
        asyncio.run(
            build_remote_coordinator(
                _coordinator_config(), httpx_client=object(), remote_invocation=_ri_stub("legacy-full")
            )
        )
    assert "a2a.remote-invocation.session-headers" in str(exc.value)
    assert "legacy-full" in str(exc.value)


def test_installed_legacy_full_forwards_every_session_header_on_the_wire() -> None:
    patch.install()
    caller, seen = _wire(session_headers="legacy-full")
    asyncio.run(_drive(caller, _delegation()))
    assert seen, "调用器没有真正发起调用，判据没走到装配结果上"
    assert seen[0]["session_context"]["headers"] == {
        "Authorization": "Bearer snap-01",
        "X-Trace-Id": "trace-1",
    }


def test_install_twice_is_refused() -> None:
    patch.install()
    with pytest.raises(ValueError):
        patch.install()
