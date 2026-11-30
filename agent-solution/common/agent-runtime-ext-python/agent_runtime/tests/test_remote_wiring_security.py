# coding: utf-8
"""装配层安全件端到端（Feat-Func-043b M5 批次②：T24–T26、T65/T66/T68）。

判据（详设 §12.2 同名行）：
- T24/T25：同步装配阶段的 E22/E23 在构建应用时同步抛出（不受 init_fail_fast
  影响），`build_remote_coordinator` 直调入口同点成立；未启用目标 TLS 的对照
  与引入前相同。会话请求头模式（E17）只在 `build_remote_batch_runner_with_init`
  侧断言：协调件直调入口的 `remote_invocation` 形参不传时取缺省模式（缺省过
  E17），装配好的宿主路径不直调协调件，E17 的可达入口即 with_init。
- T26：http 发现基址＋https Card 调用地址→装配成功、目标可用（与上游一致）；
  Card 选出调用地址为 http 的目标 TLS 端点→初始化钩子抛 tls_config/http_target
  （E24，不降级明文）；仅注入认证扩展且 Card 地址为 http→记「若扩展返回非空
  材料……」WARNING、不失败。
- T65：无 tls、无扩展、端点数 N 的装配——每个端点的客户端由共享工厂创建、
  共享客户端对象不变、无专属客户端；业务请求头集合与引入前基线逐字相等；
  证书失败（未配置 tls 的 https 端点）的文案与重发次数同引入前基线（拉卡
  单次通过、目录降级、调用零投递）。
- T66：两个装配函数不传 security 时签名缺省与行为同引入前基线。
- T68：旧配置文件（无 tls、无 security 段）绑定结果与引入前相同；本特性新增
  的 ports/ 与 security/ 文件不含监听套接字或服务器启动代码（静态检索，
  分母=检索文件数）。
"""

from __future__ import annotations

import asyncio
import dataclasses
import http.server
import inspect
import json
import re
import threading
from pathlib import Path
from typing import Any

import httpx
import pytest
from a2a.client.errors import AgentCardResolutionError

from agent_runtime.adapters.outbound.remote.config import (  # noqa: E402
    RemoteAgentConfig,
    RemoteEndpoint,
)
from agent_runtime.adapters.outbound.security.outbound_security import (  # noqa: E402
    OutboundSecurity,
)
from agent_runtime.adapters.outbound.security.secured_client import (  # noqa: E402
    SecuredA2AClient,
)
from agent_runtime.adapters.outbound.security.tls_material import TlsConfigError  # noqa: E402
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource, SourceKind
from agent_runtime.bootstrap.config.runtime_config import (
    A2AConfig,
    RemoteEndpointConfig,
    RemoteInvocationConfig,
    RuntimeConfig,
)
from agent_runtime.bootstrap.errors import ConfigError
from agent_runtime.bootstrap.lifespan import runtime_lifespan  # noqa: E402
from agent_runtime.bootstrap.readiness import RuntimeReadiness  # noqa: E402
from agent_runtime.bootstrap.remote_wiring import (
    build_remote_batch_runner_with_init,
    build_remote_coordinator,
)
from agent_runtime.ports.external_auth import AuthMaterial, ExternalTargetRef
from agent_runtime.ports.outbound_security import (  # noqa: E402
    GlobalTlsSettings,
    OutboundSecurityError,
    TlsSettings,
)
from agent_runtime.ports.secret import SecretValue
from agent_runtime.tests.doubles import ConformingHandler  # noqa: E402
from agent_runtime.tests.test_tls_context import _key, _self_signed  # noqa: E402

# ────────────────────────── 桩 ──────────────────────────


def _tls(**kw: Any) -> TlsSettings:
    base: dict[str, Any] = dict(
        enabled=True,
        ref="inline",
        key_store="",
        key_store_password=SecretValue.of(""),
        key_store_type="",
        trust_store="",
        trust_store_password=SecretValue.of(""),
        trust_store_type="PKCS12",
        enabled_protocols=("TLSv1.2", "TLSv1.3"),
        verify_hostname=True,
    )
    base.update(kw)
    return TlsSettings(**base)


@pytest.fixture()
def ca_pem(tmp_path) -> Path:
    key = _key()
    cert = _self_signed(key, "TestCA", is_ca=True)
    from cryptography.hazmat.primitives import serialization  # noqa: PLC0415

    path = tmp_path / "ca.pem"
    path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return path


def _trust_only(ca_pem: Path) -> TlsSettings:
    return _tls(trust_store=str(ca_pem), trust_store_type="PEM")


def _endpoints_cfg(*eps) -> RuntimeConfig:
    ri = RemoteInvocationConfig(endpoints=tuple(eps))
    return dataclasses.replace(RuntimeConfig(), a2a=A2AConfig(remote_invocation=ri))


class _CardServer:
    """回环 HTTP 服务器（独立线程）。

    GET 任意路径回固定 Card JSON（两个 Card 路径同内容：协调件的
    ``RemoteCardResolver`` 试 ``<基址>/a2a/.well-known/agent-card.json`` 与
    ``<基址>/.well-known/agent-card.json``，协议库 ``A2ACardResolver`` 只试后者）；
    ``card_only_path`` 设定时仅该路径回 Card、其余 GET 404（T100 的
    「Card 只在 /a2a 前缀」布局）；POST 记录请求头并按 JSON-RPC 请求的 id
    回有效信封——SendMessage/SendStreamingMessage 回 ``result.task``
    （协议库按 SendMessageResponse/StreamResponse 解析，未知字段报错），
    GetTask/CancelTask 回 Task 本体（RPC 方法名记在 ``post_methods``；
    ``close_after_post`` 时收完请求体直接断连——首投重发场景）。
    """

    def __init__(
        self, card: dict, *, close_after_post: bool = False, card_only_path: str | None = None
    ) -> None:
        self.card = card
        self.close_after_post = close_after_post
        self.card_only_path = card_only_path
        self.post_status = 200  # 业务 POST 回的状态码（T62：401/403 线上形态）
        self.get_count = 0
        self.post_count = 0
        self.post_headers: list[dict] = []
        self.post_methods: list[str | None] = []
        self.post_paths: list[str] = []
        self.post_bodies: list[bytes] = []
        self.get_headers: list[dict] = []
        self.lock = threading.Lock()

        outer = self

        class _Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args) -> None:  # noqa: ANN002
                pass

            def _reply(self, body: bytes, status: int = 200) -> None:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_get(self) -> None:
                with outer.lock:
                    outer.get_count += 1
                    outer.get_headers.append({k.lower(): v for k, v in self.headers.items()})
                if outer.card_only_path is not None and self.path != outer.card_only_path:
                    self.send_response(404)
                    self.end_headers()
                    return
                self._reply(json.dumps(outer.card).encode("utf-8"))

            def do_post(self) -> None:
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                with outer.lock:
                    outer.post_count += 1
                    outer.post_headers.append({k.lower(): v for k, v in self.headers.items()})
                    outer.post_paths.append(self.path)
                    outer.post_bodies.append(raw)
                with outer.lock:
                    outer.post_methods.append(None)
                if outer.close_after_post:
                    return  # 收完请求体不回应、直接断连
                request_id = None
                rpc_method = None
                try:
                    _rpc = json.loads(raw)
                    request_id = _rpc.get("id")
                    rpc_method = _rpc.get("method")
                except (ValueError, AttributeError):
                    pass
                with outer.lock:
                    if outer.post_methods:
                        outer.post_methods[-1] = rpc_method
                if rpc_method in ("SendMessage", "SendStreamingMessage"):
                    result: dict = {
                        "task": {"id": "t1", "status": {"state": "TASK_STATE_COMPLETED"}}
                    }
                elif rpc_method == "SubscribeToTask":
                    # 订阅回 StreamResponse（协议库按 statusUpdate 解析）
                    result = {
                        "statusUpdate": {
                            "taskId": "t1",
                            "status": {"state": "TASK_STATE_COMPLETED"},
                        }
                    }
                else:
                    result = {"id": "t1", "status": {"state": "TASK_STATE_COMPLETED"}}
                body = json.dumps({"jsonrpc": "2.0", "id": request_id, "result": result}).encode(
                    "utf-8"
                )
                self._reply(body, outer.post_status)

            # 标准库 BaseHTTPRequestHandler 按 "do_" + 请求方法名（大写）取处理方法，
            # 入口名 do_GET / do_POST 由标准库规定；实现按命名规范写，再绑到入口名上。
            do_GET = do_get
            do_POST = do_post

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Handler)
        self.port = self.httpd.server_address[1]
        self.url = f"http://127.0.0.1:{self.port}"
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()


