# coding: utf-8

"""DFX-001 批二：标识归一、出站传播与审计查询端点判据。

- traceparent 解析：合法续根、非法降级、全零非法；
- 四级归一：①header 真实续根 ②metadata 合成父 ③快照/run 节点读回 ④降级生成+标记；
- 传播副索引：登记/查找/容量逐出；hook 按注册注入 traceparent（含 span_id=当前 span）；
- 查询端点：runs 按 trace 重建、audit 按 seq 回放含缺洞标记、租户必填。
"""
from __future__ import annotations

import hashlib
import json

import pytest

from agent_runtime.adapters.inbound.trajectory.identity import (
    parse_traceparent,
    resolve_identity,
    synthesize_remote_parent,
)
from agent_runtime.adapters.inbound.trajectory.manage_routes import (
    build_trajectory_manage_routes,
)
from agent_runtime.adapters.outbound.trajectory.propagation import (
    PropagationIndex,
    attach_traceparent,
    make_traceparent_hook,
)
from agent_runtime.adapters.outbound.trajectory.store import RedisTrajectoryStore

_TTL = 604800

# W3C traceparent trace-id 为 32 位 hex；运行期派生（非密码学用途），sha256 同时避开 hex 字面量 AK 误报与 sha1 弱哈希误报
_TID = hashlib.sha256(b"agent-solution test trace-id").hexdigest()[:32]
_SID = "00f067aa0ba902b7"


# ── traceparent 解析 ──
def test_parse_valid_traceparent() -> None:
    ctx = parse_traceparent(f"00-{_TID}-{_SID}-01")
    assert ctx is not None
    assert f"{ctx.trace_id:032x}" == _TID
    assert f"{ctx.span_id:016x}" == _SID
    assert ctx.is_remote


def test_parse_invalid_and_zero_traceparent() -> None:
    assert parse_traceparent("not-a-traceparent") is None
    assert parse_traceparent(f"00-{'0'*32}-{_SID}-01") is None
    assert parse_traceparent(f"00-{_TID}-{'0'*16}-01") is None
    assert parse_traceparent("") is None


def test_synthesize_remote_parent_accepts_hex_and_rejects_garbage() -> None:
    ctx = synthesize_remote_parent(_TID)
    assert ctx is not None and ctx.trace_id == int(_TID, 16)
    assert ctx.span_id != 0
    # 非 hex 业务标识：确定性哈希映射（同标识同 trace），不拒绝
    hashed = synthesize_remote_parent("not-hex-!!")
    assert hashed is not None
    assert synthesize_remote_parent("not-hex-!!").trace_id == hashed.trace_id
    # 空与全零仍拒绝（无源可溯）
    assert synthesize_remote_parent("0" * 32) is None
    assert synthesize_remote_parent("") is None


# ── 四级归一 ──
def _scope(headers: dict, path: str = "/a2a/") -> dict:
    return {
        "type": "http",
        "path": path,
        "headers": [(k.encode(), v.encode()) for k, v in headers.items()],
    }


async def test_level1_traceparent_wins() -> None:
    identity = await resolve_identity(
        _scope({"traceparent": f"00-{_TID}-{_SID}-01", "trace_id": "should-lose"}),
        b"{}",
    )
    assert identity.trace_id == _TID
    assert identity.degraded is False
    assert identity.source == "traceparent"
    assert identity.parent_context is not None and f"{identity.parent_context.span_id:016x}" == _SID


async def test_level2_metadata_key() -> None:
    identity = await resolve_identity(_scope({"x-trace-id": "biz-trace-9"}), b"{}")
    assert identity.trace_id == "biz-trace-9"
    assert identity.source == "metadata"
    assert identity.degraded is False
    # ②级合成父：非 hex 业务标识经确定性哈希映射为 OTel trace_id，
    # 同标识同 trace（确定性）；span_id 非零（悬空父，如实登记）
    assert identity.parent_context is not None
    assert identity.parent_context.span_id != 0

    again = await resolve_identity(_scope({"x-trace-id": "biz-trace-9"}), b"{}")
    assert again.parent_context.trace_id == identity.parent_context.trace_id


