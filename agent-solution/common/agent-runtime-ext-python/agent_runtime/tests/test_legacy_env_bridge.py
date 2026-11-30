# coding: utf-8

"""存量环境变量兼容读取的判据。

## 最要紧的一条是「防漏项」

拿**存量 `config.py` 的 `Settings` 字段**反查本模块的四张表的那一条，在
`test_legacy_env_bridge_vs_legacy.py`——它要读存量真值，存量不可得时整份跳过；
本文件其余各条验的是本版兼容读取自己的行为，不读存量，任何环境都判。
（2026-09-24 拆开：此前两类同在一份，存量不可得时十六条不依赖存量的判据跟着一起跳过。）
"""
from __future__ import annotations

import logging

import pytest

from agent_runtime.bootstrap.legacy_compat import env_bridge as bridge
from agent_runtime.tests._dev_local_marker import TEST_SENSITIVE_MARKER
from agent_runtime.tests._test_net_fixtures import TEST_NET_IP_1


def test_the_five_tables_do_not_overlap() -> None:
    """一项配置只能有一个去向。

    重叠会让读者不知道该信哪张表，也会让上一条判据的覆盖数虚高。
    """
    tables = {
        "MAPPED": set(bridge.MAPPED),
        "HOST_OWNED": set(bridge.HOST_OWNED),
        "AGENT_OWNED": set(bridge.AGENT_OWNED),
        "NOT_ADOPTED": set(bridge.NOT_ADOPTED),
        "PENDING": set(bridge.PENDING),
    }
    names = list(tables)
    for i, a in enumerate(names):
        for b in names[i + 1:]:
            # `get` 而非 `[]`：G.TYP.07 要求取值时保证键在有效范围内。
            overlap = tables.get(a, set()) & tables.get(b, set())
            assert not overlap, f"{a} 与 {b} 重叠：{sorted(overlap)}"


def test_not_adopted_and_pending_warn_when_set(caplog: pytest.LogCaptureFixture) -> None:
    """不承接与待补两类，设置了就要打可见告警。

    **静默失效是升级场景里最危险的形态**——用户以为配了，实际没生效，且不报错。
    """
    env = {"BOOTSTRAP_COORDINATION_ENABLED": "true"}
    with caplog.at_level(logging.WARNING):
        warned = bridge.warn_on_ineffective(env)
    assert warned == ["BOOTSTRAP_COORDINATION_ENABLED"]
    assert "不承接" in caplog.text, "不承接那条没说清为什么不生效"


def test_rate_limit_is_host_owned_and_silent(caplog: pytest.LogCaptureFixture) -> None:
    """限流归宿主，设置了**不告警**。

    H-SERVE-1 是 MUST 级：「限流由宿主应用治理，runtime 不提供限流」。
    它曾被误列进「待补实现」，那是把兼容面清单的**登记**读成了**我方要实现**——
    那张表的「我方实现」列逐字写着「无……形态上也产不出它」。
    """
    env = {"RATE_LIMIT_MAX_REQUESTS": "5", "GLOBAL_RATE_LIMIT_MAX_REQUESTS": "10"}
    with caplog.at_level(logging.WARNING):
        assert bridge.warn_on_ineffective(env) == []
    assert caplog.text.strip() == ""


def test_host_owned_does_not_warn(caplog: pytest.LogCaptureFixture) -> None:
    """归宿主的那些设置了**不告警**——它们本来就不该 runtime 管。

    为它们告警会把真问题淹掉：用户每次启动看到十几条无关告警，就不会再读它们，
    而那两类真正不生效的告警恰恰混在里面。
    """
    env = {"FASTAPI_PORT": "9000", "LOG_LEVEL": "DEBUG", "HEARTBEAT_INTERVAL_SECONDS": "15"}
    with caplog.at_level(logging.WARNING):
        warned = bridge.warn_on_ineffective(env)
    assert warned == []
    assert caplog.text.strip() == ""