def _card(url: str, *, streaming: bool = False) -> dict:
    card: dict = {
        "name": "stub",
        "description": "stub agent",
        "skills": [{"id": "s1", "name": "skill", "description": "d"}],
        "supportedInterfaces": [
            {"url": url, "protocolBinding": "JSONRPC", "protocolVersion": "1.0"}
        ],
    }
    if streaming:
        card["capabilities"] = {"streaming": True}
    return card


class _Auth:
    """同步认证扩展桩：返回一个非空材料。"""

    def __init__(self) -> None:
        self.calls: list[ExternalTargetRef] = []

    def authenticate(self, target: ExternalTargetRef) -> AuthMaterial:
        self.calls.append(target)
        return AuthMaterial(headers={"X-Stub-Token": "stub"})


def _shared_client(**kw) -> httpx.AsyncClient:
    kw.setdefault("timeout", httpx.Timeout(10.0))
    #: 不读系统代理环境变量：有代理的机器上回环请求会经代理协商成 HTTP/1.0，基线头集合误报（测试团队 FEAT-043b 草稿 03）
    kw.setdefault("trust_env", False)
    return httpx.AsyncClient(**kw)


# ────────────────────────── T24：E22 同步拒跑 ──────────────────────────


def test_t24_tls_enabled_without_security_fails_sync_with_init(ca_pem) -> None:
    """有端点 tls.enabled=true 而 security=None → 构建应用时同步抛 E22，不进入初始化钩子。"""
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(agent_id="t43", url="http://127.0.0.1:19901", tls=_trust_only(ca_pem))
    )
    client = _shared_client()
    try:
        with pytest.raises(ConfigError) as excinfo:
            build_remote_batch_runner_with_init(
                cfg, httpx_client=client, task_store=None, task_factory=object
            )
        assert "tls_config/security_missing" in str(excinfo.value)
        assert "t43" in str(excinfo.value)
        assert isinstance(excinfo.value.__cause__, TlsConfigError)
    finally:
        asyncio.run(client.aclose())


def test_t24_plain_endpoints_without_security_assemble_as_baseline() -> None:
    """对照：所有端点无 tls 且 security=None → 与引入前相同（同步段不抛、初始化钩子跑完不抛）。

    目标可用/客户端形态的可观测半由 ``test_t65_*`` 经协调件直调承担（协调件装配
    即初始化钩子体：``build_remote_batch_runner_with_init`` 的钩子对同一安全件参数
    调的就是它，见其文档串）。
    """
    server = _CardServer(_card("http://127.0.0.1:1"))
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(agent_id="a1", url=server.url),
        RemoteEndpointConfig(agent_id="a2", url=server.url),
    )
    client = _shared_client()

    async def go():
        try:
            runner, init = build_remote_batch_runner_with_init(
                cfg, httpx_client=client, task_store=None, task_factory=object
            )
            assert runner is not None and init is not None
            await init()
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server.close()


def test_t24_coordinator_direct_entry_same_point_e22(ca_pem) -> None:
    """`build_remote_coordinator` 直调入口同点成立（E22 在函数顶部同步段）。"""
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="t43", url="http://127.0.0.1:19901", tls=_trust_only(ca_pem)),
        )
    )
    client = _shared_client()

    async def go():
        try:
            with pytest.raises(ConfigError) as excinfo:
                await build_remote_coordinator(config, httpx_client=client)
            assert "tls_config/security_missing" in str(excinfo.value)
            assert "t43" in str(excinfo.value)
        finally:
            await client.aclose()

    asyncio.run(go())


# ────────────────────────── T25：E23 发现基址重复 ──────────────────────────


def test_t25_same_discovery_url_with_tls_fails_sync_e23(ca_pem) -> None:
    """两个端点同发现基址、其一启用目标 TLS → 构建应用时同步抛 E23。

    传了 security（材料取值合法）：E22 先于 E23（validate_endpoints 次序①→③），
    不传则先撞 E22、到不了 E23。
    """
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(agent_id="t43", url="http://127.0.0.1:19902", tls=_trust_only(ca_pem)),
        RemoteEndpointConfig(agent_id="t44", url="http://127.0.0.1:19902"),
    )
    client = _shared_client()
    try:
        with pytest.raises(ConfigError) as excinfo:
            build_remote_batch_runner_with_init(
                cfg,
                httpx_client=client,
                task_store=None,
                task_factory=object,
                security=OutboundSecurity(global_tls=GlobalTlsSettings()),
            )
        assert "tls_config/duplicate_url" in str(excinfo.value)
    finally:
        asyncio.run(client.aclose())


def test_t25_same_url_plain_endpoints_unchanged() -> None:
    """对照：同发现基址的两个明文端点 → 现行行为（后配者覆盖前配者）不变。"""
    server = _CardServer(_card("http://127.0.0.1:1"))
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="b1", url=server.url),
            RemoteEndpoint(agent_id="b2", url=server.url),
        )
    )
    client = _shared_client()

    async def go():
        try:
            return await build_remote_coordinator(config, httpx_client=client)
        finally:
            await client.aclose()

    try:
        coordinator, _directory = asyncio.run(go())
    finally:
        server.close()
    assert coordinator.directory.get("b1").available  # noqa: SLF001
    assert coordinator.directory.get("b2").available  # noqa: SLF001