async def test_level3_snapshot_lookup_reuse() -> None:
    async def lookup(context_id: str, task_id: str) -> str:
        return "reused-trace-1" if context_id == "conv-1" else ""

    identity = await resolve_identity(
        _scope({}, path="/v1/p/agents/a/conversations/conv-1"),
        b"{}",
        snapshot_lookup=lookup,
    )
    assert identity.trace_id == "reused-trace-1"
    assert identity.source == "snapshot"
    assert identity.degraded is False


async def test_level4_degraded_generation() -> None:
    identity = await resolve_identity(_scope({}), b"{}")
    assert identity.degraded is True
    assert identity.source == "degraded"
    assert len(identity.trace_id) == 32
    int(identity.trace_id, 16)  # W3C hex 形态


async def test_snapshot_lookup_failure_falls_back_to_degraded() -> None:
    async def lookup(context_id: str, task_id: str) -> str:
        raise RuntimeError("Redis down")

    identity = await resolve_identity(_scope({}), b"{}", snapshot_lookup=lookup)
    assert identity.degraded is True


# ── 传播副索引与 hook ──
def test_index_register_lookup_and_eviction() -> None:
    index = PropagationIndex(capacity=2)
    index.register("a", "t1")
    index.register("b", "t2")
    index.register("c", "t3")  # 逐出 a
    assert index.lookup("a") == ""
    assert index.lookup("b") == "t2"
    assert index.lookup("c") == "t3"
    index.register("b", "t2-new")  # 覆盖不逐出
    assert index.lookup("b") == "t2-new"


class _FakeRequest:
    def __init__(self, context_id: str) -> None:
        self.content = json.dumps({"params": {"message": {"contextId": context_id}}}).encode()
        self.headers: dict = {}


async def test_hook_leaves_the_body_alone_so_a_later_signing_hook_matches_the_wire() -> None:
    """宿主排在轨迹钩子之后、按 `request.content` 签名：签的体必须就是线路上的体。

    镜像检视 2026-10-27 实测：钩子改体时只能换发送用的 `stream`，`request.content` 仍是旧体，签旧发新，对端验签
    失败（HTTP 401）。现在钩子只写 traceparent 头，parent_run_id 在构造请求时已进体（见下一条）。

    期望值手写：对端按线路上读到的体算摘要，与签名头相等（200）；体与发出时的载荷相同；traceparent 以 `00-` 开头。
    """
    import httpx
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    index = PropagationIndex()
    index.register("conv-1", _TID, "task-9#2")
    seen: dict = {}

    async def _peer(request: httpx.Request) -> httpx.Response:
        stream = request.stream
        assert isinstance(stream, httpx.AsyncByteStream), f"带体的请求线路上应为异步字节流，实得 {type(stream)}"
        wire = b"".join([chunk async for chunk in stream])  # 线路上的体
        seen["body"] = wire
        seen["traceparent"] = request.headers.get("traceparent", "")
        return httpx.Response(200 if hashlib.sha256(wire).hexdigest() == request.headers["x-body-sha256"] else 401)

    async def _sign(request: httpx.Request) -> None:
        request.headers["X-Body-SHA256"] = hashlib.sha256(request.content).hexdigest()

    payload = {"jsonrpc": "2.0", "id": "1", "method": "SendMessage",
               "params": {"message": {"contextId": "conv-1", "metadata": {"parent_run_id": "task-9#2"}}}}
    async with httpx.AsyncClient(transport=httpx.MockTransport(_peer)) as client:
        attach_traceparent(client, index)
        client.event_hooks["request"].append(_sign)
        with SdkTP().get_tracer("t").start_as_current_span("sub_agent.dispatch"):
            resp = await client.post("http://remote-agent/a2a/", json=payload)  # NOSONAR(S5332)
    assert resp.status_code == 200, "后面的钩子签的体与线路上的体不一致"
    assert json.loads(seen["body"]) == payload
    assert seen["traceparent"].startswith("00-")


