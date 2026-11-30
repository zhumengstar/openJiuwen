# coding: utf-8

"""Versatile 远端地址模板：占位的认法照上游 `VersatileRequestExtractor.extract`（待修清单 N17、N4）。

上游只做字面替换：`urlTemplate.replace("{conversation_id}", …).replace("{agent_id}", …)`。属性访问
（`{a.b}`）与下标（`{a[0]}`）在上游不是占位，原样留在地址里、请求时因地址非法失败；本侧此前按
`str.format` 解释它们——属性访问抛裸 `AttributeError`，下标静默取出一个字符拼错地址。
"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.versatile import VersatileAgentHandler, VersatileConfig
from agent_runtime.adapters.outbound.versatile.client import VersatileClient
from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


class _NoHttp:
    """出站替身：记下是否真的发出了请求。"""

    def __init__(self) -> None:
        self.urls: list[str] = []

    def stream(self, method, url, **_kw):  # noqa: ANN001, ANN003, ANN201
        self.urls.append(url)
        raise AssertionError("地址模板非法时不该发出请求")

    @staticmethod
    async def aclose() -> None:
        return None


@pytest.mark.parametrize(
    "template",
    ["https://r/{conversation_id.upper}/run", "https://r/{conversation_id[0]}/run", "https://r/{tenant.id}/run"],
    ids=["attribute", "index", "attribute-on-variable"],
)
def test_attribute_access_or_indexing_in_the_template_is_a_configuration_error(template):
    cfg = VersatileConfig(url_template=template, url_variables={"tenant": "t1"})
    with pytest.raises(ValueError) as caught:
        cfg.build_url("c-42")
    message = str(caught.value)
    assert "url-template" in message, message
    assert template not in message, "报错不回显模板原文（其中有远端地址）"


@pytest.mark.parametrize(
    "template",
    ["https://r/{conversation_id.upper}/run", "https://r/{conversation_id[0]}/run"],
    ids=["attribute", "index"],
)
async def test_the_handler_fails_without_calling_the_remote(template):
    cfg = VersatileConfig(url_template=template)
    http = _NoHttp()
    handler = VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http))

    chunks = []
    # 处理器照既有约定先产错误帧、再把异常抛给入口层落失败终态。
    with pytest.raises(ValueError):
        async for chunk in handler.stream_query(ServeRequest.of_text("x", conversation_id="c-42")):
            chunks.append(chunk)

    assert [c.type for c in chunks][-1:] == [QueryChunk.TYPE_ERROR], chunks
    assert "url-template" in chunks[-1].message, chunks[-1]
    assert http.urls == [], "地址拼错后仍发出了请求"


# ── {agent_id}：照上游从请求元数据取、自动替换（待修清单 N4）───────────────────


class _RecordingHttp:
    def __init__(self) -> None:
        self.urls: list[str] = []

    def stream(self, method, url, **_kw):  # noqa: ANN001, ANN003, ANN201
        self.urls.append(url)
        return _EndResponse()

    @staticmethod
    async def aclose() -> None:
        return None


class _EndResponse:
    @staticmethod
    def raise_for_status() -> None:
        return None

    @staticmethod
    async def aiter_lines():  # noqa: ANN205
        yield '{"node_type":"End"}'

    async def __aenter__(self):  # noqa: ANN204
        return self

    async def __aexit__(self, *_a) -> bool:  # noqa: ANN002
        return False


@pytest.mark.parametrize(
    ("metadata", "variables", "expected"),
    [
        ({"agent_id": "agent-7"}, {}, "https://r/agent-7/c-42/run"),
        ({}, {}, "https://r//c-42/run"),
        ({"agent_id": "agent-7"}, {"agent_id": "from-config"}, "https://r/agent-7/c-42/run"),
        ({}, {"agent_id": "from-config"}, "https://r/from-config/c-42/run"),
    ],
    ids=["from-request", "absent-is-empty", "request-wins", "config-when-request-lacks-it"],
)
async def test_the_agent_id_placeholder_is_filled_from_the_request(metadata, variables, expected):
    """上游 `extract`：`{agent_id}` 取请求元数据 `agent_id`，没有时替换为空串，不报错。

    请求里没有而部署配置了同名变量时取配置（本侧判断：本侧有部署期地址变量，上游没有）。
    修前实测：模板写了 `{agent_id}` 而部署未配置同名变量时抛「占位没有取值」，请求没有发出。
    """
    cfg = VersatileConfig(url_template="https://r/{agent_id}/{conversation_id}/run", url_variables=variables)
    http = _RecordingHttp()
    handler = VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http))

    request = ServeRequest.of_text("x", conversation_id="c-42", metadata=metadata)
    [c async for c in handler.stream_query(request)]

    assert http.urls == [expected], http.urls


@pytest.mark.parametrize(
    ("metadata", "expected"),
    [
        # 上游 `agentId != null ? String.valueOf(agentId) : ""`，元数据经 Gson 解析、数字是双精度
        ({"agent_id": 0}, "https://r/0.0/c-42/run"),
        ({"agent_id": 0.0}, "https://r/0.0/c-42/run"),
        ({"agent_id": False}, "https://r/false/c-42/run"),
        ({"agent_id": None}, "https://r//c-42/run"),
    ],
    ids=["int-zero", "float-zero", "false", "null"],
)
async def test_a_falsy_agent_id_is_not_taken_as_absent(metadata, expected):
    """假值不是缺席：只有空值取空串，其余照上游 `String.valueOf` 转文本。

    **这条判据能失败**：退回 `str(... or "")`，前三组都拼成 `https://r//c-42/run`。
    """
    cfg = VersatileConfig(url_template="https://r/{agent_id}/{conversation_id}/run")
    http = _RecordingHttp()
    handler = VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http))

    [c async for c in handler.stream_query(ServeRequest.of_text("x", conversation_id="c-42", metadata=metadata))]

    assert http.urls == [expected], http.urls


@pytest.mark.parametrize(
    ("number", "expected"),
    [(1e23, "9.999999999999999E22"),
     (3.5302079177782963e25, "3.5302079177782962E25"),
     (1.2345678901234566e17, "1.23456789012345664E17")],
)
async def test_java17_numeric_agent_id_reaches_the_http_url(number, expected):
    """上游 String.valueOf 使用工程支持的 Java 17；期望由 17.0.20+8 实测。

    Python/Java 19 的最短表示会请求另一个 agent 路径。经真实处理器与客户端观察最终 HTTP 地址。
    """
    cfg = VersatileConfig(url_template="https://r/{agent_id}/{conversation_id}/run")
    http = _RecordingHttp()
    handler = VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http))

    request = ServeRequest.of_text("x", conversation_id="c-42", metadata={"agent_id": number})
    [chunk async for chunk in handler.stream_query(request)]

    assert http.urls == [f"https://r/{expected}/c-42/run"]


@pytest.mark.parametrize(
    "template",
    [
        "https://r/{agent_id!r}/{conversation_id}",
        "https://r/{agent_id:>6}/{conversation_id}",
        "https://r/{conversation_id!s:>9}?a={agent_id}",
    ],
    ids=["conversion", "format-spec", "both"],
)
async def test_conversions_and_format_specs_are_rejected_before_sending(template):
    """Java 的后续 URI.create 会拒绝残留占位；提取器的中间字符串不是最终发送行为。"""
    cfg = VersatileConfig(url_template=template)
    http = _RecordingHttp()
    handler = VersatileAgentHandler(cfg, client=VersatileClient(cfg, http_client_factory=lambda: http))

    request = ServeRequest.of_text("x", conversation_id="c-42", metadata={"agent_id": "a7"})
    chunks = []
    with pytest.raises(ValueError, match="占位不支持转换符或格式说明"):
        async for chunk in handler.stream_query(request):
            chunks.append(chunk)
    assert any(chunk.type == QueryChunk.TYPE_ERROR for chunk in chunks)
    assert http.urls == []


class _OldSignatureClient:
    """按加 `agent_id` 之前的签名实现的集成方客户端（`VersatileStreamClient` 的旧方法面）。"""

    def __init__(self) -> None:
        self.calls: list[dict] = []

    def stream(self, *, conversation_id, body, caller_headers=None, caller_params=None):  # noqa: ANN001, ANN201
        self.calls.append({"conversation_id": conversation_id})
        return _frames()


class _KwargsClient:
    def __init__(self) -> None:
        self.calls: list[dict] = []

    def stream(self, **kwargs):  # noqa: ANN003, ANN201
        self.calls.append(kwargs)
        return _frames()


async def _frames():  # noqa: ANN202
    yield {"node_type": "End"}


async def test_a_client_written_against_the_old_signature_still_works():
    """注入的旧签名客户端照常被调用、不收 `agent_id`；收 `**kwargs` 的客户端拿到它。

    **这条判据能失败**：处理器恒传 `agent_id`，旧签名客户端每次调用都抛 TypeError，本轮以错误帧收尾。
    """
    cfg = VersatileConfig(url_template="https://r/{agent_id}/{conversation_id}/run")
    request = ServeRequest.of_text("x", conversation_id="c-42", metadata={"agent_id": "a7"})

    old = _OldSignatureClient()
    chunks = [c async for c in VersatileAgentHandler(cfg, client=old).stream_query(request)]
    assert [c for c in chunks if c.type == QueryChunk.TYPE_ERROR] == [], chunks
    assert old.calls == [{"conversation_id": "c-42"}], old.calls

    new = _KwargsClient()
    [c async for c in VersatileAgentHandler(cfg, client=new).stream_query(request)]
    assert [call.get("agent_id") for call in new.calls] == ["a7"], new.calls