# ────────────────────────── T26：Card 选出地址的协议检查 ──────────────────────────


def test_t26_http_discovery_base_https_card_target_available(ca_pem) -> None:
    """http 发现基址＋https Card 调用地址 → 装配成功、目标可用（与上游一致）。

    经协调件直调（初始化钩子体）：发现基址协议不查（判断 12），https 调用地址
    过 E24，目标可用且经专属客户端的协议库工厂建代理。同档失败形态（E24 等）
    由本体异常原样传播、装配层不二次翻译（见本文件 T26b 文档串）。
    """
    server = _CardServer(_card("https://127.0.0.1:19903"))
    config = RemoteAgentConfig(
        endpoints=(RemoteEndpoint(agent_id="t43", url=server.url, tls=_trust_only(ca_pem)),)
    )
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    client = _shared_client()

    async def go():
        try:
            return await build_remote_coordinator(config, httpx_client=client, security=security)
        finally:
            await client.aclose()

    try:
        coordinator, _directory = asyncio.run(go())
    finally:
        server.close()
        asyncio.run(security.aclose())
    assert coordinator.directory.get("t43").available  # noqa: SLF001
    wrapped = coordinator.client_factory(server.url)  # noqa: SLF001
    assert isinstance(wrapped.client, SecuredA2AClient)  # noqa: SLF001


def test_t26_http_card_address_on_tls_target_raises_e24_in_init(ca_pem) -> None:
    """Card 选出调用地址为 http 的目标 TLS 端点 → 初始化钩子抛 tls_config/http_target。

    异常形态按详设 §6.3 第③档：错误从初始化钩子抛出（是否使进程启动失败取决于
    框架 init_fail_fast），本体异常为端口层 `OutboundSecurityError`（机器分支用
    kind/code 属性）；**装配层不二次翻译**（2026-10-21 顾问裁定：与同档
    register_target 失败（E06–E08）的现行传播形态一致，翻译成 ConfigError 反而
    使同一档出现两种异常）。
    """
    server = _CardServer(_card("http://127.0.0.1:19904"))
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(agent_id="t43", url=server.url, tls=_trust_only(ca_pem))
    )
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    client = _shared_client()

    async def go():
        try:
            runner, init = build_remote_batch_runner_with_init(
                cfg,
                httpx_client=client,
                task_store=None,
                task_factory=object,
                security=security,
            )
            with pytest.raises(OutboundSecurityError) as excinfo:
                await init()
            assert excinfo.value.code == "tls_config/http_target"
            assert excinfo.value.target_id == "t43"
            assert "须为 https" in str(excinfo.value)
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server.close()
        asyncio.run(security.aclose())


def test_t26_auth_only_http_card_logs_warning_not_failure(caplog) -> None:
    """对照：仅注入认证扩展、Card 调用地址 http → 记 WARNING、不失败、目标可用。"""
    import logging  # noqa: PLC0415

    server = _CardServer(_card("http://127.0.0.1:19905"))
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t43", url=server.url),))
    security = OutboundSecurity(
        global_tls=GlobalTlsSettings(), authenticator=_Auth(), decryptor=None
    )
    client = _shared_client()

    async def go():
        try:
            return await build_remote_coordinator(config, httpx_client=client, security=security)
        finally:
            await client.aclose()

    try:
        with caplog.at_level(
            logging.WARNING,
            logger="agent_runtime.adapters.outbound.security.outbound_security",
        ):
            coordinator, _directory = asyncio.run(go())
    finally:
        server.close()
        asyncio.run(security.aclose())
    assert coordinator.directory.get("t43").available  # noqa: SLF001
    messages = [r.getMessage() for r in caplog.records if r.levelname == "WARNING"]
    assert any("若扩展返回非空材料" in m and "t43" in m for m in messages), messages


# ────────────────────────── T65：未接管 N 端点即不变 ──────────────────────────


def test_t65_untouched_endpoints_use_shared_factory_no_dedicated_client() -> None:
    """N 端点无 tls 无扩展：客户端由共享工厂创建、共享客户端对象不变、无专属客户端。

    经协调件直调（初始化钩子体）：不传 security，端点不被接管，客户端全部经
    共享工厂的 ``create_from_url`` 创建。
    """
    server = _CardServer(_card("http://127.0.0.1:1"))
    urls = [server.url, server.url]
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="n1", url=urls[0]),
            RemoteEndpoint(agent_id="n2", url=urls[1]),
        )
    )
    # 挂载点不读 httpx 私有结构，改看**路由行为**：给共享客户端预置一个挂载前缀，
    # 装配后再各发一次请求——落在前缀上的仍由挂载的传输件处理，其余仍走默认传输件。
    # 装配若新增挂载点，默认传输件那条会空；若删掉挂载点，前缀那条会空。
    mounted_calls: list[str] = []
    default_calls: list[str] = []

    def _mounted(request: httpx.Request) -> httpx.Response:
        mounted_calls.append(str(request.url))
        return httpx.Response(200, json={})

    real_transport = httpx.AsyncHTTPTransport()

    async def _default(request: httpx.Request) -> httpx.Response:
        # 记录后交给真实传输件：拉 Card 的请求必须真的打到本用例的卡服务器；
        # 只有探路用的合成地址就地应答（它不需要真的存在）。
        default_calls.append(str(request.url))
        if request.url.host == "elsewhere.example":
            return httpx.Response(200, json={})
        return await real_transport.handle_async_request(request)

    client = _shared_client(
        transport=httpx.MockTransport(_default),
        mounts={"https://mounted.example/": httpx.MockTransport(_mounted)},
    )
    # 共享客户端对象在装配前的形态：头集合快照。不预设“基线为空”：全量同进程下
    # 先跑的某个用例会设置代理环境变量，单文件跑则没有——判据是装配前后差集。
    before_headers = dict(client.headers)

    async def go():
        try:
            coordinator, _dir = await build_remote_coordinator(config, httpx_client=client)
            # 装配完成后、关客户端之前试路由：挂载前缀与默认传输件各走一次
            await client.get("https://mounted.example/ping")
            await client.get("https://elsewhere.example/ping")
            return coordinator, _dir
        finally:
            await client.aclose()

    try:
        coordinator, _directory = asyncio.run(go())
    finally:
        server.close()
    from a2a.client import Client  # noqa: PLC0415

    for url in urls:
        wrapped = coordinator.client_factory(url)  # noqa: SLF001
        underlying = wrapped.client  # noqa: SLF001
        assert isinstance(underlying, Client)
        assert not isinstance(underlying, SecuredA2AClient)
    # 共享客户端对象不变：本特性零新增。头集合唯一允许的差是 SDK 工厂自身的
    # `headers.setdefault("a2a-version", "1.0")`（`ClientFactory.__init__`，
    # 引入前基线装配同样触发、setdefault 幂等）——逐字钉，防止未来多/少一头。
    after_headers = dict(client.headers)
    added_headers = {k: v for k, v in after_headers.items() if k not in before_headers}
    removed_headers = {k for k in before_headers if k not in after_headers}
    assert added_headers == {"a2a-version": "1.0"} and not removed_headers

    assert mounted_calls == ["https://mounted.example/ping"]
    # 默认传输件那条：拉 Card 的请求也在里面，只挑探路那一条看
    assert [u for u in default_calls if u == "https://elsewhere.example/ping"] == [
        "https://elsewhere.example/ping"
    ]