async def test_client_writes_parent_run_id_into_the_outbound_message() -> None:
    """远端客户端构造请求时把副索引给的 parent_run_id 写进 `params.message.metadata`（入站归一点读这里）。

    期望值手写：登记了父 run 的会话带 `{"parent_run_id": "task-9#2"}`；登记了但没有父 run 的、没登记的都不带。
    """
    from google.protobuf.json_format import MessageToDict

    from agent_runtime.adapters.outbound.remote.client import RemoteAgentClient

    index = PropagationIndex()
    index.register("conv-1", _TID, "task-9#2")
    index.register("conv-2", _TID, "")
    sent: list = []

    class _Sdk:
        async def send_message(self, request):  # noqa: ANN001, ANN202
            sent.append(MessageToDict(request, preserving_proto_field_name=True))
            for _ in ():
                yield

    for context_id in ("conv-1", "conv-2", "conv-9"):
        client = RemoteAgentClient(_Sdk(), message_metadata_for=index.message_metadata_for)
        async for _ in client.stream("hi", context_id=context_id):
            pass
    assert [body["message"].get("metadata") for body in sent] == [{"parent_run_id": "task-9#2"}, None, None], sent


async def test_hook_injects_traceparent_with_current_span() -> None:
    from opentelemetry.sdk.trace import TracerProvider as SdkTP

    index = PropagationIndex()
    index.register("conv-1", _TID)
    hook = make_traceparent_hook(index)
    tracer = SdkTP().get_tracer("t")
    with tracer.start_as_current_span("sub_agent.dispatch") as span:
        request = _FakeRequest("conv-1")
        await hook(request)
    header = request.headers.get("traceparent", "")
    assert header.startswith("00-")
    parts = header.split("-")
    assert len(parts) == 4
    assert parts[2] == f"{span.get_span_context().span_id:016x}"


async def test_hook_skips_unregistered_and_invalid_context() -> None:
    index = PropagationIndex()
    hook = make_traceparent_hook(index)
    request = _FakeRequest("never-registered")
    await hook(request)
    assert "traceparent" not in request.headers


def test_attach_traceparent_on_httpx_like_client() -> None:
    class _Client:
        def __init__(self) -> None:
            self.event_hooks: dict = {}

    client = _Client()
    index = PropagationIndex()
    attach_traceparent(client, index)
    assert len(client.event_hooks["request"]) == 1
    attach_traceparent(client, index)  # 幂等
    assert len(client.event_hooks["request"]) == 1


# ── 查询端点 ──
def _make_store() -> RedisTrajectoryStore:
    import fakeredis.aioredis

    from agent_runtime.adapters.outbound.cache_redis.standalone import (
        StandaloneRuntimeRedisClient,
    )

    return RedisTrajectoryStore(StandaloneRuntimeRedisClient(fakeredis.aioredis.FakeRedis(decode_responses=False)))


class _Req:
    def __init__(self, params: dict) -> None:
        self.query_params = params


async def _call(routes, path: str, params: dict):
    route = next(r for r in routes if r.path == path)
    return await route.endpoint(_Req(params))


async def test_runs_endpoint_rebuilds_tree() -> None:
    store = _make_store()
    await store.put_run_node("t-1#1", {"kind": "local", "traceId": "t-1", "parentRunId": "",
                                     "tenantId": "t1"}, ttl_s=_TTL)
    await store.put_run_node("r-1#1", {"kind": "remote", "traceId": "t-1", "parentRunId": "t-1#1",
                                     "tenantId": "t1"}, ttl_s=_TTL)
    await store.put_run_edge("t-1#1", "r-1#1", {"toolCallId": "call-1"}, ttl_s=_TTL)
    await store.index_run("t-1#1", trace_id="t-1", parent_run_id="", conversation_id="c", ttl_s=_TTL)
    await store.index_run("r-1#1", trace_id="t-1", parent_run_id="t-1#1", conversation_id="c", ttl_s=_TTL)

    routes = build_trajectory_manage_routes(store)
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1", "tenantId": "t1"})
    body = json.loads(resp.body)
    assert len(body["nodes"]) == 2
    assert body["edges"][0]["toolCallId"] == "call-1"


async def test_runs_endpoint_requires_trace_id() -> None:
    routes = build_trajectory_manage_routes(_make_store())
    resp = await _call(routes, "/manage/trajectory/runs", {})
    assert resp.status_code == 400


