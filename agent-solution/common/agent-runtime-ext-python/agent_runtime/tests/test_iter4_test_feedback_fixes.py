# coding: utf-8
"""迭代 4 测试团队反馈与第 14 轮探针确认项的判据（修复 MR）。

每条判据对应一个修复提交，在该提交的父提交上转红（影响记录 G1）。期望值来自测试团队草稿、上游 Java 原文或
第 14 轮两树探针（`r14-carried/01..06`），不从被测实现推。
"""
from __future__ import annotations

import asyncio
import base64
import os
import pathlib
import ssl
from types import SimpleNamespace
from typing import Any

import pytest

from agent_runtime.adapters.call_context import system_call_context

SUBTREE = pathlib.Path(__file__).resolve().parents[2]


# ───────────── 甲1 DFX-002b-01：续跑三处负载日志读占用数失败不改变结局 ─────────────

class _Admission:
    """准入闸替身：`current_count` 恒抛（模拟读数失败）。"""

    def __init__(self, *, acquire: "str | None") -> None:
        self._acquire = acquire
        self.released: list[str] = []
        self.acquire_calls = 0
        self.max_concurrent_tasks = 1

    async def try_acquire(self, task_id: str) -> "str | None":
        self.acquire_calls += 1
        return self._acquire

    async def release(self, acquired: str) -> None:
        self.released.append(acquired)

    async def current_count(self) -> int:
        raise RuntimeError("count read boom")


def _continuation(admission: Any) -> Any:
    from a2a.server.agent_execution import AgentExecutor  # noqa: PLC0415
    from a2a.server.request_handlers import DefaultRequestHandlerV2  # noqa: PLC0415
    from a2a.server.tasks import InMemoryTaskStore  # noqa: PLC0415
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        TASK_STATE_INPUT_REQUIRED,
        AgentCard,
        Task,
        TaskStatus,
    )

    from agent_runtime.adapters.inbound.a2a.executor import A2ATaskContinuation  # noqa: PLC0415

    class _Executor(AgentExecutor):
        async def execute(self, context: Any, event_queue: Any) -> None:  # pragma: no cover - 不走到
            raise AssertionError("not expected")

        async def cancel(self, context: Any, event_queue: Any) -> None:  # pragma: no cover
            raise AssertionError("not expected")

    store = InMemoryTaskStore()
    asyncio.run(store.save(Task(id="parent-1", context_id="c1", status=TaskStatus(state=TASK_STATE_INPUT_REQUIRED)),
                           system_call_context()))
    handler = DefaultRequestHandlerV2(agent_executor=_Executor(), task_store=store, agent_card=AgentCard(name="p"))
    return A2ATaskContinuation(handler, store, system_call_context, admission=admission)