def test_t65_wire_headers_match_baseline_verbatim() -> None:
    """业务请求头集合与引入前基线逐字相等（线上捕获、逐字钉）。"""
    server = _CardServer({})
    server.card = _card(server.url)  # 调用地址就是本服务器（头由线上 POST 捕获）
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="n1", url=server.url),))
    client = _shared_client()

    async def go():
        try:
            coordinator, _directory = await build_remote_coordinator(config, httpx_client=client)
            from a2a.types.a2a_pb2 import GetTaskRequest  # noqa: PLC0415

            wrapped = coordinator.client_factory(server.url)  # noqa: SLF001
            await wrapped.client.get_task(GetTaskRequest(id="t1"))  # noqa: SLF001
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server.close()
    assert server.post_count == 1
    headers = server.post_headers[0]
    # 逐字基线（2026-10-21 本机实测钉；httpx 0.28.1 裸 POST 缺省头＋SDK 工厂
    # setdefault 的 a2a-version，无本特性新增头；与 httpx 裸 POST 同法对照）。
    # **httpx 升级须同步改本基线**（UA 与缺省编码头随版本变）：
    expected = {
        "accept": "*/*",
        "accept-encoding": "gzip, deflate",
        "a2a-version": "1.0",
        "connection": "keep-alive",
        "content-length": headers["content-length"],
        "content-type": "application/json",
        "user-agent": "python-httpx/0.28.1",
    }
    assert {k: v for k, v in headers.items() if k != "host"} == expected


def test_t65_certificate_failure_untouched_wording_and_no_resend() -> None:
    """未配置 tls 的 https 端点（证书/协议失败）：拉卡单次通过、目录降级、

    调用零投递、文案与引入前基线相同。
    """
    server = _CardServer(_card("http://127.0.0.1:1"))
    https_url = f"https://127.0.0.1:{server.port}"
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="certfail", url=https_url),))
    client = _shared_client()

    async def go():
        try:
            coordinator, _directory = await build_remote_coordinator(config, httpx_client=client)
            chunks = [c async for c in coordinator.call("certfail", "hi")]
            return coordinator, chunks
        finally:
            await client.aclose()

    try:
        coordinator, chunks = asyncio.run(go())
    finally:
        server.close()
    assert not coordinator.directory.get("certfail").available  # noqa: SLF001
    assert len(chunks) == 1
    assert chunks[0].data.get("code") == "REMOTE_UNAVAILABLE"
    assert chunks[0].data.get("message") == "远端 certfail 不可用"
    # 零投递：证书失败发生在拉卡（启动初始化钩子），调用不产生任何业务 POST
    assert server.post_count == 0


def test_t65_first_delivery_resend_count_matches_baseline() -> None:
    """可重发传输故障的首投重发次数与引入前基线相同（首投＋3 次重发＝4 次投递）。"""
    server = _CardServer({})
    server.card = _card(server.url)
    server.close_after_post = True  # 收完请求体不回应、直接断连
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="n1", url=server.url),))
    client = _shared_client()

    async def go():
        try:
            coordinator, _directory = await build_remote_coordinator(config, httpx_client=client)
            chunks = [c async for c in coordinator.call("n1", "hi")]
            return chunks
        finally:
            await client.aclose()

    try:
        chunks = asyncio.run(go())
    finally:
        server.close()
    assert server.post_count == 4  # 首投 1＋重发 3（退避 0.2/0.4/0.8 秒）
    assert chunks and chunks[-1].data.get("code") == "REMOTE_UNAVAILABLE"


# ────────────────────────── T66：不传 security 同基线 ──────────────────────────


def test_t66_both_assembly_functions_security_defaults_to_none() -> None:
    """两个装配函数的 security 形参缺省 None（不传即引入前行为）。"""
    assert (
        inspect.signature(build_remote_batch_runner_with_init).parameters["security"].default
        is None
    )
    assert inspect.signature(build_remote_coordinator).parameters["security"].default is None


def test_t66_no_endpoints_returns_pair_of_nones() -> None:
    """未配置端点时 with_init 返回 (None, None)（引入前基线，既有判据同款）。"""
    client = _shared_client()
    try:
        runner, init = build_remote_batch_runner_with_init(
            RuntimeConfig(), httpx_client=client, task_store=None, task_factory=object
        )
        assert runner is None and init is None
    finally:
        asyncio.run(client.aclose())


# ────────────────────────── T68：旧配置绑定＋静态检索 ──────────────────────────


def test_t68_legacy_config_binding_unchanged(tmp_path) -> None:
    """旧配置文件（无 tls、无 security 段）：绑定结果与引入前相同。"""
    path = tmp_path / "legacy.yaml"
    path.write_text(
        """
openjiuwen:
  service:
    a2a:
      remote_invocation:
        endpoints:
          - agent_id: analyst
            url: http://127.0.0.1:19001
            timeout_s: 60
""",
        encoding="utf-8",
    )
    cfg = ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))
    ep = cfg.a2a.remote_invocation.endpoints[0]
    assert ep.agent_id == "analyst"
    assert ep.url == "http://127.0.0.1:19001"
    assert ep.timeout_s == 60
    assert ep.tls is None
    # 无 security 段取缺省段（详设 §6.3 `field(default_factory=SecurityConfig)`），全局 TLS 未启用。
    assert cfg.security.tls.enabled is False
    assert cfg.a2a.remote_invocation.session_headers == "sensitive-excluded"


def test_t68_ports_and_security_files_have_no_listening_socket() -> None:
    """本特性新增的 ports/ 与 security/ 文件不含监听套接字或服务器启动代码（静态检索）。"""
    root = Path(__file__).resolve().parents[1]
    files = sorted(root.joinpath("ports").rglob("*.py")) + sorted(
        root.joinpath("adapters/outbound/security").rglob("*.py")
    )
    assert files, "检索分母为零：目录缺失"
    pattern = re.compile(
        r"\bsocket\.socket\b|\bsocket\.server\b|\.bind\(\s*\(|start_server\(|HTTPServer\b|WSGIServer\b|\buvicorn\."
    )
    # `.bind(\s*\(` 限定元组地址参数：`inspect.Signature.bind` 等同名非套接字用法
    # 不收（ports/contract.py 有签名绑定的既有用法）。
    hits: list[str] = []
    for f in files:
        for i, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
            if pattern.search(line):
                hits.append(f"{f.name}:{i}:{line.strip()}")
    assert not hits, f"静态检索命中（分母 {len(files)} 个文件）：{hits}"


