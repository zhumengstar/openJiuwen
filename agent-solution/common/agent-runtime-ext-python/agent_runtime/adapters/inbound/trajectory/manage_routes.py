# coding: utf-8

"""审计查询端点（DFX-001 批二）：`/manage/trajectory/**` 只读管理面。

**不经 `/a2a` 北向暴露**（version-scope 边界：轨迹输出通道由本特性独立定义）。
端点经两个入口工厂的可选装配参数挂入（`a2a_app.py` / `rest_app.py`，默认不挂）；
鉴权归宿主运维面。

| 端点 | 说明 |
|---|---|
| `GET /manage/trajectory/runs?traceId=...&tenantId=...` | 按 trace_id 重建执行树（节点+边） |
| `GET /manage/trajectory/audit?tenantId=...&conversationId=...` | 按租户+会话回放审计快照 |

**租户作用域是硬边界**：两端点均强制携带 tenantId（缺省 400）并与记录比对——
有记录但无本租户命中返回 403，不泄露他租户记录（回放侧宁可少给也不错给）。
字面量 `"_"` 是**空租户记录的内部哨兵段**（入口未带租户头的落点），不是合法
查询值——显式传 `tenantId=_` 一律 400，否则任何人都能经它读走全部无头请求
的记录。

**定位（安全前提）**：tenantId 比对是**运维面鉴权之后的第二道防线**，不是
授权依据——本端点不认证调用方，鉴权归宿主运维面。节点/快照上的 tenantId
来自入口 `x-tenant-id` 头，其可信度同样取决于前置网关的覆写/清洗
（见 `middleware._tenant_of` 的安全前提）。

**租户证实钩子（`tenant_of`，强于声明-比对）**：宿主运维面有认证主体，
装配时注入 `(request) -> str` 的证实函数后，端点门禁以**证实值**为准——
未证实（证实函数返回空）一律 403（fail-closed）；查询参数 tenantId 与
证实值不符 403；证实值即有效租户（参数可省）。此时客户端声明的 tenantId
不再是授权条件。不注入则保持声明-比对口径（弱前提，见上段）。
"""
from __future__ import annotations

import logging
from typing import Any, Optional

from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route

from agent_runtime.ports.hosting import is_valid_agent_id

_logger = logging.getLogger(__name__)

#: 空租户记录的内部门禁哨兵（audit key 空间的落桶段）——对外查询一律拒绝。
_TENANT_SENTINEL = "_"


def _resolve_tenant(request: Request, tenant_of: Optional[Any]) -> tuple:
    """有效租户判定；(tenant, error_response)——error 非 None 即拒绝。

    注入证实钩子后以证实值为准（fail-closed）；未注入为声明-比对。
    """
    declared = request.query_params.get("tenantId", "")
    if declared == _TENANT_SENTINEL:
        return "", JSONResponse(
            {"error": "tenantId 非法（'_' 为内部保留值）"}, status_code=400
        )
    if tenant_of is not None:
        try:
            attested = str(tenant_of(request) or "")
        except Exception:  # noqa: BLE001  ——证实失败按未证实拒绝（fail-closed）
            _logger.warning("租户证实函数执行失败", exc_info=True)
            attested = ""
        if not attested or attested == _TENANT_SENTINEL:
            return "", JSONResponse({"error": "调用方未通过租户证实"}, status_code=403)
        if declared and declared != attested:
            return "", JSONResponse(
                {"error": "声明租户与证实身份不符"}, status_code=403
            )
        return attested, None
    if not declared:
        return "", JSONResponse({"error": "tenantId 必填"}, status_code=400)
    return declared, None


def _resolve_agent_store(request: Request, resolve_store_by_agent) -> tuple:
    """托管轨迹查询的 `agentId` 选路：返回 (store, error_response)。

    缺参取默认实例；重复出现（即便值相同）→ 400 `Exactly one agentId value
    is required`；单个值非法（含空串、空白）→ 400 `Invalid agent ID`；未知名 →
    404。错误体为 `{"error","reason"}`（无 `type`，上游形态）。
    """
    values = request.query_params.getlist("agentId")
    if not values:
        return resolve_store_by_agent(None), None
    if len(values) != 1:
        return None, JSONResponse(
            {"error": "Exactly one agentId value is required",
             "reason": "HOSTED_AGENT_INVALID"},
            status_code=400,
        )
    agent_id = values[0]
    if not is_valid_agent_id(agent_id):
        return None, JSONResponse(
            {"error": "Invalid agent ID", "reason": "HOSTED_AGENT_INVALID"},
            status_code=400,
        )
    store = resolve_store_by_agent(agent_id)
    if store is None:
        return None, JSONResponse(
            {"error": "Unknown agent", "reason": "HOSTED_AGENT_NOT_FOUND"},
            status_code=404,
        )
    return store, None