def test_dfx002b_01_count_read_failure_when_limit_reached_still_retries_admission(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """额度满、读占用数失败：续跑仍按准入拒绝退避重试（首次加五次共六次申请），不是抛错让重试从 5 次变 0 次。"""
    monkeypatch.setattr("agent_runtime.adapters.inbound.a2a.executor.CONTINUATION_RETRY_BASE_DELAY_S", 0.0)
    admission = _Admission(acquire=None)
    cont = _continuation(admission)
    asyncio.run(cont.submit("parent-1", "batch-1"))
    assert admission.acquire_calls == 6, admission.acquire_calls


def test_dfx002b_01_count_read_failure_after_admission_does_not_block_execution_or_release(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """已占到额度、读占用数失败：续跑照常执行、收尾归还额度，不误报「续跑失败」。"""
    admission = _Admission(acquire="slot-1")
    cont = _continuation(admission)
    executed: list[str] = []

    async def _execute(self: Any, task: Any, call_context: Any) -> None:
        executed.append(task.id)

    # 只替换执行本体（重入协议库管线不在本判据范围），准入、日志与收尾走真代码
    monkeypatch.setattr("agent_runtime.adapters.inbound.a2a.executor.A2ATaskContinuation._execute_task", _execute)
    asyncio.run(cont.submit("parent-1", "batch-1"))
    assert executed == ["parent-1"]
    assert admission.released == ["slot-1"]
    assert admission.acquire_calls == 1


# ───────────── 甲2 DFX-002b-06：单实例活动任务查询的 ?agentId= ─────────────

@pytest.mark.parametrize(
    ("query", "status"),
    [("", 200), ("?agentId=", 400), ("?agentId=%20%20", 400), ("?agentId=anything", 404),
     ("?agentId=a&agentId=b", 404)],
    ids=["none", "empty", "blank", "given", "multi"],
)
def test_dfx002b_06_agent_id_query_follows_java(query: str, status: int) -> None:
    """照 Java `ActiveTaskController.getCurrentActTask`：空白 400 带文案、给了非空白 404 无体、不给照旧 200。"""
    from fastapi import FastAPI  # noqa: PLC0415
    from fastapi.testclient import TestClient  # noqa: PLC0415

    from agent_runtime.adapters.inbound.rest.router import build_active_task_router  # noqa: PLC0415

    app = FastAPI()
    app.include_router(build_active_task_router(None))
    resp = TestClient(app).get(f"/v1/current_active_tasks{query}")
    assert resp.status_code == status, resp.text
    if status == 400:
        assert resp.json() == {"error": "agentId must not be blank"}
    if status == 404:
        assert resp.content == b""


# ───────────── 甲3 DFX-003b-01：文件护栏路径按 POSIX 规范化 ─────────────

def test_dfx003b_01_file_guard_path_normalization_is_platform_independent(monkeypatch: pytest.MonkeyPatch) -> None:
    """Windows 上 `os.path` 是 `ntpath`，把 `/etc/ssl` 规范成 `\\etc\\ssl`、F8 全拒。规范化须按 POSIX，不随平台变。"""
    import ntpath  # noqa: PLC0415

    import agent_runtime.bootstrap.config.runtime_config as rc  # noqa: PLC0415

    # 模拟 Windows：模块若经 `os.path` 规范化，这里就拿到 ntpath 的结果
    monkeypatch.setattr(rc, "os", SimpleNamespace(path=ntpath), raising=False)
    assert rc.GuardrailFileEntry(path="/etc/ssl/certs").path == "/etc/ssl/certs"
    # 规范化确实发生：`/etc/..` 规范化后只剩根，须按 F8 拒绝
    with pytest.raises(ValueError, match="只有根"):
        rc.GuardrailFileEntry(path="/etc/..")


# ───────────── 甲4 FEAT-043b-01：PKCS12 转出的临时 PEM 先关句柄再交 ssl 读 ─────────────

def _p12_truststore(tmp_path: pathlib.Path) -> pathlib.Path:
    cryptography = pytest.importorskip("cryptography")
    del cryptography
    import datetime  # noqa: PLC0415

    from cryptography import x509  # noqa: PLC0415
    from cryptography.hazmat.primitives import hashes, serialization  # noqa: PLC0415
    from cryptography.hazmat.primitives.asymmetric import rsa  # noqa: PLC0415
    from cryptography.hazmat.primitives.serialization import pkcs12  # noqa: PLC0415
    from cryptography.x509.oid import NameOID  # noqa: PLC0415

    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "feat043-test-ca")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
        .serial_number(x509.random_serial_number()).not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=1))
        .add_extension(x509.BasicConstraints(ca=True, path_length=None), critical=True)
        .sign(key, hashes.SHA256())
    )
    raw = pkcs12.serialize_key_and_certificates(b"ca", None, None, [cert], serialization.NoEncryption())
    path = tmp_path / "trust.p12"
    path.write_bytes(raw)
    return path


@pytest.mark.skipif(not pathlib.Path("/proc/self/fd").is_dir(), reason="按 /proc 查本进程打开的句柄，仅 Linux")
def test_feat043b_01_temp_pem_handle_is_closed_before_ssl_reads_it(
    tmp_path: pathlib.Path, monkeypatch: pytest.MonkeyPatch,
) -> None:
    """ssl 读临时 PEM 时本进程不得再持有它的打开句柄（Windows 上持有即 PermissionError；Linux 上按 /proc 查句柄）。"""
    from agent_runtime.adapters.outbound.security.ssl_context import (
        build_ssl_context,  # noqa: PLC0415
    )
    from agent_runtime.adapters.outbound.security.tls_material import TlsMaterial  # noqa: PLC0415
    from agent_runtime.ports.secret import SecretValue  # noqa: PLC0415

    open_handles_seen: list[str] = []
    original = ssl.SSLContext.load_verify_locations

    def _checked(self: ssl.SSLContext, cafile: Any = None, capath: Any = None, cadata: Any = None) -> None:
        target = os.path.realpath(str(cafile))
        for fd in os.listdir("/proc/self/fd"):
            try:
                if os.path.realpath(os.readlink(f"/proc/self/fd/{fd}")) == target:
                    open_handles_seen.append(fd)
            except OSError:
                continue
        return original(self, cafile=cafile, capath=capath, cadata=cadata)

    monkeypatch.setattr(ssl.SSLContext, "load_verify_locations", _checked)
    material = TlsMaterial(
        key_store_location="", key_store_password=SecretValue.of(""), key_store_type="",
        trust_store_location=str(_p12_truststore(tmp_path)), trust_store_password=SecretValue.of(""),
        trust_store_type="PKCS12", enabled_protocols=("TLSv1.2", "TLSv1.3"), verify_hostname=True,
    )
    ctx = build_ssl_context("peer", material)
    assert ctx.cert_store_stats()["x509_ca"] == 1
    assert open_handles_seen == [], f"ssl 读临时 PEM 时本进程仍持有它的句柄：fd {open_handles_seen}"