# ────────────────────────── T96：init_fail_fast 两档 ──────────────────────────


def test_t96_e06_missing_store_file_fail_fast_true_fails_start(tmp_path) -> None:
    """E06（信任库文件缺失）：同步装配段通过（纯配置检查不查文件存在），
    init_fail_fast=true 时初始化钩子使启动失败。

    异常形态：本体异常（端口层 ``OutboundSecurityError``）从初始化钩子原样
    传播（装配层不二次翻译，同 T26b 文档串）；code 与 target_id 按 E06 钉。
    抛出之前先把装载态置假（「先标记未装载，再按 init_fail_fast 决定抛出」，
    test_degraded_start_readiness 同口径）。
    """
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(
            agent_id="t96",
            url="http://127.0.0.1:19910",
            tls=_tls(
                trust_store=str(tmp_path / "nope.pem"),
                trust_store_type="PEM",
            ),
        )
    )
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    client = _shared_client()
    try:
        runner, init = build_remote_batch_runner_with_init(
            cfg, httpx_client=client, task_store=None, task_factory=object, security=security
        )
        assert runner is not None and init is not None  # 同步段通过

        readiness = RuntimeReadiness()

        async def go():
            async with runtime_lifespan(
                None,
                readiness=readiness,
                handlers=(ConformingHandler(),),
                init_hooks=(init,),
                init_fail_fast=True,
            ):
                pass

        with pytest.raises(OutboundSecurityError) as excinfo:
            asyncio.run(go())
        assert excinfo.value.kind == "tls_material"
        assert excinfo.value.code == "tls_material/store_missing"
        assert excinfo.value.target_id == "t96"
        assert str(tmp_path / "nope.pem") in str(excinfo.value)
        assert readiness.is_agent_loaded() is False  # 抛出之前已置假
    finally:
        asyncio.run(client.aclose())
        asyncio.run(security.aclose())


def test_t96_e06_missing_store_file_fail_fast_false_degraded_unloaded(tmp_path) -> None:
    """E06 同材料：init_fail_fast=false 时进程不失败，装载态为假（降级启动）。

    断言口径同 test_degraded_start_readiness 的装载态读取：在 lifespan 内读。
    """
    cfg = _endpoints_cfg(
        RemoteEndpointConfig(
            agent_id="t96",
            url="http://127.0.0.1:19911",
            tls=_tls(
                trust_store=str(tmp_path / "nope.pem"),
                trust_store_type="PEM",
            ),
        )
    )
    security = OutboundSecurity(global_tls=GlobalTlsSettings())
    client = _shared_client()
    try:
        runner, init = build_remote_batch_runner_with_init(
            cfg, httpx_client=client, task_store=None, task_factory=object, security=security
        )
        assert runner is not None and init is not None

        readiness = RuntimeReadiness()
        loaded_inside: list[bool] = []

        async def go():
            async with runtime_lifespan(
                None,
                readiness=readiness,
                handlers=(ConformingHandler(),),
                init_hooks=(init,),
                init_fail_fast=False,
            ):
                loaded_inside.append(bool(readiness.is_agent_loaded()))

        asyncio.run(go())
        assert loaded_inside == [False]
    finally:
        asyncio.run(client.aclose())
        asyncio.run(security.aclose())


def test_t96_e22_sync_raise_before_init_hook_both_tiers(ca_pem) -> None:
    """E22（tls.enabled 而 security=None）：两档都在**构建应用时同步**抛，先于
    初始化钩子（与 init_fail_fast 取值无关，lifespan 根本不发生）。

    每档各建新的客户端与配置（材料不复用，防上一档的状态影响下一档）。
    """
    for _ in range(2):
        cfg = _endpoints_cfg(
            RemoteEndpointConfig(
                agent_id="t96", url="http://127.0.0.1:19912", tls=_trust_only(ca_pem)
            )
        )
        client = _shared_client()
        try:
            with pytest.raises(ConfigError) as excinfo:
                build_remote_batch_runner_with_init(
                    cfg, httpx_client=client, task_store=None, task_factory=object
                )
            assert "tls_config/security_missing" in str(excinfo.value)
            assert "t96" in str(excinfo.value)
        finally:
            asyncio.run(client.aclose())


# ────────────────────────── T100：Card 只在 /a2a 前缀 ──────────────────────────


def test_t100_card_only_under_a2a_prefix_took_over_unavailable_no_raise() -> None:
    """Card 只在 ``<基址>/a2a`` 前缀下（根路径 404）的被接管目标：装配不抛，
    目录终态不可用。

    机制（已核实代码）：协调件的 ``RemoteCardResolver.fetch`` 先试
    ``<基址>/a2a/.well-known/agent-card.json`` → 200 → 标记可用；随后被接管目标
    的 ``fetch_card`` 走共享客户端的协议库 ``A2ACardResolver``（只试根路径
    ``<基址>/.well-known/agent-card.json``）→ 404 → 拉不到 → 覆盖为不可用
    （发现失败沿现有降级语义，不冒充可用）。
    """
    server = _CardServer({}, card_only_path="/a2a/.well-known/agent-card.json")
    server.card = _card(server.url)
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t100", url=server.url),))
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=_Auth())
    client = _shared_client()

    async def go():
        try:
            coordinator, directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            return coordinator, directory
        finally:
            await security.aclose()

    try:
        _coordinator, directory = asyncio.run(go())
    finally:
        server.close()
        asyncio.run(client.aclose())

    entry = directory.get("t100")
    assert entry is not None and entry.available is False


def test_t100_card_only_under_a2a_prefix_untaken_assembly_raises() -> None:
    """对照（未接管，security=None）：同 Card 布局下整装配抛
    ``AgentCardResolutionError``（现行行为不变：协议库 ``create_from_url``
    只试根路径，拉不到即抛，装配失败）。
    """
    server = _CardServer({}, card_only_path="/a2a/.well-known/agent-card.json")
    server.card = _card(server.url)
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t100", url=server.url),))
    client = _shared_client()

    async def go():
        await build_remote_coordinator(config, httpx_client=client)

    try:
        with pytest.raises(AgentCardResolutionError):
            asyncio.run(go())
    finally:
        server.close()
        asyncio.run(client.aclose())


# ────────────────────────── T31：扩展恰一次、材料事后改动不影响线上 ──────────────────────────