def test_cache_settings_maps_the_six_redis_items() -> None:
    env = {
        "REDIS_HOST": TEST_NET_IP_1, "REDIS_PORT": "6380", "REDIS_DB": "3",
        "REDIS_PASSWORD": TEST_SENSITIVE_MARKER, "REDIS_SESSION_TTL": "1800",
    }
    out = bridge.cache_settings(env)
    assert out["standalone"] == {
        "host": TEST_NET_IP_1, "port": 6380, "database": 3,
        "encrypted_password": TEST_SENSITIVE_MARKER,
    }
    # 映射到配置模型真有的字段（上游 `checkpointer.ttl-seconds`）；此前写到不存在的 `ttl_s`
    assert out["checkpointer"] == {"ttl_seconds": 1800}


def test_cache_settings_omits_absent_items() -> None:
    """没配的项不出现在结果里——**不能拿默认值盖掉本版自己的默认**。

    若这里给出 host 的默认值，用户没配 Redis 时本版会以为配了。
    """
    assert bridge.cache_settings({}) == {}


def test_state_store_dsn_is_assembled_from_five_parts() -> None:
    """存量给五个分项，本版要一个连接串。"""
    env = {
        "RUNTIME_DB_ENABLED": "true", "RUNTIME_DB_TYPE": "gaussdb",
        "RUNTIME_DB_HOST": "db.internal", "RUNTIME_DB_PORT": "5432",
        "RUNTIME_DB_NAME": "runtime_kv", "RUNTIME_DB_USER": "svc",
        "RUNTIME_DB_PASSWORD": TEST_SENSITIVE_MARKER,
    }
    out = bridge.state_store_settings(env)
    assert out["enabled"] is True
    assert out["backend"] == "gaussdb"
    assert out["dsn"] == f"gaussdb://svc:{TEST_SENSITIVE_MARKER}@db.internal:5432/runtime_kv"


def test_state_store_dsn_absent_without_host_or_user() -> None:
    """缺 host 或 user 就不拼串——**拼一个半截的串比不拼更糟**，它会让连接以一个
    看起来合法的地址失败，排查时要先排除这个串本身。
    """
    assert "dsn" not in bridge.state_store_settings({"RUNTIME_DB_HOST": "h"})
    assert "dsn" not in bridge.state_store_settings({"RUNTIME_DB_USER": "u"})


def test_state_store_dsn_escapes_url_reserved_characters_in_credentials() -> None:
    """user/password 含 URL 保留字符（@ : / 等）时须转义后再拼串。

    不转义的话，SQLAlchemy `make_url` 会把口令里的 `@` 当主机分隔、`/` 当路径
    解析，连接以一个错位的目标失败。与 `state_store_wiring._build_gauss_handler`
    的 `quote(safe="")` 同类整改——两条路径读同一批 `RUNTIME_DB_*` 环境变量，
    健壮性应当一致。
    """
    env = {
        "RUNTIME_DB_TYPE": "gaussdb",
        "RUNTIME_DB_HOST": "db.internal", "RUNTIME_DB_PORT": "5432",
        "RUNTIME_DB_NAME": "runtime_kv",
        "RUNTIME_DB_USER": "svc/dev",
        "RUNTIME_DB_PASSWORD": "p@ss:word/1",  # NOSONAR(S2068)
    }
    out = bridge.state_store_settings(env)
    assert out["dsn"] == "gaussdb://svc%2Fdev:p%40ss%3Aword%2F1@db.internal:5432/runtime_kv"
    # 解析回原值，确认 quote 编码可无损还原、主机不被口令挤错位
    from urllib.parse import unquote, urlsplit  # noqa: PLC0415
    parts = urlsplit(out["dsn"])
    assert parts.hostname == "db.internal"
    assert parts.port == 5432
    assert unquote(parts.username or "") == "svc/dev"
    assert unquote(parts.password or "") == "p@ss:word/1"


