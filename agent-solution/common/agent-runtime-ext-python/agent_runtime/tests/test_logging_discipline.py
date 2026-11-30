# coding: utf-8

"""日志纪律判据（overview §3.4，框架级横切，非 DFX-001）。

runtime 是嵌入宿主的 SDK，日志遵循**库纪律**（与 java 侧 slf4j-api 门面同构）：

- **门面与配置权**：stdlib `logging`，logger 按模块层级命名 `agent_runtime.*`；
  **库不配置 root logger、不加 handler**（仅 `NullHandler`）——格式/级别/落地归宿主。
- **分层纪律**：`domain/` 零日志（纯数据与状态机，不产生 I/O）；`application`/`adapters`
  在**边界事件**记录（错误映射、告警、状态转移失败、启动策略）。
- **脱敏基线**：凭据/密钥/token/消息载荷不入日志。

本测试机械守这三条——纪律靠断言维持，不靠自觉。
"""
from __future__ import annotations

import ast
import logging
import pathlib

import pytest

import agent_runtime

_ROOT = pathlib.Path(agent_runtime.__file__).parent


def _py_files(*rel_dirs: str):
    for rel in rel_dirs:
        for path in sorted((_ROOT / rel).rglob("*.py")):
            if "tests" not in path.parts:
                yield path


# --------------------------------------------------------- 门面与配置权

def test_package_installs_null_handler_only():
    """包级只挂 NullHandler——库不替宿主决定输出（§3.4 配置权归宿主）。"""
    logger = logging.getLogger("agent_runtime")
    handlers = logger.handlers
    assert handlers, "agent_runtime logger 须挂 NullHandler，避免 'No handlers' 警告"
    assert all(isinstance(h, logging.NullHandler) for h in handlers), (
        f"库只允许 NullHandler，实际 {[type(h).__name__ for h in handlers]}"
    )
    assert logger.propagate is True, "须向宿主 logger 传播——库不截断宿主的日志链路"


def test_library_never_configures_root_logger():
    """库代码不得调用 basicConfig / addHandler / setLevel 于 root（配置权是宿主的）。"""
    offenders = []
    for path in _py_files("domain", "application", "adapters", "ports", "bootstrap"):
        source = path.read_text(encoding="utf-8")
        for banned in ("logging.basicConfig", "logging.root", "getLogger()"):
            if banned in source:
                offenders.append(f"{path.relative_to(_ROOT)}: {banned}")
    assert not offenders, f"库不得配置 root logger：{offenders}"


def test_loggers_are_module_hierarchical():
    """logger 一律 `logging.getLogger(__name__)`——层级名让宿主按包粒度调级别。"""
    bad = []
    for path in _py_files("application", "adapters", "bootstrap"):
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if (
                isinstance(node, ast.Call)
                and isinstance(node.func, ast.Attribute)
                and node.func.attr == "getLogger"
            ):
                ok = len(node.args) == 1 and isinstance(node.args[0], ast.Name) and \
                    node.args[0].id == "__name__"
                if not ok and not _waived(path, node.lineno):
                    bad.append(f"{path.relative_to(_ROOT)}:{node.lineno}")
    assert not bad, (
        f"logger 须用 getLogger(__name__)：{bad}。"
        "确有理由取别的日志器时，在该行上方的注释里写明为什么"
        "（注释须含「包根」或「统一注入」，且不少于 20 字）"
    )


def _waived(path, lineno: int) -> bool:
    """该行上方有没有一条讲清理由的例外注释。

    **例外要留在 diff 里**：一个 `# noqa` 看不出为什么，
    而这里的判定要求注释说清「取的是哪个日志器、为什么不能用模块名」。
    """
    lines = path.read_text(encoding="utf-8").splitlines()
    reason: list[str] = []
    i = lineno - 2
    while i >= 0 and lines[i].strip().startswith("#"):
        reason.insert(0, lines[i].strip().lstrip("#").strip())
        i -= 1
    text = "".join(reason)
    return len(text) >= 20 and ("包根" in text or "统一注入" in text)


# ------------------------------------------------------------- 分层纪律

def test_domain_layer_has_zero_logging():
    """`domain/` 零日志——纯数据与状态机不产生 I/O（§3.4 分层纪律）。"""
    offenders = [
        str(p.relative_to(_ROOT))
        for p in _py_files("domain")
        if "import logging" in p.read_text(encoding="utf-8")
    ]
    assert not offenders, f"domain 层不得引入 logging：{offenders}"


def test_boundary_layers_do_log():
    """`application`/`adapters` 确实在边界记录——纪律不是"干脆都不记"。"""
    logged = [
        p for p in _py_files("application", "adapters")
        if "logging.getLogger(__name__)" in p.read_text(encoding="utf-8")
    ]
    assert logged, "边界层须有可诊断日志，否则线上排障无据"


# ------------------------------------------------------------- 脱敏基线

def test_no_credentials_in_log_calls():
    """凭据/密钥/token/消息载荷不入日志（§3.4 脱敏基线，先于并独立于 DFX-001）。"""
    sensitive = ("password", "encrypted_password", "token", "secret", "api_key", "credential")
    offenders = []
    for path in _py_files("application", "adapters", "bootstrap"):
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if not (isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute)):
                continue
            if node.func.attr not in {"debug", "info", "warning", "error", "exception"}:
                continue
            rendered = ast.dump(node).lower()
            for word in sensitive:
                if word in rendered:
                    offenders.append(f"{path.relative_to(_ROOT)}:{node.lineno} → {word}")
    assert not offenders, f"敏感字段不得入日志：{offenders}"


# --------------------------------------------------- 边界事件确实被记录

def test_redis_unavailable_is_logged_at_boundary(caplog):
    """Redis 有界重试耗尽（DFX fail-fast）须留可诊断日志——否则只有异常没有上下文。"""
    pytest.importorskip("redis")
    fakeredis = pytest.importorskip("fakeredis")
    import asyncio

    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.resilient import (
        RedisUnavailableError,
        ResilientRuntimeRedisClient,
        RetryPolicy,
    )
    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )
    from agent_runtime.tests.fault_injection import FaultInjectingRedis

    client = ResilientRuntimeRedisClient(
        StandaloneRuntimeRedisClient(
            FaultInjectingRedis(fakeredis.aioredis.FakeRedis(), fail_always=True)
        ),
        policy=RetryPolicy(max_attempts=2, base_delay_s=0.0),
    )
    with caplog.at_level(logging.WARNING, logger="agent_runtime"):
        with pytest.raises(RedisUnavailableError):
            asyncio.run(client.get("k"))

    messages = [r.getMessage() for r in caplog.records]
    assert any("get" in m for m in messages), f"须记录失败操作名，实际 {messages}"
    assert not any("k" == m.strip() for m in messages), "键值本身不入日志正文"