def build_trajectory_manage_routes(
    store: Any, *, tenant_of: Optional[Any] = None,
    resolve_store_by_agent: Optional[Any] = None,
) -> list:
    """产出查询路由（store 实现 `TrajectoryStore` 端口）。

    参数 tenant_of：可选的租户证实钩子 `(request) -> str`（宿主按认证身份
    实现，两个入口工厂经 `trajectory_manage_tenant_of` 装配参数透传）——
    语义见模块说明；不注入则保持声明-比对口径。

    参数 resolve_store_by_agent：托管外壳传入的 `agentId -> store` 解析函数
    （Feat-Func-037b §4.9）；`None` 时（旧单实例入口）沿用单个 `store`、不读
    `agentId`。传入时 `store` 仍作默认实例的存储（缺 `agentId` 取它）。
    """

    async def runs(request: Request) -> JSONResponse:
        trace_id = request.query_params.get("traceId", "") or request.query_params.get("trace_id", "")
        if not trace_id:
            return JSONResponse({"error": "traceId 必填"}, status_code=400)
        if resolve_store_by_agent is not None:
            eff_store, error = _resolve_agent_store(request, resolve_store_by_agent)
            if error is not None:
                return error
        else:
            eff_store = store
        tenant, error = _resolve_tenant(request, tenant_of)
        if error is not None:
            return error
        try:
            nodes = await eff_store.list_runs_by_trace(trace_id)
        except Exception:  # noqa: BLE001
            _logger.warning("执行树重建失败（%s）", trace_id, exc_info=True)
            return JSONResponse({"error": "执行树重建失败"}, status_code=500)
        # 租户作用域硬边界（与 audit 端点同口径）：trace 下有节点但无一属于
        # 所声明租户 → 403（不冒充「不存在」——宁可少给也不错给）；
        # trace 真无节点才回 200 空。
        if nodes:
            nodes = [n for n in nodes if str(n.get("tenantId") or "") == tenant]
            if not nodes:
                return JSONResponse(
                    {"error": "该 trace 不属于所声明的租户"}, status_code=403
                )
        edges = [
            {"parentRunId": n.get("parentRunId"), "runId": n.get("runId"), **(n.get("edge") or {})}
            for n in nodes if n.get("edge")
        ]
        return JSONResponse({
            "traceId": trace_id,
            "nodes": [_public_node(n) for n in nodes],
            "edges": edges,
        })

    async def audit(request: Request) -> JSONResponse:
        if resolve_store_by_agent is not None:
            eff_store, error = _resolve_agent_store(request, resolve_store_by_agent)
            if error is not None:
                return error
        else:
            eff_store = store
        tenant, error = _resolve_tenant(request, tenant_of)
        if error is not None:
            return error
        conversation_id = (
            request.query_params.get("conversationId", "")
            or request.query_params.get("conversation_id", "")
        )
        if not conversation_id:
            return JSONResponse({"error": "conversationId 必填"}, status_code=400)
        try:
            snapshots = await eff_store.list_snapshots(tenant, conversation_id)
        except Exception:  # noqa: BLE001
            _logger.warning("审计快照回放失败（%s/%s）", tenant, conversation_id, exc_info=True)
            return JSONResponse({"error": "审计快照回放失败"}, status_code=500)
        if not snapshots:
            # X8：租户作用域硬边界——本租户下无记录时，会话若在**他租户**下有
            # 审计记录即回 403（设计与实现同一口径：不匹配拒绝，不冒充「不存在」）；
            # 真不存在才回 200 空。存在性判定只回布尔，不泄露他租户记录本体。
            try:
                exists_elsewhere = await eff_store.audit_conversation_exists(
                    conversation_id, exclude_tenant=tenant
                )
            except Exception:  # noqa: BLE001
                exists_elsewhere = False
            if exists_elsewhere:
                return JSONResponse(
                    {"error": "该会话不属于所声明的租户"}, status_code=403
                )
        # 回放：按 seq 排序，缺洞显式标记（占位未填充/记录过期的轮次不静默跳过）
        ordered = sorted(snapshots, key=lambda s: int(s.get("seq") or 0))
        rounds: list[dict] = []
        expected = 1
        for snapshot in ordered:
            seq = int(snapshot.get("seq") or 0)
            while expected < seq:
                rounds.append({"seq": expected, "gap": True, "reason": "记录缺失或已过期"})
                expected += 1
            rounds.append(snapshot)
            expected = seq + 1
        return JSONResponse({
            "tenantId": tenant,
            "conversationId": conversation_id,
            "rounds": rounds,
            "round_count": len(rounds),
        })

    return [
        Route("/manage/trajectory/runs", runs, methods=["GET"]),
        Route("/manage/trajectory/audit", audit, methods=["GET"]),
    ]


def _public_node(node: dict) -> dict:
    """节点对外形态：剔除内部索引键。"""
    return {k: v for k, v in node.items() if not k.startswith("_") and k != "edge"}