class _MutatingAuth:
    """记录调用的扩展：返回自己持有的原始映射，事后由「它自己」改动。"""

    def __init__(self) -> None:
        self.calls: list[ExternalTargetRef] = []
        self.raw: dict[str, str] = {"X-Stub-Token": "orig"}

    def authenticate(self, target: ExternalTargetRef) -> AuthMaterial:
        self.calls.append(target)
        return AuthMaterial(headers=self.raw)


def test_t31_extension_called_once_per_target_and_wire_headers_stable() -> None:
    """T31：注入记录调用的扩展（目标 ``balance``）；扩展返回的映射在调用后被
    它自己改动。真链上三次业务调用（详设「普通两次＋流式一次」＝三次消息投递；
    普通/流式两种 RPC 方法形态由 T29 的四种线上请求覆盖）：扩展恰被调用一次
    （材料按目标缓存）、参数为 ``("A2A","balance",实际地址,"remote_auth_token")``；
    启动期（装配＋Card 发现）调用次数为 0；线上认证头不随扩展事后改动变化
    （材料在构造期复制映射并缓存）。
    """
    server = _CardServer({})
    server.card = _card(server.url)
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="balance", url=server.url),))
    ext = _MutatingAuth()
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = _shared_client()

    async def go():
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            assert len(ext.calls) == 0  # 启动期（含 Card 发现）零调用
            # 首次调用：扩展在此被调用、材料构造并复制映射、缓存
            chunks = [c async for c in coordinator.call("balance", "hi")]
            assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
            assert len(ext.calls) == 1  # 材料已缓存，不会再次调扩展
            # 扩展「自己」事后改动它返回的原始映射（材料构造期已复制，不受影响）
            ext.raw["X-Stub-Token"] = "changed"
            for _ in range(2):
                chunks = [c async for c in coordinator.call("balance", "hi")]
                assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
            return coordinator
        finally:
            await client.aclose()

    try:
        _coordinator = asyncio.run(go())
    finally:
        server.close()

    assert server.post_count == 3
    assert len(ext.calls) == 1  # 三次业务调用、扩展恰一次（材料缓存）
    ref = ext.calls[0]
    assert ref.adapter_type == "A2A"
    assert ref.target_id == "balance"
    assert ref.url == server.url  # Card 选出的实际调用地址
    assert ref.credential_scene == "remote_auth_token"
    for headers in server.post_headers:
        assert headers.get("x-stub-token") == "orig"  # 不随事后改动变化


# ────────────────────────── lead-0288 批次 C1：T32/T33/T45 线上半 ──────────────────────────


def _card_interfaces(interfaces: list[dict]) -> dict:
    """多接口 Card（T32/T33）：只换 supportedInterfaces。"""
    return {
        "name": "stub",
        "description": "stub agent",
        "skills": [{"id": "s1", "name": "skill", "description": "d"}],
        "supportedInterfaces": interfaces,
    }


def test_t32_extension_address_equals_actual_and_wire_post_addresses(tmp_path) -> None:
    """T32：Card 接口依次 GRPC、JSONRPC 0.3 /old、JSONRPC 1.0 /new——扩展收到的
    地址＝协议库实际地址＝线上 POST 地址，都是 /new；另一份 Card 同版本两个
    JSONRPC 接口——取第一个兼容接口（线上 POST 落 /first，/second 零请求）。
    真链（协调件 call → 保护包装件 → 协议库客户端），线上地址由回环服务器
    的 POST 路径直接观察。
    """
    server_a = _CardServer({})
    server_b = _CardServer({})
    server_a.card = _card_interfaces(
        [
            {
                "url": f"{server_a.url}/grpc",
                "protocolBinding": "GRPC",
                "protocolVersion": "1.0",
            },
            {"url": f"{server_a.url}/old", "protocolBinding": "JSONRPC", "protocolVersion": "0.3"},
            {"url": f"{server_a.url}/new", "protocolBinding": "JSONRPC", "protocolVersion": "1.0"},
        ]
    )
    server_b.card = _card_interfaces(
        [
            {
                "url": f"{server_b.url}/first",
                "protocolBinding": "JSONRPC",
                "protocolVersion": "1.0",
            },
            {
                "url": f"{server_b.url}/second",
                "protocolBinding": "JSONRPC",
                "protocolVersion": "1.0",
            },
        ]
    )

    ext = _Auth()
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="t32a", url=server_a.url),
            RemoteEndpoint(agent_id="t32b", url=server_b.url),
        )
    )

    async def go() -> None:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            chunks = [c async for c in coordinator.call("t32a", "hi")]
            assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
            chunks_b = [c async for c in coordinator.call("t32b", "hi")]
            assert chunks_b and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks_b)
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server_a.close()
        server_b.close()

    # 扩展每目标恰一次、收到的地址＝选定接口地址（不含 0.3/GRPC）
    by_target = {ref.target_id: ref.url for ref in ext.calls}
    assert by_target == {
        "t32a": f"{server_a.url}/new",
        "t32b": f"{server_b.url}/first",
    }
    assert len(ext.calls) == 2  # 每目标一次（材料缓存）
    # 线上 POST 地址＝同一地址：/new 与 /first，/old 与 /second 零请求
    assert server_a.post_count >= 1
    assert all(p == "/new" for p in server_a.post_paths)
    assert server_b.post_count >= 1
    assert all(p == "/first" for p in server_b.post_paths)


def test_t33_trailing_slash_preserved_and_tenant_in_body(tmp_path) -> None:
    """T33：接口地址带尾斜杠——尾斜杠原样保留（扩展地址与线上 POST 路径都带
    斜杠）；接口带 tenant——认证目标地址不含租户、租户在请求体（线上 POST
    体含 tenant 值、URL 路径不含）。
    """
    iface = {
        "url": "http://127.0.0.1:1/svc/",
        "protocolBinding": "JSONRPC",
        "protocolVersion": "1.0",
        "tenant": "acme-tenant-7",
    }
    server = _CardServer(_card_interfaces([iface]))
    # 线上可送达的基址：接口 url 的 host:port 换成回环服务器（尾斜杠保留），
    # Card 解析到的接口地址即最终调用地址
    served = dict(iface)
    served["url"] = f"{server.url}/svc/"
    server.card = _card_interfaces([served])

    ext = _Auth()
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t33", url=server.url),))

    async def go() -> None:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            chunks = [c async for c in coordinator.call("t33", "hi")]
            assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server.close()

    # 尾斜杠原样保留：扩展地址与线上 POST 路径都带斜杠
    assert ext.calls and ext.calls[0].url == f"{server.url}/svc/"
    assert server.post_count >= 1
    assert all(p == "/svc/" for p in server.post_paths)
    # 租户在请求体、地址不含租户
    assert len(ext.calls) == 1
    assert "acme-tenant-7" not in ext.calls[0].url
    tenant_seen = [b for b in server.post_bodies if b"acme-tenant-7" in b]
    assert tenant_seen, "线上请求体未含 tenant 值"
    for path in server.post_paths:
        assert "acme-tenant-7" not in path


