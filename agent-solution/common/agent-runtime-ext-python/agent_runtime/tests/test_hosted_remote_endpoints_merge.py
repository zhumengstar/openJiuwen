"""FEAT-037b §4.3.2/§4.7：远端端点局部整条覆盖（T91/T92）。

判据钉在 `merge_remote_endpoints` 上：局部不同名→追加、局部同名→整条替换
（不逐字段合并、不继承全局）、局部为空→返回全局原样（不表示禁用全部）、
局部重名／半写／空白→装配期失败、局部同名项在未发现前不回退全局同名项。
"""
from __future__ import annotations

from urllib.parse import urlunsplit

import pytest

from agent_runtime.bootstrap.config.runtime_config import RemoteEndpointConfig
from agent_runtime.bootstrap.remote_wiring import merge_remote_endpoints


def _ep(
    agent_id: str,
    url: str = urlunsplit(("http", "x", "", "", "")),
    timeout_s: float = 10.0,
    fwd=(),
) -> RemoteEndpointConfig:
    return RemoteEndpointConfig(
        agent_id=agent_id, url=url, timeout_s=timeout_s, forward_metadata_keys=tuple(fwd)
    )


def test_local_same_name_replaces_global_wholesale_not_merges() -> None:
    """T91：局部同名项整条替换全局同名项——不逐字段合并、不继承全局字段。"""
    glob = _ep("agent-b", url="https://g", timeout_s=10.0, fwd=("k1",))
    loc = _ep("agent-b", url=urlunsplit(("http", "l", "", "", "")), timeout_s=20.0, fwd=("k2",))
    merged = merge_remote_endpoints((glob,), (loc,))
    by_id = {e.agent_id: e for e in merged}
    assert set(by_id) == {"agent-b"}
    assert by_id["agent-b"].url == urlunsplit(("http", "l", "", "", ""))
    assert by_id["agent-b"].timeout_s == 20.0
    assert by_id["agent-b"].forward_metadata_keys == ("k2",), "白名单取局部值，不继承全局"


def test_local_different_name_appends_after_global() -> None:
    """T91：局部不同名项追加在全局之后，保持局部登记顺序。"""
    g = _ep("agent-b")
    l1 = _ep("local-data")
    l2 = _ep("local-other")
    merged = merge_remote_endpoints((g,), (l1, l2))
    assert [e.agent_id for e in merged] == ["agent-b", "local-data", "local-other"]


def test_local_empty_returns_global_unchanged() -> None:
    """T91：局部为空不表示禁用全部——返回全局原样。"""
    g = _ep("agent-b")
    assert merge_remote_endpoints((g,), ()) == (g,)
    assert merge_remote_endpoints((g,), None) == (g,)


def test_local_duplicate_name_rejected_at_assembly() -> None:
    """T91：局部内名字重复 → 装配期失败。"""
    with pytest.raises(ValueError, match="名字重复"):
        merge_remote_endpoints((), (_ep("x"), _ep("x")))


def test_local_half_written_rejected_at_assembly() -> None:
    """T91：局部半写条目（缺地址）→ 装配期失败。

    用裸对象绕过 `RemoteEndpointConfig` 的构造校验，专测合并函数自己的半写拒收。
    """
    import types

    half = types.SimpleNamespace(agent_id="x", url="", timeout_s=10.0, forward_metadata_keys=())
    with pytest.raises(ValueError, match="要么都写、要么都不写"):
        merge_remote_endpoints((), (half,))


def test_local_same_name_does_not_fall_back_to_global() -> None:
    """T92：局部同名项在未发现前不回退全局同名项——目录里只有局部那条。"""
    glob = _ep("agent-b", url=urlunsplit(("http", "g", "", "", "")))
    loc = _ep("agent-b", url=urlunsplit(("http", "l", "", "", "")))
    merged = merge_remote_endpoints((glob,), (loc,))
    urls = {e.agent_id: e.url for e in merged}
    assert urls == {"agent-b": urlunsplit(("http", "l", "", "", ""))}, "只有局部那条，全局不泄漏进来"