def test_versatile_url_passes_through_when_it_has_no_placeholder() -> None:
    """存量给固定地址，本版按模板用——无占位时模板渲染是恒等的，故可直接过。"""
    env = {"VERSATILE_ADAPTER_URL": "https://va.internal/run", "VERSATILE_ADAPTER_TIMEOUT": "57"}
    out = bridge.versatile_settings(env)
    assert out["url_template"] == "https://va.internal/run"
    assert out["timeout_s"] == 57.0


def test_bad_integer_is_ignored_with_a_warning(caplog: pytest.LogCaptureFixture) -> None:
    """存量的值写坏时不抛，记警告后当没配。

    抛异常会让一个打错的端口号变成起不来；当没配则退回本版默认，且用户看得见警告。
    """
    with caplog.at_level(logging.WARNING):
        out = bridge.cache_settings({"REDIS_HOST": "h", "REDIS_PORT": "not-a-number"})
    assert out["standalone"] == {"host": "h"}
    assert "REDIS_PORT" in caplog.text


def test_serve_address_falls_back_to_conventional_defaults() -> None:
    assert bridge.serve_address({}) == ("0.0.0.0", 8080, 1)
    assert bridge.serve_address({"FASTAPI_HOST": "127.0.0.1", "FASTAPI_PORT": "9001"}) == (
        "127.0.0.1", 9001, 1,
    )


def test_delegation_limits_maps_only_the_call_depth() -> None:
    out = bridge.delegation_limits({"MAX_CALL_DEPTH": "5", "MAX_CONCURRENT_SUB_AGENTS": "8"})
    # 键名与配置段 `a2a.remote_invocation` 的字段逐字相同；并发上限不承接（在不承接表里，语义不同）
    assert out == {"max_call_depth": 5}


def test_merge_no_proxy_adds_local_defaults_when_unset() -> None:
    """未设置时，NO_PROXY/no_proxy 都被写成 `127.0.0.1,localhost`（排序后拼接）。"""
    env: dict[str, str] = {}
    value = bridge.merge_no_proxy(env)
    assert value == "127.0.0.1,localhost"
    assert env["NO_PROXY"] == value
    assert env["no_proxy"] == value


def test_merge_no_proxy_merges_with_existing_value_instead_of_overwriting() -> None:
    """已有值不被覆盖——本地默认值并入，不去掉用户自己加的地址。

    对齐存量 `_init_no_proxy`：`merged = local_defaults | {已有值切分}`，是并集不是替换。
    失败条件：把并集换成直接赋值本地默认值，`internal-va.example.com` 会从结果里消失。
    """
    env = {"NO_PROXY": "internal-va.example.com"}
    value = bridge.merge_no_proxy(env)
    assert value == "127.0.0.1,internal-va.example.com,localhost"


def test_merge_no_proxy_reads_lowercase_fallback_and_writes_both_cases() -> None:
    """只设了小写 `no_proxy` 时同样生效，且两个大小写变量最终取值一致。

    存量原话："大小写同步设置，避免部分库（requests/urllib3）只读小写 no_proxy
    导致行为不一致"——这不是随手加的冗余，故用独立判据锁住。
    """
    env = {"no_proxy": "internal-va.example.com"}
    bridge.merge_no_proxy(env)
    # 用 `.get()` 而不是 `[]`（华为 G.TYP.07：下标取值要保证 key 有效）。
    # 这里两个键都该存在，正是本判据要断言的——`.get()` 缺键时得到 `None`，
    # 断言照样失败，且失败信息是「值不对」而不是 `KeyError` 栈。
    expected = "127.0.0.1,internal-va.example.com,localhost"
    assert env.get("NO_PROXY") == expected
    assert env.get("no_proxy") == expected


def test_merge_no_proxy_deduplicates_and_trims_whitespace() -> None:
    """重复项与多余空白不会原样进最终结果——存量按逗号切分后 strip 再并集。"""
    env = {"NO_PROXY": " localhost , localhost, dup.example.com "}
    value = bridge.merge_no_proxy(env)
    assert value == "127.0.0.1,dup.example.com,localhost"