def test_t45_wire_carries_extension_header_and_hook_traceparent(tmp_path) -> None:
    """T45 线上半：扩展返回合法 X-Api-Key——正常发出，且线上同时带链路头钩子
    写的 traceparent（两者共存于同一请求）。保留头拒发（traceparent/tracestate/
    Traceparent）在拦截器单测侧（test_auth_interceptor）覆盖。
    """
    server = _CardServer({})
    server.card = _card(server.url)

    class _ApiAuth:
        def __init__(self) -> None:
            self.calls: list[Any] = []

        def authenticate(self, target: Any) -> Any:
            self.calls.append(target)
            return AuthMaterial(headers={"X-Api-Key": "api-key-42"})

    async def _hook(request) -> None:  # httpx 0.28 事件钩子必须可 await
        request.headers["traceparent"] = "00-aaaa-bbbb-01"

    ext = _ApiAuth()
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0), event_hooks={"request": [_hook]})
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t45", url=server.url),))

    async def go() -> None:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            chunks = [c async for c in coordinator.call("t45", "hi")]
            assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
        finally:
            await client.aclose()

    try:
        asyncio.run(go())
    finally:
        server.close()

    assert server.post_count >= 1
    for headers in server.post_headers:
        assert headers.get("x-api-key") == "api-key-42"  # 扩展头正常发出
        assert headers.get("traceparent") == "00-aaaa-bbbb-01"  # 钩子链路头同在


# ────────────────────────── lead-0288 批次 D1：T41/T44/T46 ──────────────────────────


class _TokenAuth:
    """按目标区分令牌的认证扩展（None → 空材料＝匿名）。"""

    def __init__(self, per_target: dict[str, str | None]) -> None:
        self.per_target = per_target
        self.calls: list[Any] = []

    def authenticate(self, target: Any) -> Any:
        self.calls.append(target)
        token = self.per_target.get(target.target_id)
        if token is None:
            return AuthMaterial()
        return AuthMaterial(headers={"authorization": token})


def test_t41_sentinel_token_only_in_authorization_header(tmp_path, caplog) -> None:
    """T41：令牌哨兵值——真链流式调用后抓线上请求头/请求体、响应侧（服务器固定
    应答＋协调件结果块）、全部日志（根 DEBUG）：哨兵只出现在请求头
    ``authorization``，其余位置 0 次。
    """
    import logging  # noqa: PLC0415

    caplog.set_level(logging.DEBUG)
    sentinel = "SENTINEL-TOKEN-FUNC043"
    server = _CardServer({})
    server.card = _card(server.url)

    ext = _TokenAuth({"t41": sentinel})
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t41", url=server.url),))

    async def go() -> list:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            return [c async for c in coordinator.call("t41", "hi")]
        finally:
            await client.aclose()

    try:
        chunks = asyncio.run(go())
    finally:
        server.close()

    assert chunks
    # 请求头：哨兵逐字在 authorization（每次 POST 恰一次）
    assert server.post_count >= 1
    for headers in server.post_headers:
        assert headers.get("authorization") == sentinel
    # 请求体：0 次
    for body in server.post_bodies:
        assert sentinel.encode() not in body
    # 响应侧：服务器固定应答不含哨兵；协调件结果块不含哨兵
    import json as _json  # noqa: PLC0415

    for body in server.post_bodies:
        _rpc = _json.loads(body)
        assert sentinel not in _json.dumps(_rpc, ensure_ascii=False)
    for chunk in chunks:
        assert sentinel not in _json.dumps(chunk.data, ensure_ascii=False, default=str)
    # 全部日志（根 DEBUG）：0 次
    assert sentinel not in caplog.text
    assert len(ext.calls) == 1


def test_t44_three_targets_no_cross_use_and_card_get_unauthenticated(tmp_path) -> None:
    """T44：共享客户端上目标 A、B 材料各不同、C 材料为空；对 A、B 依次发普通、
    流式、订阅、get_task、cancel_task，再对 A 拉 Card——每个调用只带本目标的头
    （0 次串用）、C 的调用 0 个认证头、Card 拉取（GET）不带认证头、共享客户端的
    event_hooks 与默认头始终不变。
    """
    from a2a.types.a2a_pb2 import (  # noqa: PLC0415
        CancelTaskRequest,
        GetTaskRequest,
        Message,
        Part,
        Role,
        SendMessageRequest,
        SubscribeToTaskRequest,
    )

    server_a = _CardServer({})
    server_a.card = _card(server_a.url, streaming=True)
    server_b = _CardServer({})
    server_b.card = _card(server_b.url, streaming=True)
    server_c = _CardServer({})
    server_c.card = _card(server_c.url, streaming=True)

    ext = _TokenAuth({"t44a": "token-A-44", "t44b": "token-B-44", "t44c": None})
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="t44a", url=server_a.url),
            RemoteEndpoint(agent_id="t44b", url=server_b.url),
            RemoteEndpoint(agent_id="t44c", url=server_c.url),
        )
    )

    async def _four_calls(wrapped: Any, task_id: str = "t1") -> None:
        # 协议库 1.0 客户端的四类业务方法（send_message 为统一消息入口，
        # 详设 T44 的「普通、流式」在此栈即其 StreamResponse 语义）
        a2a_client = wrapped.client  # noqa: SLF001
        msg = SendMessageRequest(message=Message(role=Role.ROLE_USER, parts=[Part(text="hi")]))
        resp_events = [ev async for ev in a2a_client.send_message(msg)]
        assert resp_events
        sub = [ev async for ev in a2a_client.subscribe(SubscribeToTaskRequest(id=task_id))]
        assert sub
        await a2a_client.get_task(GetTaskRequest(id=task_id))
        await a2a_client.cancel_task(CancelTaskRequest(id=task_id))

    async def go() -> tuple:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            headers_before = dict(client.headers)
            hooks_before = client.event_hooks
            for agent in ("t44a", "t44b"):
                wrapped = coordinator.client_factory(  # noqa: SLF001
                    server_a.url if agent == "t44a" else server_b.url
                )
                await _four_calls(wrapped)
                # C：流式＋get_task 各一次（0 认证头）
            chunks_c = [c async for c in coordinator.call("t44c", "hi")]
            assert chunks_c and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks_c)
            wrapped_c = coordinator.client_factory(server_c.url)  # noqa: SLF001
            await wrapped_c.client.get_task(GetTaskRequest(id="t1"))  # noqa: SLF001
            # 对 A 拉 Card（同一共享客户端的 GET）
            card_get = await client.get(f"{server_a.url}/.well-known/agent-card.json")
            assert card_get.status_code == 200
            return headers_before, hooks_before
        finally:
            await client.aclose()

    try:
        headers_before, hooks_before = asyncio.run(go())
    finally:
        server_a.close()
        server_b.close()
        server_c.close()

    # 每个调用只带本目标的头、0 次串用（四业务方法各一次）
    assert server_a.post_count == 4
    assert all(h.get("authorization") == "token-A-44" for h in server_a.post_headers)
    assert server_b.post_count == 4
    assert all(h.get("authorization") == "token-B-44" for h in server_b.post_headers)
    # C 的调用 0 个认证头
    assert server_c.post_count == 2
    assert all("authorization" not in h for h in server_c.post_headers)
    # Card 拉取不带认证头
    for gh in server_a.get_headers:
        assert "authorization" not in gh
    # 共享客户端的 event_hooks 与默认头始终不变
    assert dict(client.headers) == headers_before
    assert client.event_hooks == hooks_before
    # 扩展每目标恰一次（材料缓存；C 也调用一次、得空材料）
    assert len(ext.calls) == 3


