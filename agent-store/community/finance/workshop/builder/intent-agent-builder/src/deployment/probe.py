"""最小契约探测与健康聚合（T003，VER-003）。

探测只调用 openJiuwen 既有入口，证明装配复用既有能力而非平行实现：

- AgentApp ``GET /health``（openjiuwen-runtime-service 注册的就绪语义）；
- AgentApp ``POST /reset_conversation``（既有会话生命周期入口）；
- AgentApp ``POST /query``（既有会话入口，校验 SSE 流形状，只读首帧）；
- A2A ``GET /.well-known/agent-card.json``（a2a-sdk 注册的 AgentCard 路由）；
- A2A JSON-RPC 调用入口（以未知方法探测，期望协议级 ``-32601`` 错误，
  不触发任何业务执行）。

受信通道（决策 2）：Orchestrator 槽位的受信入口探测携带启动计划注入的
provisioning token（``Authorization: Bearer``，只进请求头，不进探测结果）；
/health 与 AgentCard 为无鉴权豁免路径。

健康聚合如实呈现：每个槽位独立状态，整体就绪只在全部就绪时为真。
"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field
from typing import Any

import httpx

from deployment.assembly import STATUS_READY, AssemblyReport
from deployment.slots import (
    ENDPOINT_A2A,
    ENDPOINT_AGENT_APP,
    ENV_ORCHESTRATOR_PROVISIONING_TOKEN,
    PROBE_A2A_CARD,
    PROBE_A2A_RPC,
    PROBE_HEALTH,
    PROBE_QUERY,
    PROBE_SESSION,
    LaunchPlan,
)


def _trusted_headers(token: str | None) -> dict[str, str]:
    """受信通道鉴权头（决策 2）；token 只进请求头，不进探测结果。"""
    if not token:
        return {}
    return {"Authorization": f"Bearer {token}"}


@dataclass(frozen=True, slots=True)
class ProbeResult:
    """一次最小契约探测的结果。"""

    probe: str
    ok: bool
    detail: dict[str, Any] = field(default_factory=dict)
    error: str | None = None


def probe_agent_app_health(base_url: str, *, timeout: float = 5.0) -> ProbeResult:
    """GET /health：期望 200 且状态为 healthy（Evaluation 为聚合就绪语义）。"""
    try:
        response = httpx.get(f"{base_url}/health", timeout=timeout)
    except httpx.HTTPError as exc:
        return ProbeResult(PROBE_HEALTH, False, error=f"unreachable: {type(exc).__name__}")
    try:
        body = response.json()
    except json.JSONDecodeError:
        body = {}
    ok = response.status_code == 200 and body.get("status") == "healthy"
    detail = {
        "status_code": response.status_code,
        "status": body.get("status"),
        "app": body.get("app"),
        "agent_loaded": body.get("agent_loaded"),
        "checks": body.get("checks"),
    }
    return ProbeResult(
        PROBE_HEALTH,
        ok,
        detail={k: v for k, v in detail.items() if v is not None},
        error=None if ok else "health endpoint did not report healthy",
    )


def probe_agent_app_session(base_url: str, *, timeout: float = 5.0, token: str | None = None) -> ProbeResult:
    """POST /reset_conversation：既有会话入口，期望 200 + status ok。"""
    payload = {"conversation_id": f"deployment-probe-{uuid.uuid4().hex[:8]}"}
    try:
        response = httpx.post(
            f"{base_url}/reset_conversation",
            json=payload,
            headers=_trusted_headers(token),
            timeout=timeout,
        )
    except httpx.HTTPError as exc:
        return ProbeResult(PROBE_SESSION, False, error=f"unreachable: {type(exc).__name__}")
    ok = response.status_code == 200
    body: dict[str, Any] = {}
    if ok:
        try:
            body = response.json()
        except json.JSONDecodeError:
            ok = False
        ok = ok and body.get("status") == "ok"
    return ProbeResult(
        PROBE_SESSION,
        ok,
        detail={"status_code": response.status_code},
        error=None if ok else "session entry did not acknowledge the conversation reset",
    )


def probe_agent_app_query(base_url: str, *, timeout: float = 10.0, token: str | None = None) -> ProbeResult:
    """POST /query：既有会话入口的最小契约探测。

    只验证传输契约（SSE 流形状 + 首帧可读），立即关闭流；不断言业务内容。
    """
    payload = {
        "messages": [{"role": "user", "content": "deployment contract probe"}],
        "conversation_id": f"deployment-probe-{uuid.uuid4().hex[:8]}",
        "stream": True,
    }
    try:
        with httpx.stream(
            "POST",
            f"{base_url}/query",
            json=payload,
            headers=_trusted_headers(token),
            timeout=timeout,
        ) as response:
            content_type = response.headers.get("content-type", "")
            if response.status_code != 200:
                return ProbeResult(
                    PROBE_QUERY,
                    False,
                    detail={"status_code": response.status_code},
                    error="query entry did not return 200",
                )
            for line in response.iter_lines():
                if line.startswith("data:"):
                    return ProbeResult(
                        PROBE_QUERY,
                        True,
                        detail={"status_code": 200, "content_type": content_type},
                    )
            return ProbeResult(
                PROBE_QUERY,
                False,
                detail={"status_code": 200, "content_type": content_type},
                error="query stream ended without an SSE data frame",
            )
    except httpx.HTTPError as exc:
        return ProbeResult(PROBE_QUERY, False, error=f"unreachable: {type(exc).__name__}")


def probe_a2a_agent_card(a2a_base_url: str, *, timeout: float = 5.0) -> ProbeResult:
    """GET /.well-known/agent-card.json：a2a-sdk 注册的 AgentCard 路由。"""
    url = f"{a2a_base_url}/.well-known/agent-card.json"
    try:
        response = httpx.get(url, timeout=timeout)
    except httpx.HTTPError as exc:
        return ProbeResult(PROBE_A2A_CARD, False, error=f"unreachable: {type(exc).__name__}")
    try:
        card = response.json()
    except json.JSONDecodeError:
        card = {}
    name = card.get("name") if isinstance(card, dict) else None
    ok = response.status_code == 200 and bool(name)
    return ProbeResult(
        PROBE_A2A_CARD,
        ok,
        detail={"status_code": response.status_code, "agent_name": name},
        error=None if ok else "agent card endpoint did not return a valid card",
    )


def probe_a2a_jsonrpc(a2a_base_url: str, *, timeout: float = 5.0, token: str | None = None) -> ProbeResult:
    """POST /a2a/jsonrpc/：以未知方法探测调用入口，期望协议级 -32601。

    不触发任何业务执行；能返回 JSON-RPC 形状的错误即证明入口是
    openJiuwen/a2a-sdk 的既有 JSON-RPC 路由。
    """
    payload = {
        "jsonrpc": "2.0",
        "id": uuid.uuid4().hex,
        "method": "deployment/contract-probe",
        "params": {},
    }
    url = f"{a2a_base_url}/a2a/jsonrpc/"
    try:
        response = httpx.post(url, json=payload, headers=_trusted_headers(token), timeout=timeout)
    except httpx.HTTPError as exc:
        return ProbeResult(PROBE_A2A_RPC, False, error=f"unreachable: {type(exc).__name__}")
    try:
        body = response.json()
    except json.JSONDecodeError:
        body = {}
    error = body.get("error") if isinstance(body, dict) else None
    code = error.get("code") if isinstance(error, dict) else None
    ok = response.status_code == 200 and code == -32601
    return ProbeResult(
        PROBE_A2A_RPC,
        ok,
        detail={"status_code": response.status_code, "jsonrpc_error_code": code},
        error=None if ok else "jsonrpc entry did not answer with protocol error -32601",
    )


_PROBE_FUNCS = {
    PROBE_HEALTH: probe_agent_app_health,
    PROBE_SESSION: probe_agent_app_session,
    PROBE_QUERY: probe_agent_app_query,
    PROBE_A2A_CARD: probe_a2a_agent_card,
    PROBE_A2A_RPC: probe_a2a_jsonrpc,
}


def _endpoint_base_url(launch: LaunchPlan, probe_kind: str) -> str | None:
    kind = ENDPOINT_A2A if probe_kind in {PROBE_A2A_CARD, PROBE_A2A_RPC} else ENDPOINT_AGENT_APP
    for ep in launch.endpoints:
        if ep.kind == kind:
            return ep.base_url
    return None


def run_contract_probes(launch: LaunchPlan) -> list[ProbeResult]:
    """按槽位声明的探测形态逐项执行最小契约探测。

    受信通道（决策 2）：启动计划经环境变量注入的 provisioning token 由
    Runtime 侧探测携带（``Authorization: Bearer``），只进请求头。
    """
    token = launch.env.get(ENV_ORCHESTRATOR_PROVISIONING_TOKEN)
    results: list[ProbeResult] = []
    for probe_kind in launch.probes:
        base_url = _endpoint_base_url(launch, probe_kind)
        if base_url is None:
            results.append(ProbeResult(probe_kind, False, error="slot exposes no matching endpoint"))
            continue
        probe_func = _PROBE_FUNCS[probe_kind]
        if probe_kind in {PROBE_SESSION, PROBE_QUERY, PROBE_A2A_RPC}:
            results.append(probe_func(base_url, token=token))
        else:
            results.append(probe_func(base_url))
    return results


def collect_health(report: AssemblyReport) -> dict[str, Any]:
    """健康聚合：逐项独立状态如实呈现，不虚假汇总。

    未启动/失败/未实现的槽位原样呈现其装配状态；已就绪槽位按其形态
    查询健康入口（AgentApp /health 或 A2A AgentCard）。
    """
    slots: dict[str, Any] = {}
    for name, slot_report in report.slots.items():
        entry: dict[str, Any] = {"status": slot_report.status}
        if slot_report.error is not None:
            entry["error"] = slot_report.error.to_dict()
        if slot_report.status == STATUS_READY and slot_report.launch is not None:
            probes: dict[str, Any] = {}
            for probe_kind in slot_report.launch.probes:
                if probe_kind not in {PROBE_HEALTH, PROBE_A2A_CARD}:
                    continue
                base_url = _endpoint_base_url(slot_report.launch, probe_kind)
                if base_url is None:
                    continue
                result = _PROBE_FUNCS[probe_kind](base_url)
                probes[probe_kind] = {"ok": result.ok, **result.detail}
                if result.error:
                    probes[probe_kind]["error"] = result.error
                if not result.ok:
                    entry["status"] = "unhealthy"
            entry["probes"] = probes
        slots[name] = entry
    return {
        "overall_ready": report.overall_ready and all(item["status"] == STATUS_READY for item in slots.values()),
        "slots": slots,
    }