# ── runs 端点租户作用域（与 audit 端点同一条硬边界）──
async def test_runs_endpoint_requires_tenant_id() -> None:
    routes = build_trajectory_manage_routes(_make_store())
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1"})
    assert resp.status_code == 400


async def test_runs_endpoint_cross_tenant_returns_403() -> None:
    """trace 下有节点但无一属于所声明租户 → 403（不冒充「不存在」）。"""
    store = _make_store()
    await store.put_run_node("t-1#1", {"kind": "local", "traceId": "t-1", "parentRunId": "",
                                     "tenantId": "t2"}, ttl_s=_TTL)
    await store.index_run("t-1#1", trace_id="t-1", parent_run_id="", conversation_id="c", ttl_s=_TTL)

    routes = build_trajectory_manage_routes(store)
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1", "tenantId": "t1"})
    assert resp.status_code == 403


async def test_runs_endpoint_unknown_trace_returns_200_empty() -> None:
    routes = build_trajectory_manage_routes(_make_store())
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "nobody", "tenantId": "t1"})
    assert resp.status_code == 200
    body = json.loads(resp.body)
    assert body["nodes"] == [] and body["edges"] == []


@pytest.mark.parametrize("path,params", [
    ("/manage/trajectory/runs", {"traceId": "t-1", "tenantId": "_"}),
    ("/manage/trajectory/audit", {"tenantId": "_", "conversationId": "conv-1"}),
])
async def test_manage_endpoints_reject_sentinel_tenant(path, params) -> None:
    """字面量 '_' 是空租户记录的内部哨兵段——显式查询它即可读走全部
    无租户头请求的记录，两端点一律 400（评审二轮实证的可猜中越权路径）。
    """
    routes = build_trajectory_manage_routes(_make_store())
    resp = await _call(routes, path, params)
    assert resp.status_code == 400


# ── 租户证实钩子（tenant_of）：门禁以证实值为准，声明值不再是授权条件 ──
async def _store_with_t2_data():
    store = _make_store()
    await store.put_run_node("t-1#1", {"kind": "local", "traceId": "t-1", "parentRunId": "",
                                     "tenantId": "t2"}, ttl_s=_TTL)
    await store.index_run("t-1#1", trace_id="t-1", parent_run_id="", conversation_id="c", ttl_s=_TTL)
    seq = await store.claim_snapshot_seq("t2", "conv-1", ttl_s=_TTL)
    await store.put_snapshot("t2", "conv-1", seq, {"seq": seq, "finalState": "completed"}, ttl_s=_TTL)
    return store


async def test_tenant_of_attested_identity_governs() -> None:
    """注入证实钩子：证实身份 t2 的调用方免声明直查自己的记录。"""
    routes = build_trajectory_manage_routes(
        await _store_with_t2_data(), tenant_of=lambda request: "t2"
    )
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1"})
    assert resp.status_code == 200
    assert len(json.loads(resp.body)["nodes"]) == 1
    resp = await _call(routes, "/manage/trajectory/audit", {"conversationId": "conv-1"})
    assert resp.status_code == 200
    assert json.loads(resp.body)["round_count"] == 1


async def test_tenant_of_rejects_mismatched_declaration() -> None:
    """证实 t1 却声明 t2（想越权读 t2 的记录）→ 403——声明值不再构成授权。"""
    routes = build_trajectory_manage_routes(
        await _store_with_t2_data(), tenant_of=lambda request: "t1"
    )
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1", "tenantId": "t2"})
    assert resp.status_code == 403
    # 不声明则按证实值 t1 判定：trace 下无 t1 节点 → 同样 403（不冒充不存在）
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1"})
    assert resp.status_code == 403


async def test_tenant_of_unattested_caller_fail_closed() -> None:
    """证实函数给不出身份（含执行抛错）→ 一律 403，不回退声明-比对。"""
    routes = build_trajectory_manage_routes(
        await _store_with_t2_data(), tenant_of=lambda request: ""
    )
    resp = await _call(routes, "/manage/trajectory/audit", {"tenantId": "t2", "conversationId": "conv-1"})
    assert resp.status_code == 403

    def _boom(request):
        raise RuntimeError("auth context broken")

    routes = build_trajectory_manage_routes(
        await _store_with_t2_data(), tenant_of=_boom
    )
    resp = await _call(routes, "/manage/trajectory/runs", {"traceId": "t-1", "tenantId": "t2"})
    assert resp.status_code == 403


