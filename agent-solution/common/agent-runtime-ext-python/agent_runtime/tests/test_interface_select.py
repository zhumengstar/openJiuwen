# coding: utf-8
"""实际调用地址选择与协议库一致（Feat-Func-043b T34/§4.4）。

对照物用**公开面**：拿协议库的公开工厂 ``ClientFactory.create`` 把 Card 建成客户端，
真发一次请求，看它落在哪个接口地址——本篇的选择器（``select_jsonrpc_interface``）
必须选同一个。不读协议库的私有选择方法，也不读客户端的私有字段。

两个形状用请求观测不出来，按协议库自己的可观测结果照实断言：地址为空串的接口
发不出请求（相对地址无从选主机），没有可用接口时工厂直接 ``ValueError``。
"""

from __future__ import annotations

import asyncio

import httpx
from a2a.client import ClientConfig, ClientFactory
from a2a.client.errors import A2AClientError
from a2a.types.a2a_pb2 import AgentCard, GetTaskRequest

from agent_runtime.adapters.outbound.security.interface_select import (
    select_jsonrpc_interface,
)

#: 协议库客户端发出的请求：JSONRPC 错误应答即可（只看它落在哪个地址）
_ERROR_BODY = {"jsonrpc": "2.0", "id": "1", "error": {"code": -32601, "message": "x"}}


def _sdk_request_url(card: AgentCard) -> str | None:
    """协议库实际把请求发去的地址；建不出客户端或请求发不出去时返回 ``None``。

    ``None`` 有两种成因，调用方按形状区分：没有可用接口（工厂抛 ``ValueError``）
    与地址为空串（请求发不出去）。
    """
    sent: list[str] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        sent.append(str(request.url))
        return httpx.Response(200, json=_ERROR_BODY)

    async def _probe() -> None:
        async with httpx.AsyncClient(transport=httpx.MockTransport(_handler)) as http:
            try:
                client = ClientFactory(ClientConfig(httpx_client=http)).create(card)
            except ValueError:
                return
            try:
                await client.get_task(GetTaskRequest(id="probe"))
            except Exception:  # noqa: BLE001  错误应答会抛，请求已发出即可
                pass

    asyncio.run(_probe())
    return sent[0] if sent else None


def _sdk_send_failure(card: AgentCard) -> BaseException | None:
    """用**真实**客户端试发一次：返回它抛的异常（不联网的那类），没抛则返回 ``None``。

    地址为空串时协议库能建出客户端、也真的去发，但请求没有主机名——真实客户端在
    发出前就失败，协议库把它包成 ``A2AClientError``（文案里带着「缺协议头」）。这正是
    「协议库侧发不出去」的可观测证据。
    """
    raised: list[BaseException] = []

    async def _probe() -> None:
        async with httpx.AsyncClient() as http:
            try:
                client = ClientFactory(ClientConfig(httpx_client=http)).create(card)
            except ValueError as exc:
                raised.append(exc)
                return
            try:
                await client.get_task(GetTaskRequest(id="probe"))
            except Exception as exc:  # noqa: BLE001  这里要的就是异常本身
                raised.append(exc)

    asyncio.run(_probe())
    return raised[0] if raised else None


def _card(*interfaces) -> AgentCard:
    card = AgentCard()
    card.name = "t"
    for binding, version, url in interfaces:
        iface = card.supported_interfaces.add()
        iface.protocol_binding = binding
        iface.protocol_version = version
        iface.url = url
    return card


def _sdk(card: AgentCard) -> str | None:
    """协议库口径：请求实际落在哪个接口地址（取被它覆盖的最长接口地址）。

    请求地址是接口地址加路径，所以按「接口地址是请求地址前缀」反查；同一请求
    只会覆盖一个最具体的接口。发不出请求或建不出客户端 → ``None``。
    """
    url = _sdk_request_url(card)
    if url is None:
        return None
    matched = [
        iface.url
        for iface in card.supported_interfaces
        if iface.url and url.startswith(iface.url.rstrip("/"))
    ]
    return max(matched, key=len) if matched else None


def _assert_same(shape_name: str, card: AgentCard) -> None:
    got = select_jsonrpc_interface(card)
    if got == "":
        # 地址为空串的接口：协议库侧发不出去（请求没有主机名，真实客户端在发出前
        # 就抛 UnsupportedProtocol）。本篇按协议库原样返回空串，形态检查在调用方。
        failure = _sdk_send_failure(card)
        assert isinstance(failure, A2AClientError), f"{shape_name}: {failure!r}"
        assert "missing an 'http://' or 'https://' protocol" in str(failure), str(failure)
        return
    want = _sdk(card)
    assert got == want, f"{shape_name}: 本篇={got!r} 协议库={want!r}"