# ───────────── 乙3 客户端 PEM 不存在归 E06 库不存在 ─────────────

def test_client_pem_missing_is_reported_as_store_missing_e06() -> None:
    from agent_runtime.adapters.outbound.security.ssl_context import (
        build_ssl_context,  # noqa: PLC0415
    )
    from agent_runtime.adapters.outbound.security.tls_material import TlsMaterial  # noqa: PLC0415
    from agent_runtime.ports.outbound_security import OutboundSecurityError  # noqa: PLC0415
    from agent_runtime.ports.secret import SecretValue  # noqa: PLC0415

    material = TlsMaterial(
        key_store_location="/proc/self/no-such-client.pem", key_store_password=SecretValue.of(""), key_store_type="PEM",
        trust_store_location="", trust_store_password=SecretValue.of(""), trust_store_type="",
        enabled_protocols=("TLSv1.2", "TLSv1.3"), verify_hostname=True,
    )
    with pytest.raises(OutboundSecurityError) as info:
        build_ssl_context("peer", material)
    assert info.value.code == "tls_material/store_missing"


# ───────────── 甲9 DFX-003b-05：权限 Rail 判定只看配置、不枚举队列 ─────────────

def test_dfx003b_05_permission_check_reads_config_only_and_never_enumerates_rails() -> None:
    import agent_runtime.adapters.outbound.agentcore.guardrail.installer as installer  # noqa: PLC0415
    from agent_runtime.adapters.outbound.agentcore.guardrail.installer import (  # noqa: PLC0415
        _is_deepagent_with_permissions,
    )

    enumerated: list[str] = []

    class _Agent:
        config = SimpleNamespace(permissions=SimpleNamespace(enabled=True))

        @staticmethod
        def find_pending_rails_by_type(kind: Any) -> list:
            enumerated.append("find")
            return []

        @property
        def _pending_rails(self) -> list:
            enumerated.append("pending")
            return []

    assert _is_deepagent_with_permissions(_Agent()) is True
    assert enumerated == [], f"判定不该枚举队列，实际枚举了：{enumerated}"
    for dead in ("_pending_rails_has_permission", "_is_permission_rail", "permission_interrupt_rail_type"):
        assert not hasattr(installer, dead), f"死代码未删：{dead}"


# ───────────── 乙1 回调安全决策的租户与会话 ─────────────

def test_push_callback_security_decision_takes_tenant_header_and_unknown_conversation() -> None:
    """照上游 `AuditSecurityDecisionAspect`：租户取 `x-tenant-id`，会话在鉴权时取不到落 `unknown`（不再是远端任务标识）。"""
    from agent_runtime.adapters.inbound.a2a.push_receiver import (  # noqa: PLC0415
        NOTIFICATION_ID_HEADER,
        PushCallbackReceiver,
    )

    seen: list[dict] = []

    class _Allow:
        async def authorize(self, headers: Any, body: Any) -> bool:
            return True

    # 鉴权前置检查不碰编排器与去重缓存，两者给空；按 Any 传，判据不受构造器标注约束
    orchestrator: Any = None
    cache: Any = None
    receiver = PushCallbackReceiver(
        orchestrator, cache, authorizer=_Allow(), security_observer=lambda **kw: seen.append(kw),
    )
    body = {"jsonrpc": "2.0", "result": {"task": {"id": "remote-task-1"}}}
    asyncio.run(receiver.precheck({NOTIFICATION_ID_HEADER: "n-1", "x-tenant-id": "tenant-a"}, body))
    allow = [s for s in seen if s.get("decision") == "allow"]
    assert allow, seen
    assert allow[0]["tenant_id"] == "tenant-a"
    assert allow[0]["conversation_id"] == "unknown"

    seen.clear()
    asyncio.run(receiver.precheck({NOTIFICATION_ID_HEADER: "n-2", "x-tenant-id": "  "}, body))
    assert [s["tenant_id"] for s in seen if s.get("decision") == "allow"] == ["unknown"]


# ───────────── 全量检视 2026-10-30 首轮两条发现的判据（空白判定、布尔小写） ─────────────