async def test_audit_endpoint_replays_with_gap_marks() -> None:
    store = _make_store()
    await store.put_snapshot("t1", "conv-1", 1, {"seq": 1, "finalState": "completed"}, ttl_s=_TTL)
    await store.put_snapshot("t1", "conv-1", 3, {"seq": 3, "finalState": "completed"}, ttl_s=_TTL)

    routes = build_trajectory_manage_routes(store)
    resp = await _call(routes, "/manage/trajectory/audit", {"tenantId": "t1", "conversationId": "conv-1"})
    body = json.loads(resp.body)
    assert [r["seq"] for r in body["rounds"]] == [1, 2, 3]
    assert body["rounds"][1]["gap"] is True  # seq=2 缺洞显式标记
    assert body["rounds"][2]["finalState"] == "completed"


async def test_audit_endpoint_requires_tenant_and_conversation() -> None:
    routes = build_trajectory_manage_routes(_make_store())
    resp = await _call(routes, "/manage/trajectory/audit", {"tenantId": "t1"})
    assert resp.status_code == 400


# ── X8：租户作用域硬边界 ──
async def test_audit_endpoint_cross_tenant_returns_403() -> None:
    store = _make_store()
    # 会话在 t2 下有审计（claim 推进 latest 索引），用 t1 查 → 403
    seq = await store.claim_snapshot_seq("t2", "conv-1", ttl_s=_TTL)
    await store.put_snapshot("t2", "conv-1", seq, {"seq": seq, "finalState": "completed"}, ttl_s=_TTL)

    routes = build_trajectory_manage_routes(store)
    resp = await _call(routes, "/manage/trajectory/audit", {"tenantId": "t1", "conversationId": "conv-1"})
    assert resp.status_code == 403


async def test_audit_endpoint_unknown_conversation_returns_200_empty() -> None:
    store = _make_store()
    routes = build_trajectory_manage_routes(store)
    resp = await _call(routes, "/manage/trajectory/audit", {"tenantId": "t1", "conversationId": "nobody"})
    assert resp.status_code == 200
    body = json.loads(resp.body)
    assert body["rounds"] == [] and body["round_count"] == 0


# ── X9：parent_run_id 传播 ──
async def test_identity_reads_parent_run_id_from_body() -> None:
    body = json.dumps({
        "params": {"message": {"metadata": {"parent_run_id": "parent-task-9#2"}}},
    }).encode()
    identity = await resolve_identity(
        _scope({"traceparent": f"00-{_TID}-{_SID}-01"}), body,
    )
    assert identity.parent_run_id == "parent-task-9#2"
    # ②级同样携带
    identity2 = await resolve_identity(_scope({"x-trace-id": "biz-9"}), body)
    assert identity2.parent_run_id == "parent-task-9#2"
    # 无该键时恒空串
    identity3 = await resolve_identity(_scope({}), b"{}")
    assert identity3.parent_run_id == ""


async def test_level2_rest_body_top_level_keys() -> None:
    """H-1：REST body 顶层四键（存量主形态）在归一点可读——漏读即降级断链。"""
    for key in ("trace_id", "traceid", "x-trace-id", "x-request-id"):
        body = json.dumps({key: f"biz-{key}", "query": "余额"}).encode()
        identity = await resolve_identity(
            _scope({}, path="/v1/p/agents/a/conversations/conv-1"), body,
        )
        assert identity.trace_id == f"biz-{key}", key
        assert identity.source == "metadata"
        assert identity.degraded is False
    # A2A metadata 键优先于 body 顶层词表
    both = json.dumps({
        "params": {"message": {"metadata": {"trace_id": "a2a-wins"}}},
        "trace_id": "top-level-loses",
    }).encode()
    identity = await resolve_identity(_scope({}), both)
    assert identity.trace_id == "a2a-wins"