# 15 个 Card 形状（含空串/无版本/非法版本/大小写/噪音绑定）
SHAPES: list[tuple[str, list[tuple[str, str, str]]]] = [
    ("只有 JSONRPC 1.0", [("JSONRPC", "1.0", "https://a/")]),
    ("1.0 与 0.3 并存", [("JSONRPC", "1.0", "https://a/"), ("JSONRPC", "0.3", "https://b/")]),
    (
        "1.0 与 2.0 并存（恰为优先）",
        [("JSONRPC", "1.0", "https://a/"), ("JSONRPC", "2.0", "https://b/")],
    ),
    ("1.0.0 不算恰为 1.0", [("JSONRPC", "1.0.0", "https://a/"), ("JSONRPC", "0.3", "https://b/")]),
    ("只有 2.0（大于 1.0）", [("JSONRPC", "2.0", "https://a/")]),
    ("只有 0.3", [("JSONRPC", "0.3", "https://a/")]),
    ("0.2 与无版本", [("JSONRPC", "0.2", "https://a/"), ("JSONRPC", "", "https://b/")]),
    ("只有 0.2（无兼容）", [("JSONRPC", "0.2", "https://a/")]),
    ("非法版本串与 1.0", [("JSONRPC", "abc", "https://a/"), ("JSONRPC", "1.0", "https://b/")]),
    ("只有非法版本串", [("JSONRPC", "abc", "https://a/")]),
    ("只有无版本", [("JSONRPC", "", "https://a/")]),
    ("无版本与 0.3", [("JSONRPC", "", "https://a/"), ("JSONRPC", "0.3", "https://b/")]),
    (
        "噪音绑定 HTTP+JSON",
        [
            ("HTTP+JSON", "1.0", "https://n/"),
            ("JSONRPC", "1.0", "https://a/"),
        ],
    ),
    ("绑定小写不算 JSONRPC", [("jsonrpc", "1.0", "https://a/")]),
    ("没有接口", []),
    ("空串 URL 的恰为 1.0", [("JSONRPC", "1.0", "")]),
    (
        "2.0 与 1.5 两个都大于 1.0",
        [("JSONRPC", "2.0", "https://a/"), ("JSONRPC", "1.5", "https://b/")],
    ),
]


def test_all_shapes_match_the_sdk() -> None:
    for name, shape in SHAPES:
        _assert_same(name, _card(*shape))


def test_no_compatible_interface_returns_none() -> None:
    """没有可用接口：本篇返回 None，协议库侧建客户端直接 ValueError。"""
    card = _card(*SHAPES[7][1])
    assert select_jsonrpc_interface(card) is None
    assert isinstance(_sdk_send_failure(card), ValueError)


def test_invalid_url_is_returned_and_checked_by_caller() -> None:
    # 空串 URL：本篇照协议库的选择原样返回空串，形态检查在调用方（SecuredTarget.client）；
    # 协议库侧这条接口发不出请求（相对地址无从选主机）——照实断言它的可观测结果。
    card = _card(*SHAPES[15][1])
    assert select_jsonrpc_interface(card) == ""
    failure = _sdk_send_failure(card)
    assert isinstance(failure, A2AClientError)
    assert "missing an 'http://' or 'https://' protocol" in str(failure)


# ────────────────────────── lead-0288 批次 C2：T34 ⑩⑪⑫ ──────────────────────────


def test_t34_shape10_multiple_jsonrpc_same_version_matches_sdk() -> None:
    """T34 ⑩：多个 JSONRPC 同版本——本篇与协议库选同一个（T32 线上半已证
    协议库取第一个；此处钉「两者一致」，漂移即红）。
    """
    card = _card(
        ("JSONRPC", "1.0", "https://first/"),
        ("JSONRPC", "1.0", "https://second/"),
    )
    _assert_same("⑩同版本两个", card)


def test_t34_shape11_legacy_top_level_url_matches_sdk() -> None:
    """T34 ⑪：旧版顶层 ``url`` 的 Card（无 supportedInterfaces）——协议库在
    Card 解析时把顶层 url 迁成 JSONRPC 接口（版本取 ``protocolVersion`` 缺省
    0.3.0）；本篇选择器与协议库在同一解析产物上选同一地址（选不出即一致
    「都失败」）。输入是 JSON dict（旧版形状），解析走协议库的
    ``parse_agent_card``（共享输入，漂移只在选择器）。
    """
    from a2a.client.card_resolver import parse_agent_card  # noqa: PLC0415

    legacy = {
        "name": "t",
        "url": "https://legacy-top-level/",
        "skills": [],
    }
    card = parse_agent_card(dict(legacy))
    _assert_same("⑪顶层url", card)
    assert select_jsonrpc_interface(card) == _sdk(card)
    assert select_jsonrpc_interface(card) == "https://legacy-top-level/"


def test_t34_shape12_interface_with_tenant_matches_sdk() -> None:
    """T34 ⑫：接口带 tenant——选择只看绑定与版本（tenant 不影响地址选择），
    本篇与协议库选同一地址。
    """
    card = _card(
        ("JSONRPC", "1.0", "https://tenanted/"),
    )
    card.supported_interfaces[0].tenant = "acme-tenant"
    _assert_same("⑫带tenant", card)
    assert select_jsonrpc_interface(card) == "https://tenanted/"


def test_packaging_used_directly_is_declared_as_a_dependency() -> None:
    """!881 检视 E10：`interface_select` 直接导入 `packaging` 比较版本，主依赖须自己声明它，不靠协议库
    传递（本仓约定：直接导入的库要自己声明）。修前 pyproject 的主依赖里没有它。
    """
    # 函数内导入：理由见 test_tls_context 同名写法处（社区 CodeCheck 的导入分组把 tomllib 判成第三方）。
    import tomllib

    from agent_runtime.tests.test_tls_context import _SUBTREE, _requirement_name

    project = tomllib.loads((_SUBTREE / "pyproject.toml").read_text(encoding="utf-8"))["project"]
    assert any(_requirement_name(r) == "packaging" for r in project["dependencies"]), project["dependencies"]