def test_agent_id_blank_check_follows_java_is_blank() -> None:
    """不换行空格不是 Java 的空白：`?agentId=%C2%A0` 是给了非空白，回 404 无体，不是 400。"""
    from fastapi import FastAPI  # noqa: PLC0415
    from fastapi.testclient import TestClient  # noqa: PLC0415

    from agent_runtime.adapters.inbound.rest.router import build_active_task_router  # noqa: PLC0415

    app = FastAPI()
    app.include_router(build_active_task_router(None))
    for raw in ("%C2%A0", "%E2%80%87", "%E2%80%AF"):
        resp = TestClient(app).get(f"/v1/current_active_tasks?agentId={raw}")
        assert resp.status_code == 404, (raw, resp.status_code, resp.text)


def test_boolean_query_values_are_sent_lowercase_like_java() -> None:
    """照 Java `String.valueOf`：布尔查询值写 `true`/`false`，不是 Python 的 `True`/`False`。"""
    from agent_runtime.adapters.outbound.versatile.client import _with_query_params  # noqa: PLC0415

    assert _with_query_params("http://x/run", {"enabled": True, "disabled": False, "n": 3}) == (
        "http://x/run?enabled=true&disabled=false&n=3"
    )


#: 由 JDK 17.0.21 加 Jackson 2.21.5 生成（2026-10-30）：把下面的 JSON 按 `Map<String, Object>` 解出，
#: 逐值取 `String.valueOf`——与 `VersatileRequestExtractor.extract` 处理 `metadata.query` 的写法相同。
_JAVA_QUERY_FIXTURE = """
{
 "ids": [
  "a",
  "b"
 ],
 "filter": {
  "active": true
 },
 "n": 1e+20,
 "i": 7,
 "f": 7.0,
 "small": 0.1,
 "tiny": 0.0001,
 "edge": 10000000.0,
 "edge_lo": 0.001,
 "big": 12345678901234567890,
 "neg0": -0.0,
 "nul": null,
 "t": true,
 "s": "x y",
 "nested": {
  "k": [
   1,
   2.5,
   {
    "z": null
   }
  ],
  "m": {
   "p": "q r"
  }
 },
 "empty_list": [],
 "empty_map": {},
 "half": 0.5,
 "exp_neg": 1.5e-10,
 "exp_pos": 123456789.0,
 "int_big": 9007199254740993,
 "neg": -3,
 "negf": -2.75,
 "longmax": 9223372036854775807,
 "over_long": 9223372036854775808,
 "str_list": [
  "x y",
  "z"
 ],
 "bools": [
  true,
  false
 ],
 "sci_int": 100000.0,
 "one": 1.0,
 "third": 0.3333333333333333,
 "big_f": 123456789012.0,
 "min_sub": 5e-324,
 "maxd": 1.7976931348623157e+308,
 "min_sub_neg": -5e-324
}
"""
_JAVA_QUERY_VALUE_OF: "dict[str, str | None]" = {'ids': '[a, b]',
 'filter': '{active=true}',
 'n': '1.0E20',
 'i': '7',
 'f': '7.0',
 'small': '0.1',
 'tiny': '1.0E-4',
 'edge': '1.0E7',
 'edge_lo': '0.001',
 'big': '12345678901234567890',
 'neg0': '-0.0',
 'nul': None,
 't': 'true',
 's': 'x y',
 'nested': '{k=[1, 2.5, {z=null}], m={p=q r}}',
 'empty_list': '[]',
 'empty_map': '{}',
 'half': '0.5',
 'exp_neg': '1.5E-10',
 'exp_pos': '1.23456789E8',
 'int_big': '9007199254740993',
 'neg': '-3',
 'negf': '-2.75',
 'longmax': '9223372036854775807',
 'over_long': '9223372036854775808',
 'str_list': '[x y, z]',
 'bools': '[true, false]',
 'sci_int': '100000.0',
 'one': '1.0',
 'third': '0.3333333333333333',
 'big_f': '1.23456789012E11',
 'min_sub': '4.9E-324',
 'maxd': '1.7976931348623157E308',
 'min_sub_neg': '-4.9E-324'}


def test_query_values_stringify_like_java_string_value_of() -> None:
    """列表、映射、浮点、空值、嵌套：Python 侧的字符串化与 JDK 对拍表逐键相等。"""
    import json as _json  # noqa: PLC0415

    from agent_runtime.adapters.outbound.versatile.client import _java_str  # noqa: PLC0415

    values = _json.loads(_JAVA_QUERY_FIXTURE)
    assert set(values) == set(_JAVA_QUERY_VALUE_OF)
    got = {k: (None if v is None else _java_str(v)) for k, v in values.items()}
    assert got == _JAVA_QUERY_VALUE_OF