def test_t46_sync_and_async_extensions_same_wire_value_each_called_once(tmp_path) -> None:
    """T46：扩展分别为同步函数、协程函数返回同一份材料——线上 ``authorization``
    头值逐字相同、两种扩展各被调用恰 1 次。
    """
    token = "token-sync-async-46"

    class _SyncAuth:
        def __init__(self) -> None:
            self.calls = 0

        def authenticate(self, target: Any) -> Any:
            self.calls += 1
            return AuthMaterial(headers={"authorization": token})

    class _AsyncAuth:
        def __init__(self) -> None:
            self.calls = 0

        async def authenticate(self, target: Any) -> Any:
            self.calls += 1
            return AuthMaterial(headers={"authorization": token})

    servers: list[Any] = []
    wire_values: list[list[str]] = []
    auths: list[Any] = []
    # 两扩展类型无公共基类：显式按 Any 元组供逐轮构造（测试桩，非生产代码）
    _auth_pairs: tuple[Any, ...] = (_SyncAuth(), _AsyncAuth())
    for i, auth in enumerate(_auth_pairs):
        server = _CardServer({})
        server.card = _card(server.url)
        servers.append(server)
        auths.append(auth)
        security = OutboundSecurity(
            global_tls=GlobalTlsSettings(), authenticator=auth, decryptor=None
        )
        client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
        config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id=f"t46{i}", url=server.url),))

        async def go(client=client, config=config, security=security, i=i) -> None:
            try:
                coordinator, _directory = await build_remote_coordinator(
                    config, httpx_client=client, security=security
                )
                chunks = [c async for c in coordinator.call(f"t46{i}", "hi")]
                assert chunks and all(c.data.get("code") != "REMOTE_UNAVAILABLE" for c in chunks)
            finally:
                await client.aclose()

        asyncio.run(go())
        wire_values.append([h.get("authorization", "") for h in server.post_headers])
        server.close()

    for i in range(2):
        assert servers[i].post_count >= 1
        assert all(v == token for v in wire_values[i])  # 线上逐字相同
    assert wire_values[0][0] == wire_values[1][0]
    assert auths[0].calls == 1 and auths[1].calls == 1


# ────────────────────────── lead-0288 批次 E1：T62/T69/T89 ──────────────────────────


@pytest.mark.parametrize("status", [401, 403], ids=["http-401", "http-403"])
def test_t62_remote_401_403_rejection_single_post_no_anonymous_fallback(tmp_path, status) -> None:
    """T62：远端回 401／403——类别 REMOTE_UNAVAILABLE、
    ``远端拒收本次投递（HTTP <状态码>）``；业务 POST 恰 1 次（4xx 拒收不重发）；
    那一次 POST 带扩展认证头（不转匿名——上游缺此用例：401 后不带认证头重试
    会再被拒一次，本侧以「恰 1 次且带认证头」钉住）。
    """
    server = _CardServer({})
    server.card = _card(server.url)
    server.post_status = status

    ext = _TokenAuth({"t62": f"token-T62-{status}"})
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(endpoints=(RemoteEndpoint(agent_id="t62", url=server.url),))

    async def go() -> list:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )
            return [c async for c in coordinator.call("t62", "hi")]
        finally:
            await client.aclose()

    try:
        chunks = asyncio.run(go())
    finally:
        server.close()

    assert len(chunks) == 1
    assert chunks[0].data.get("code") == "REMOTE_UNAVAILABLE"
    assert chunks[0].data.get("message") == f"远端拒收本次投递（HTTP {status}）"
    # 业务 POST 恰 1 次、且带认证头（不转匿名）
    assert server.post_count == 1
    assert server.post_headers[0].get("authorization") == f"token-T62-{status}"


def test_t69_mixed_taken_over_and_plain_target_same_time(tmp_path) -> None:
    """T69：一个被接管目标（认证材料非空）加一个未被接管目标（材料空），
    同时运行——未被接管目标的行为与 T65 一致（共享工厂、无线上认证头、共享
    客户端头与钩子不变）；被接管目标的请求 100% 带本目标认证头；每个请求只
    落自己目标的桩。
    """
    server_a = _CardServer({})
    server_a.card = _card(server_a.url)
    server_b = _CardServer({})
    server_b.card = _card(server_b.url)

    ext = _TokenAuth({"t69a": "token-A-69", "t69b": None})
    security = OutboundSecurity(global_tls=GlobalTlsSettings(), authenticator=ext, decryptor=None)
    client = httpx.AsyncClient(timeout=httpx.Timeout(10.0))
    config = RemoteAgentConfig(
        endpoints=(
            RemoteEndpoint(agent_id="t69a", url=server_a.url),
            RemoteEndpoint(agent_id="t69b", url=server_b.url),
        )
    )

    async def go() -> list:
        try:
            coordinator, _directory = await build_remote_coordinator(
                config, httpx_client=client, security=security
            )

            async def collect(agent: str) -> list:
                return [c async for c in coordinator.call(agent, "hi")]

            results = await asyncio.gather(
                *[collect("t69a") for _ in range(4)], *[collect("t69b") for _ in range(4)]
            )
            return [c for rs in results for c in rs]
        finally:
            await client.aclose()

    try:
        chunks = asyncio.run(go())
    finally:
        server_a.close()
        server_b.close()

    assert len(chunks) == 8
    assert all(c.code != "REMOTE_UNAVAILABLE" for c in chunks)
    # 被接管目标：请求 100% 带认证头
    assert server_a.post_count == 4
    assert all(h.get("authorization") == "token-A-69" for h in server_a.post_headers)
    # 未被接管目标：行为与 T65 一致——0 认证头（共享工厂路径、默认头基线）
    assert server_b.post_count == 4
    assert all("authorization" not in h for h in server_b.post_headers)
    # 0 串用
    for h in server_b.post_headers:
        assert h.get("authorization") != "token-A-69"