def test_list_and_map_query_values_go_out_in_java_form() -> None:
    """走 `_with_query_params` 的整条出站地址：`ids=[a, b]`、`filter={active=true}`、`n=1.0E20`，空值跳过。"""
    from agent_runtime.adapters.outbound.versatile.client import _with_query_params  # noqa: PLC0415

    url = _with_query_params(
        "http://remote.test/run/c?type=controller&workspace_id=1",
        {"ids": ["a", "b"], "filter": {"active": True}, "n": 1e20, "gone": None},
    )
    assert url == (
        "http://remote.test/run/c?type=controller&workspace_id=1"
        "&ids=%5Ba%2C+b%5D&filter=%7Bactive%3Dtrue%7D&n=1.0E20"
    )


def test_temp_pem_closes_the_descriptor_when_fdopen_fails(
    tmp_path: pathlib.Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    """`fdopen` 失败时 `mkstemp` 交出的描述符要关掉、临时文件要删掉（镜像检视 2026-10-30：此前描述符挂着指向已删文件）。

    走公开入口 `build_ssl_context`：PKCS12 信任库转临时 PEM 那一步经 `_temp_pem`。
    """
    import tempfile as _tempfile  # noqa: PLC0415

    from agent_runtime.adapters.outbound.security import ssl_context  # noqa: PLC0415
    from agent_runtime.adapters.outbound.security.tls_material import TlsMaterial  # noqa: PLC0415
    from agent_runtime.ports.secret import SecretValue  # noqa: PLC0415

    seen: dict[str, Any] = {}
    real_mkstemp = _tempfile.mkstemp

    def _mkstemp(*args: Any, **kwargs: Any) -> "tuple[int, str]":
        seen["temp"] = real_mkstemp(*args, **kwargs)
        return seen["temp"]

    def _fdopen(*_args: Any, **_kwargs: Any) -> Any:
        raise OSError(12, "injected fdopen allocation failure")

    monkeypatch.setattr(ssl_context.tempfile, "mkstemp", _mkstemp)
    monkeypatch.setattr(ssl_context.os, "fdopen", _fdopen)
    material = TlsMaterial(
        key_store_location="", key_store_password=SecretValue.of(""), key_store_type="",
        trust_store_location=str(_p12_truststore(tmp_path)), trust_store_password=SecretValue.of(""),
        trust_store_type="PKCS12", enabled_protocols=("TLSv1.2", "TLSv1.3"), verify_hostname=True,
    )
    with pytest.raises(OSError, match="injected fdopen"):
        ssl_context.build_ssl_context("peer", material)
    fd, path = seen["temp"]
    with pytest.raises(OSError):
        os.fstat(fd)
    assert not pathlib.Path(path).exists()


@pytest.mark.parametrize(
    ("value", "java17"),
    [
        (-8.210298411778232e18, "-8.2102984117782323E18"),
        (-3.360102017316617e18, "-3.3601020173166172E18"),
        (5.32779953140362e17, "5.3277995314036198E17"),
    ],
)
def test_float_query_values_use_java_17_digits_not_the_shortest_repr(value: float, java17: str) -> None:
    """上游跑在 JDK 17：`Double.toString` 对这类值多打一位有效数字，Python 的最短表示（`repr`）给不出。

    期望由 JDK 17.0.21 的 `String.valueOf` 取得（2026-10-30）。
    """
    from agent_runtime.adapters.outbound.versatile.client import _java_str  # noqa: PLC0415

    assert _java_str(value) == java17
    assert _java_str(value) != repr(value).replace("e+", "E")


# ───────────── 镜像检视 2026-10-30：数据库档存储下 REST 起轮要接上等待输入的 Task ─────────────

class _DictKv:
    """`KvNamespace` 的字典替身：数据库档存储只认 `get`／`put`／`delete`／`namespace` 这四个面。"""

    def __init__(self) -> None:
        self.rows: dict[str, dict[str, Any]] = {}

    @staticmethod
    def namespace() -> str:
        return "task"

    async def get(self, key: str) -> "dict[str, Any] | None":
        return self.rows.get(key)

    async def put(self, key: str, value: dict[str, Any], **_: Any) -> None:  # noqa: ANN401
        self.rows[key] = value

    async def delete(self, key: str) -> None:
        self.rows.pop(key, None)


def test_a_turn_on_the_db_task_store_continues_the_waiting_task() -> None:
    """数据库档声明不能按会话列举（`list` 恒返回空页）：起轮要退回进程内表接上等待输入的 Task，不另起一个。

    期望值取上游 `CustomRestA2ATaskResolver.resolveTaskId`：会话里唯一活跃且要求输入的 Task 被续接。
    镜像检视 2026-10-30 实测（!972 合入后）：数据库档的空页被当成「该会话没有任务」，第二轮新建父任务，
    远端追问的续接丢失、远端 Task 停在要求输入。
    """
    from agent_runtime.adapters.inbound.a2a.task_store_db import DbTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding  # noqa: PLC0415
    from agent_runtime.domain.result import QueryChunk  # noqa: PLC0415

    kv = _DictKv()
    binding = RestTaskBinding(DbTaskStore(kv), call_context=system_call_context())  # type: ignore[arg-type]

    async def _two_turns() -> tuple[str, str]:
        first = await binding.begin_turn("conv-db")
        await binding.remember_interrupt(
            "conv-db", QueryChunk.of_interrupt(content="请提供卡号", interaction_id="anchor-db")
        )
        second = await binding.begin_turn("conv-db")
        return first, second

    first, second = asyncio.run(_two_turns())
    assert second == first, f"第二轮应接上等待输入的 Task {first}，实另起了 {second}"
    assert list(kv.rows) == [first], f"存储里应只有那一个 Task，实有 {sorted(kv.rows)}"


def _db_binding() -> "tuple[Any, _DictKv]":
    from agent_runtime.adapters.inbound.a2a.task_store_db import DbTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding  # noqa: PLC0415

    kv = _DictKv()
    return RestTaskBinding(DbTaskStore(kv), call_context=system_call_context()), kv  # type: ignore[arg-type]


def test_a_busy_conversation_on_the_db_task_store_is_still_busy_after_a_continuation_query() -> None:
    """路由在起轮前先查续接资格（`recovery_point`、`permission_pending`）：读到工作中的 Task 不得把索引删掉，
    否则数据库档（没有会话索引）下的下一轮把正忙的会话判成空会话、另起一个 Task 并发执行。

    期望值取上游 `CustomRestA2ATaskResolver.resolveTaskId`：会话里唯一活跃且工作中的 Task 回 409 `conversation_busy`。
    全量检视 2026-10-30 实测：第二轮 HTTP 200、处理器被再次调用、第一份 Task 停在 WORKING。
    """
    from agent_runtime.adapters.inbound.rest.task_binding import (
        ConversationTaskConflict,  # noqa: PLC0415
    )

    binding, kv = _db_binding()

    async def _turns() -> str:
        first = await binding.begin_turn("conv-busy")
        assert await binding.recovery_point("conv-busy") is None
        assert await binding.permission_pending("conv-busy") == {}
        try:
            second = await binding.begin_turn("conv-busy")
        except ConversationTaskConflict as exc:
            return exc.code
        return f"另起了 {second}（第一轮 {first}）"

    assert asyncio.run(_turns()) == "conversation_busy"
    assert len(kv.rows) == 1, f"存储里应只有那一个 Task，实有 {sorted(kv.rows)}"


def test_cancel_on_the_db_task_store_reaches_the_working_task_after_a_pending_query() -> None:
    """取消端点先读权限待定再取消：读到工作中的 Task 不得删索引，否则数据库档下取消找不到 Task、外置状态停在 WORKING。

    期望值取 DFX-003b §4.2.5「任务绑定件把 Task 推到 `CANCELED`」。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_CANCELED, Task  # noqa: PLC0415

    binding, kv = _db_binding()

    async def _cancel() -> int:
        task_id = await binding.begin_turn("conv-cancel")
        await binding.permission_pending("conv-cancel")
        await binding.cancel("conv-cancel")
        task = Task()
        task.ParseFromString(base64.b64decode(kv.rows[task_id]["task_blob"]))
        return task.status.state

    assert asyncio.run(_cancel()) == TASK_STATE_CANCELED


# ───────────── 镜像检视 2026-10-30：起轮后活跃任务登记失败不得让会话永远「正忙」 ─────────────

class _FlakyActiveTaskQuery:
    """活跃任务登记替身：第一次登记抛连接错误（模拟缓存抖动），之后正常。"""

    def __init__(self) -> None:
        self.working_calls = 0
        self.released: list[str] = []

    async def on_task_working(self, correlation_id: str, *, task_id: str, conversation_id: str, **_: Any) -> None:
        self.working_calls += 1
        if self.working_calls == 1:
            raise ConnectionError("cache down")

    async def on_task_released(self, correlation_id: str) -> None:
        self.released.append(correlation_id)

    async def snapshot(self) -> Any:
        return SimpleNamespace(current_active_tasks=0, tasks=[])


def test_a_failed_registration_after_begin_turn_does_not_leave_the_conversation_busy() -> None:
    """起轮把 Task 推到 WORKING 之后活跃任务登记抛错：Task 要被结算成失败，下一轮正常执行、不回 409。

    期望值取详设 022b §4.5「同一会话上已有一轮在处理时……回 409 conversation_busy」的反面：这一轮没有在处理
    （处理器一次都没执行）。镜像检视 2026-10-30 实测：第一次 500 之后同会话持续 409，Task 始终 WORKING。
    """
    import httpx  # noqa: PLC0415
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        TASK_STATE_FAILED,
        TASK_STATE_WORKING,
        ListTasksRequest,
    )

    from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel  # noqa: PLC0415
    from agent_runtime.bootstrap.rest_app import create_rest_app  # noqa: PLC0415
    from agent_runtime.tests.doubles import ConformingCache, ConformingHandler  # noqa: PLC0415

    handler = ConformingHandler()
    store = RedisTaskStore(ConformingCache())
    tracker = _FlakyActiveTaskQuery()
    app = create_rest_app(handler, channel=MobileBankChannel(), task_store=store, active_task_query=tracker)
    path = "/v1/p1/agents/agent-x/conversations/conv-flaky"

    async def go() -> tuple[int, int, list[int]]:
        transport = httpx.ASGITransport(app=app, raise_app_exceptions=False)
        async with httpx.AsyncClient(transport=transport, base_url="https://h") as client:
            first = await client.post(path, json={"input": {"query": "one"}, "stream": False})
            second = await client.post(path, json={"input": {"query": "two"}, "stream": False})
        listed = await store.list(ListTasksRequest(context_id="conv-flaky"), system_call_context())
        states = [t.status.state for t in listed.tasks]
        return first.status_code, second.status_code, states

    first, second, states = asyncio.run(go())
    assert first == 500, f"第一轮登记抛错应 500，实得 {first}"
    assert second == 200, f"第二轮应正常执行回 200，实得 {second}（会话被判成永远正忙）"
    assert TASK_STATE_WORKING not in states, f"登记失败那一轮的 Task 不得停在 WORKING，实为 {states}"
    assert TASK_STATE_FAILED in states, f"登记失败那一轮的 Task 应结算为 FAILED，实为 {states}"


def test_failed_start_compensation_settles_only_the_task_this_turn_began() -> None:
    """补偿只结算本轮起的 Task：同会话在本轮登记停住期间已取消、再起了新一轮时，新一轮的 Task 不得被写成失败。

    期望值取详设 022b §4.5「入口把本轮已推到工作中的 Task 结算成失败」——是本轮的，不是会话当前的。
    全量检视 2026-10-30 实测：按会话重选会把正在执行的新一轮从 WORKING 写成 FAILED。
    """
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        TASK_STATE_CANCELED,
        TASK_STATE_FAILED,
        TASK_STATE_WORKING,
    )

    from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.router import _settle_failed_start  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding  # noqa: PLC0415
    from agent_runtime.tests.doubles import ConformingCache  # noqa: PLC0415

    store = RedisTaskStore(ConformingCache())
    binding = RestTaskBinding(store, call_context=system_call_context())

    async def go() -> tuple[int, int]:
        a = await binding.begin_turn("conv-two")          # 请求 A 起轮，停在登记阶段
        await binding.cancel("conv-two")                  # 取消把 A 写成 CANCELED
        b = await binding.begin_turn("conv-two")          # 请求 B 在同会话起新一轮
        await _settle_failed_start(binding, "conv-two", a)  # A 的登记抛错，走补偿
        ctx = system_call_context()
        ta, tb = await store.get(a, ctx), await store.get(b, ctx)
        assert ta is not None and tb is not None, "前提：两个 Task 都在存储里"
        return ta.status.state, tb.status.state

    state_a, state_b = asyncio.run(go())
    assert state_a == TASK_STATE_CANCELED, f"A 应保持 CANCELED，实为 {state_a}"
    assert state_b == TASK_STATE_WORKING, f"正在执行的 B 不得被补偿写成失败，实为 {state_b}（FAILED={TASK_STATE_FAILED}）"


def test_failed_start_compensation_cancelled_midway_still_releases_the_slot() -> None:
    """补偿结算途中请求被取消：额度与登记仍要归还（DFX-002b §4.5「异常终止、超时或被取消必须释放、不得泄漏」），
    且结算本身不被撕成半截（Task 不得留在 WORKING）。

    全量检视 2026-10-30 实测：补偿被取消后 on_task_released 与 admission.release 都没执行，上限 1 时下一请求 503。
    """
    import httpx  # noqa: PLC0415
    from a2a.types.a2a_pb2 import TASK_STATE_WORKING, ListTasksRequest  # noqa: PLC0415

    from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel  # noqa: PLC0415
    from agent_runtime.bootstrap.rest_app import create_rest_app  # noqa: PLC0415
    from agent_runtime.tests.doubles import ConformingCache, ConformingHandler  # noqa: PLC0415

    class _CancelDuringCompensation(_FlakyActiveTaskQuery):
        """登记抛错后、补偿读存储那一刻取消请求任务。"""

        async def on_task_working(self, correlation_id: str, *, task_id: str, conversation_id: str, **_: Any) -> None:
            self.working_calls += 1
            if self.working_calls == 1:
                asyncio.current_task().cancel()  # type: ignore[union-attr]
                raise ConnectionError("cache down")

    class _Admission:
        def __init__(self) -> None:
            self.released: list[str] = []
            self.max_concurrent_tasks = 1

        async def try_acquire(self, task_id: str) -> "str | None":
            return "slot-1"

        async def release(self, acquired: str) -> None:
            self.released.append(acquired)

    handler = ConformingHandler()
    store = RedisTaskStore(ConformingCache())
    tracker = _CancelDuringCompensation()
    admission = _Admission()
    app = create_rest_app(handler, channel=MobileBankChannel(), task_store=store,
                          active_task_query=tracker, admission=admission)  # type: ignore[arg-type]
    path = "/v1/p1/agents/agent-x/conversations/conv-cancel-comp"

    async def go() -> list[int]:
        transport = httpx.ASGITransport(app=app, raise_app_exceptions=False)
        async with httpx.AsyncClient(transport=transport, base_url="https://h") as client:
            try:
                await client.post(path, json={"input": {"query": "one"}, "stream": False})
            except BaseException:  # noqa: BLE001  取消或 500 都不是本判据看的
                pass
        listed = await store.list(ListTasksRequest(context_id="conv-cancel-comp"), system_call_context())
        return [t.status.state for t in listed.tasks]

    states = asyncio.run(go())
    assert admission.released == ["slot-1"], f"补偿被取消后额度仍须归还，实际归还 {admission.released}"
    assert tracker.released, "补偿被取消后活跃任务登记仍须解除"
    assert TASK_STATE_WORKING not in states, f"结算不得被撕成半截、Task 不得留在 WORKING，实为 {states}"


def test_failed_start_compensation_propagates_cancel_only_after_the_task_is_settled() -> None:
    """补偿结算正在写存储时请求被取消：取消要等结算写完才传播，传播时 Task 已是 FAILED（不留重试回 409 的窗口）。

    期望值取详设 022b §4.5「结算不被取消打断（取消在结算完成后传播）」。全量检视 2026-10-30 实测：只靠 `shield` 时
    取消立即传播、结算在后台写，写完前同会话重试回 409。存储的保存在 FAILED 那一步挂住，取消后放行，看取消是否先到。
    """
    from a2a.types.a2a_pb2 import TASK_STATE_FAILED  # noqa: PLC0415

    from agent_runtime.adapters.inbound.a2a.task_store import RedisTaskStore  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.router import _settle_failed_start  # noqa: PLC0415
    from agent_runtime.adapters.inbound.rest.task_binding import RestTaskBinding  # noqa: PLC0415
    from agent_runtime.tests.doubles import ConformingCache  # noqa: PLC0415

    class _SlowFailedSave(RedisTaskStore):
        def __init__(self) -> None:
            super().__init__(ConformingCache())
            self.waiting = asyncio.Event()
            self.gate = asyncio.Event()

        async def save(self, task: Any, context: Any = None) -> None:  # noqa: ANN401
            if task.status.state == TASK_STATE_FAILED:
                self.waiting.set()
                await self.gate.wait()
            await super().save(task, context)

    async def go() -> tuple[bool, int]:
        store = _SlowFailedSave()
        binding = RestTaskBinding(store, call_context=system_call_context())
        task_id = await binding.begin_turn("conv-slow")
        comp = asyncio.ensure_future(_settle_failed_start(binding, "conv-slow", task_id))
        await store.waiting.wait()
        comp.cancel()
        for _ in range(5):
            await asyncio.sleep(0)
        propagated_early = comp.done()
        store.gate.set()
        try:
            await comp
        except asyncio.CancelledError:
            pass
        task = await store.get(task_id, system_call_context())
        assert task is not None, "前提：Task 在存储里"
        return propagated_early, task.status.state

    propagated_early, state = asyncio.run(go())
    assert not propagated_early, "取消在结算写完之前就传播了：这段时间里同会话重试会回 409"
    assert state == TASK_STATE_FAILED, f"取消传播后 Task 应已是 FAILED，实为 {state}"
