# -*- coding: utf-8 -*-
"""报告发布状态机 API（REQ-0060/0065/0068）：draft→tech_review→expert_review→frozen→published。

M2-C：冻结时 payload hash 固化（REQ-0060 冻结不可变）；冻结后改 payload 409；
撤回保留历史痕迹。
R05 §4.3：报告创建的证据来源由服务端解析——source=business_review 必须指向已冻结复核，
材料快照与 hash 由服务端重算，前端自报无效；pilot 发布证据必须解析真实实体，不可解析一律阻断。
R05/N01：报告详情按客户绑定做对象授权校验。
R06 §4.1：材料解析统一覆盖全部写入出口（create/update/new_revision）——
source=business_review 的报告在任何写入出口都不能携带自报 snapshot/revision/material_hash，
一律服务端按 review_id 重算覆盖；冻结/发布前核验材料 hash 与冻结记录一致。
R06 §4.2：报告清单按客户授权 SQL 过滤，不泄露无权客户的报告元数据。
R06 §4.3：服务端生成 effective_outputs（引擎原值 → 专家调整后最终采用值），
消费者（预览/打印/导出）统一读 effective_outputs，不静默吞专家意见。
R08 §3.1/§3.2（PBA-20261021-R08）：来源绑定由服务端已存储的 review_id 决定——
update/new_revision/freeze/publish 全部出口按绑定强制权威解析，请求删/改 source
不能解除绑定；报告清单对旧空 client_id 行按绑定归属过滤，与详情授权一致。
"""
from __future__ import annotations

import hashlib
import json
import math

from fastapi import APIRouter, Request
from pydantic import BaseModel, Field, ValidationError as PydanticValidationError

from ..auth import audit, current_principal
from ..access import check_client_access, filter_accessible_clients
from ..db import (
    BusinessReviewRow,
    ClientProfileRow,
    EvalRunRow,
    PairAdjudicationRow,
    PairRevisionRow,
    PilotPairRow,
    ProtocolRow,
    ReportRow,
    AnalysisRow,
    db_session,
    new_id,
    utcnow,
)
from ..errors import ConflictError, ForbiddenError, NotFoundError, ValidationError
from ..evaluation.pair import TimingRecord
from ..evaluation.protocol import scope_matches_protocol
from ..rbac import check_permission

router = APIRouter()

# 五态发布链（不可跳跃）+ 撤回
TRANSITIONS = {
    "draft": {"tech_review"},
    "tech_review": {"draft", "expert_review"},
    "expert_review": {"draft", "frozen"},
    "frozen": {"published", "retracted"},
    "published": {"retracted"},
    "retracted": set(),
}

# 状态门禁：角色约束（REQ-0065 不同人/角色）
TRANSITION_ROLES = {
    "draft->tech_review": {"admin", "reviewer"},
    "tech_review->draft": {"admin", "reviewer"},
    "tech_review->expert_review": {"admin", "expert"},
    "expert_review->draft": {"admin", "expert"},
    "expert_review->frozen": {"admin", "expert"},
    "frozen->published": {"publisher"},
    "frozen->retracted": {"admin", "publisher"},
    "published->retracted": {"admin", "publisher"},
}


class CreateReportRequest(BaseModel):
    report_type: str = Field(pattern="^(demo|tech_eval|pilot|formal)$")
    payload: dict = {}


def _resolve_report_client(session, row: ReportRow) -> str:
    """解析报告的客户绑定：优先行内 client_id（新报告），回退 payload 声明
    （source=business_review 时按 review_id 反查权威归属，不信任 payload 自报）。"""
    if row.client_id:
        return row.client_id
    payload = json.loads(row.payload or "{}")
    if payload.get("review_id"):
        review = session.get(BusinessReviewRow, payload["review_id"])
        return review.client_id if review else ""
    return str(payload.get("client_id") or "")


def _bound_review_id(payload: dict) -> str:
    """R08 §3.1：已存储报告的绑定来源——payload 内固化的 review_id 即服务端绑定，
    不依赖可写的 source 字段（删/改 source 不能解除绑定）。"""
    return str(payload.get("review_id") or "")


def _apply_bound_material(session, principal, payload: dict, bound_review_id: str) -> dict:
    """R08 §3.1：按服务端绑定强制权威解析——绑定报告的任何写入出口
    （update/new_revision/freeze/publish）都不能因请求删/改 source 而跳过。
    允许携带说明类字段（note 等），材料字段一律以绑定复核的权威值为准。"""
    review = session.get(BusinessReviewRow, bound_review_id)
    if review is None:
        raise NotFoundError(f"报告绑定的业务复核 {bound_review_id} 不存在；来源绑定失效，须重建报告")
    check_client_access(session, principal, review.client_id)
    if review.state != "frozen":
        raise ConflictError(
            f"业务复核 {bound_review_id} 状态为 {review.state}，只有 frozen（已冻结并固化 hash）的材料可写入报告"
        )
    material = json.loads(review.material or "{}")
    revision = json.loads(review.revision_payload or "{}") or None
    from .reviews import _material_hash

    server_hash = _material_hash({"snapshot": material, "revision": revision})
    if review.material_hash and server_hash != review.material_hash:
        raise ConflictError("服务端重算的材料 hash 与冻结记录不一致，拒绝写入（材料可能被篡改）")
    payload["source"] = "business_review"
    payload["review_id"] = bound_review_id
    payload["snapshot"] = material
    payload["revision"] = revision
    payload["material_hash"] = server_hash
    payload["effective_outputs"] = _effective_outputs(material, revision)
    return payload


def _review_client_id(session, review_id: str) -> str:
    """按 review_id 反查权威客户归属（不存在返回空）。"""
    review = session.get(BusinessReviewRow, review_id)
    return review.client_id if review else ""


def _force_resolve_material(session, principal, payload: dict, review_id: str) -> dict:
    """R11 §4.3.A：按显式 review_id 强制服务端权威解析——不看请求 source 字段。

    换 review 的修订写入即权威重算：snapshot/revision/material_hash/effective_outputs
    一律由服务端按 review_id 生成并覆盖自报值（自报伪值不能先存入再等冻结阻断）。
    校验口径与 _apply_bound_material 一致：存在、授权、frozen、hash 一致。
    """
    review = session.get(BusinessReviewRow, review_id)
    if review is None:
        raise NotFoundError(f"业务复核 {review_id} 不存在；报告不能引用不存在的材料来源")
    check_client_access(session, principal, review.client_id)
    if review.state != "frozen":
        raise ConflictError(
            f"业务复核 {review_id} 状态为 {review.state}，只有 frozen（已冻结并固化 hash）的材料可写入报告"
        )
    material = json.loads(review.material or "{}")
    revision = json.loads(review.revision_payload or "{}") or None
    from .reviews import _material_hash

    server_hash = _material_hash({"snapshot": material, "revision": revision})
    if review.material_hash and server_hash != review.material_hash:
        raise ConflictError("服务端重算的材料 hash 与冻结记录不一致，拒绝写入（材料可能被篡改）")
    payload["source"] = "business_review"
    payload["review_id"] = review_id
    payload["snapshot"] = material
    payload["revision"] = revision
    payload["material_hash"] = server_hash
    payload["effective_outputs"] = _effective_outputs(material, revision)
    return payload


def _guard_report_access(session, principal, row: ReportRow) -> None:
    """R05/N01：绑定了客户的报告详情须通过对象授权；无绑定报告（租户级工件）不限制。"""
    client_id = _resolve_report_client(session, row)
    if client_id:
        check_client_access(session, principal, client_id)


def _effective_outputs(snapshot: dict, revision: dict | None) -> dict:
    """R06 §4.3：有效采用值合同——引擎原值 + 专家调整后的最终采用值。

    effective_outputs.field = {"engine": 原值, "adopted": 最终采用值, "adjusted": 是否调整}；
    adjust 时 adopted=new_value，accept/as_is 时 adopted=engine 原值。
    消费者（预览/打印/导出）一律读本字段，旧 revision.revised_value 不再生产。

    FEAT-20261024-30（R23/SAA-ADOPTED-OUTPUT）：SAA 材料在顶层数值合同之外
    生成 adopted_allocation——服务端从 snapshot+revision 权威重推导的类型化采用对象
    （selected_candidate_id/engine_weights/adopted_weights/复算指标/约束校验状态），
    报告消费者统一读取它，不再从 revision 字符串自行拼"最终采用值"。
    重推导失败（遗留非法材料/修订形态不完整）时抛错——建报告/冻结/发布各入口
    由此阻断，不静默产出无采用组合的 SAA 报告。
    """
    outputs = (snapshot or {}).get("outputs") or {}
    effective: dict = {}
    revision = revision or {}
    final_adopted = revision.get("final_adopted") or {}
    adjusted_path = final_adopted.get("field_path") if final_adopted.get("mode") == "field" else None
    for key, value in outputs.items():
        if isinstance(value, (int, float)) and not isinstance(value, bool):
            if adjusted_path and adjusted_path.replace("outputs.", "", 1) == key:
                effective[key] = {"engine": value, "adopted": revision.get("new_value", value), "adjusted": True}
            else:
                effective[key] = {"engine": value, "adopted": value, "adjusted": False}
    # FEAT-20261024-30：SAA 采用对象——snapshot 含候选即 SAA 材料
    from .reviews import _rebuild_saa_adopted, _saa_candidates

    if _saa_candidates(snapshot or {}):
        adopted, violations = _rebuild_saa_adopted(snapshot or {}, revision)
        if violations or adopted is None:
            raise ValidationError(
                "SAA 材料无法推导最终采用组合（评审 R23/SAA-ADOPTED-OUTPUT：报告必须有"
                "独立、完整、被校验的采用对象；遗留非法/不完整修订材料不能建报告）："
                f"{'；'.join(violations) or '修订无采用组合信息'}"
            )
        effective["adopted_allocation"] = adopted
    effective["_decision"] = {
        "decision": revision.get("decision"),
        "expert": revision.get("expert"),
        "at": revision.get("at"),
        "reason": revision.get("reason"),
        "mode": final_adopted.get("mode"),
    }
    return effective


def _resolve_source_material(session, principal, payload: dict) -> tuple[dict, str]:
    """R06 §4.1：统一服务端材料解析器——全部写入出口（create/update/new_revision）共用。

    source=business_review 时：校验 review 存在、对象授权、状态 frozen、
    服务端重算材料 hash 与冻结记录一致；snapshot/revision/material_hash/effective_outputs
    一律由服务端权威生成并覆盖 payload 自报值（自报值不可信）。
    返回 (权威 payload, client_id)；非 business_review 来源原样放行（租户级工件）。
    """
    source = payload.get("source")
    if not source:
        return payload, ""
    if source != "business_review":
        raise ValidationError(f"未知报告来源 {source}；可用：business_review（服务端解析）或无来源（租户级工件）")
    review_id = str(payload.get("review_id") or "")
    if not review_id:
        raise ValidationError("source=business_review 必须携带 review_id")
    review = session.get(BusinessReviewRow, review_id)
    if review is None:
        raise NotFoundError(f"业务复核 {review_id} 不存在；报告不能引用不存在的材料来源")
    check_client_access(session, principal, review.client_id)
    if review.state != "frozen":
        raise ConflictError(
            f"业务复核 {review_id} 状态为 {review.state}，只有 frozen（已冻结并固化 hash）的材料可写入报告"
        )
    material = json.loads(review.material or "{}")
    revision = json.loads(review.revision_payload or "{}") or None
    from .reviews import _material_hash

    server_hash = _material_hash({"snapshot": material, "revision": revision})
    if review.material_hash and server_hash != review.material_hash:
        raise ConflictError("服务端重算的材料 hash 与冻结记录不一致，拒绝写入（材料可能被篡改）")
    # 服务端权威字段覆盖（自报 snapshot/revision/material_hash 全部不信任）
    payload["snapshot"] = material
    payload["revision"] = revision
    payload["material_hash"] = server_hash
    payload["effective_outputs"] = _effective_outputs(material, revision)
    return payload, review.client_id


@router.post("/api/reports")
def create_report(body: CreateReportRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "report:transition")
    payload = dict(body.payload or {})
    client_id = ""
    # R06 §4.1：统一材料解析（create/update/new_revision 同一函数，自报值一律覆盖）
    with db_session() as session:
        payload, resolved_client = _resolve_source_material(session, principal, payload)
        if resolved_client:
            client_id = resolved_client
        elif str(payload.get("client_id") or ""):
            # 自报客户绑定的非复核报告：校验授权后按声明绑定
            declared = str(payload["client_id"])
            check_client_access(session, principal, declared)
            client_id = declared
    with db_session() as session:
        report = ReportRow(
            id=new_id("report"),
            report_type=body.report_type,
            payload=json.dumps(payload, ensure_ascii=False),
            client_id=client_id,
        )
        session.add(report)
        audit(session, actor=principal.username, action="report.create", entity_type="report", entity_id=report.id)
        session.commit()
        return {"report": {"id": report.id, "state": report.state, "report_type": report.report_type}}


@router.get("/api/reports")
def list_reports(request: Request) -> dict:
    """报告清单（R02/UX10：发布/复核工作台数据源；不含 payload 全文，预览走详情端点）。

    R06 §4.2：按客户授权过滤——有 client_id 绑定的报告只对授权主体可见；
    无绑定报告（租户级工件）不限制。SQL 级过滤，不拉全量后内存筛。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        accessible = set(filter_accessible_clients(session, principal))
        if principal.role != "admin":
            rows = (
                session.query(ReportRow)
                .order_by(ReportRow.created_at.desc())
                .limit(300)
                .all()
            )
            # R08 §3.2：旧空 client_id 行按 payload.review_id 反查权威归属过滤——
            # 清单与详情（_guard_report_access/_resolve_report_client）授权一致；
            # 真·无归属（无 review_id 且无 client_id 声明）的租户级工件不限制。
            visible = []
            for r in rows:
                if r.client_id:
                    if r.client_id in accessible:
                        visible.append(r)
                else:
                    resolved = _resolve_report_client(session, r)
                    if not resolved:
                        visible.append(r)
                    elif resolved in accessible:
                        visible.append(r)
            rows = visible[:100]
        else:
            rows = (
                session.query(ReportRow)
                .order_by(ReportRow.created_at.desc())
                .limit(100)
                .all()
            )
        return {
            "items": [
                {
                    "id": r.id,
                    "state": r.state,
                    "report_type": r.report_type,
                    "revision": r.revision,
                    "payload_hash": r.payload_hash or None,
                    "frozen_at": r.frozen_at,
                    "published_at": r.published_at,
                    "retracted_at": r.retracted_at,
                    "created_at": r.created_at,
                    "client_id": r.client_id or None,
                    # FEAT-20261025-37（R26 §4.4a）：列表业务身份——按绑定 frozen
                    # review 的 title/snapshot.as_of 解析（无绑定为空），只读不改写
                    "business_title": _report_business_title(session, r),
                    "data_cutoff": _report_data_cutoff(session, r),
                }
                for r in rows
            ]
        }


def _report_business_title(session, row: ReportRow) -> str:
    """FEAT-37（R26 §4.4a）：报告列表业务标题——绑定复核的 title（服务端权威），
    无绑定为空串，前端回退到类型+客户组合，不虚构标题。"""
    payload = json.loads(row.payload or "{}")
    review_id = _bound_review_id(payload)
    if not review_id:
        return ""
    review = session.get(BusinessReviewRow, review_id)
    return (review.title or "") if review else ""


def _report_data_cutoff(session, row: ReportRow) -> str:
    """FEAT-37（R26 §4.4a）：数据截止——绑定材料快照的 as_of 时点；
    无绑定为空串（前端显示 '—'）。"""
    payload = json.loads(row.payload or "{}")
    review_id = _bound_review_id(payload)
    if not review_id:
        return ""
    review = session.get(BusinessReviewRow, review_id)
    if not review:
        return ""
    material = json.loads(review.material or "{}")
    snapshot = material.get("snapshot") if isinstance(material.get("snapshot"), dict) else material
    return str(snapshot.get("as_of") or snapshot.get("snapshot_as_of") or "")


@router.get("/api/reports/{report_id}")
def get_report(report_id: str, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(ReportRow, report_id)
        if row is None:
            raise NotFoundError(f"报告 {report_id} 不存在")
        _guard_report_access(session, principal, row)
        return {
            "id": row.id,
            "state": row.state,
            "report_type": row.report_type,
            "payload": json.loads(row.payload or "{}"),
            "payload_hash": row.payload_hash or None,
            "revision": row.revision,
            "frozen_at": row.frozen_at,
            "published_at": row.published_at,
            "retracted_at": row.retracted_at,
            "client_id": row.client_id or None,
            # FEAT-20261026-45（R30 §5 建议3）：详情页与列表同一服务端权威
            # 业务身份口径（绑定复核标题/数据截止），不信任 payload 自报
            "business_title": _report_business_title(session, row),
            "data_cutoff": _report_data_cutoff(session, row),
        }


@router.get("/api/reports/{report_id}/qualification")
def get_report_qualification(report_id: str, request: Request) -> dict:
    """R16 §4.3-5：只读发布资格预检（详情/预览/发布/归档共用同一判定）。

    服务端按与发布守卫完全相同的 `_resolve_pilot_evidence` 逻辑重算证据资格，
    返回逐指标 {metric, rule_status, rule, computed_value, expected_verdict,
    failure} 与整体 gate_errors——发布前即可看到具体缺项，前端不再猜门禁。
    只读出口：不迁移状态、不写库；任何报告类型均可调用（非 pilot/formal
    返回 not_applicable，pilot 未冻结前的证据检查与发布时一致）。
    """
    principal = current_principal(request)
    check_permission(principal, "evaluation:read")
    with db_session() as session:
        row = session.get(ReportRow, report_id)
        if row is None:
            raise NotFoundError(f"报告 {report_id} 不存在")
        _guard_report_access(session, principal, row)
        result: dict = {
            "report_id": row.id,
            "report_type": row.report_type,
            "state": row.state,
            "publish_gate": None,
            "gate_errors": [],
            "metrics": [],
        }
        if row.report_type not in ("formal", "pilot"):
            result["publish_gate"] = "not_applicable"
            result["gate_errors"] = [
                f"报告类型 {row.report_type} 不走试点/正式效果证据门禁"
                "（demo 发布仅需非正式水印，tech_eval 无发布终态语义）"
            ]
            return result
        if row.report_type == "formal":
            result["publish_gate"] = "blocked"
            result["gate_errors"] = [
                "正式效果报告发布需批准协议、有效真实Pair与统计判定；当前业务效果 not_established，不能发布"
            ]
            return result
        payload = json.loads(row.payload or "{}")
        evidence = payload.get("evidence", {})
        detail: dict = {"metrics": []}
        gate_errors = _resolve_pilot_evidence(evidence, detail)
        result["gate_errors"] = gate_errors
        result["metrics"] = detail.get("metrics", [])
        result["publish_gate"] = "pass" if not gate_errors else "blocked"
        return result


class UpdateReportRequest(BaseModel):
    """报告内容更新（REQ-0060）：frozen/published/retracted 报告不能原地改 payload。"""

    payload: dict
    reason: str = ""


@router.put("/api/reports/{report_id}")
def update_report(report_id: str, body: UpdateReportRequest, request: Request) -> dict:
    """报告不可变（REQ-0060）：冻结后修改 payload → 409，须创建新修订。

    R06 §4.1：source=business_review 的报告，PUT 时材料字段同样服务端解析——
    篡改 snapshot/revision/material_hash/effective_outputs 后携带原 hash 提交
    不能通过（自报材料一律被服务端重算覆盖）；note 等说明字段可正常更新。
    """
    principal = current_principal(request)
    check_permission(principal, "report:transition")
    with db_session() as session:
        row = session.get(ReportRow, report_id)
        if row is None:
            raise NotFoundError(f"报告 {report_id} 不存在")
        _guard_report_access(session, principal, row)
        if row.state in ("frozen", "published", "retracted"):
            raise ConflictError(
                f"报告 {report_id} 状态为 {row.state}，payload 已固化（hash={(row.payload_hash or '')[:20]}...），"
                "不能原地修改；须创建新修订或重新走评审链"
            )
        payload = dict(body.payload or {})
        client_id = row.client_id
        current_payload = json.loads(row.payload or "{}")
        bound_review_id = _bound_review_id(current_payload)
        if bound_review_id:
            # R08 §3.1：绑定判定依据已存储的报告（服务端绑定），不是请求 payload 的
            # 可写 source 字段——删 source / 改成 user_edited 都不能解除权威解析。
            new_review_id = str(payload.get("review_id") or "") or bound_review_id
            if new_review_id != bound_review_id:
                raise ValidationError(
                    f"报告 {report_id} 已绑定材料 {bound_review_id}；更换材料来源（review_id={new_review_id}）"
                    "必须从新分析/新复核创建新报告，不能原地替换"
                )
            payload = _apply_bound_material(session, principal, payload, bound_review_id)
            resolved_client = session.get(BusinessReviewRow, bound_review_id).client_id
            if row.client_id and resolved_client != row.client_id:
                raise ValidationError("材料来源客户与报告绑定客户不一致，拒绝写入")
            client_id = resolved_client or row.client_id
        elif payload.get("source") == "business_review":
            # 旧无绑定报告首次声明来源：走统一解析器建立绑定（此后不可用删 source 解除）
            payload, resolved_client = _resolve_source_material(session, principal, payload)
            if resolved_client and resolved_client != row.client_id:
                raise ValidationError("材料来源客户与报告绑定客户不一致，拒绝写入")
            client_id = resolved_client or row.client_id
        old_hash = _payload_hash(row.payload)
        row.payload = json.dumps(payload, ensure_ascii=False)
        row.client_id = client_id
        audit(
            session,
            actor=principal.username,
            action="report.update_payload",
            entity_type="report",
            entity_id=report_id,
            old_ref=old_hash,
            new_ref=_payload_hash(row.payload),
            reason=body.reason,
        )
        session.commit()
        return {"report": {"id": row.id, "state": row.state, "payload_hash": None,
                           "note": "draft/tech_review/expert_review 阶段可改，冻结时固化 hash"}}


class RevisionRequest(BaseModel):
    payload: dict
    reason: str = Field(min_length=1)


@router.post("/api/reports/{report_id}/revisions")
def create_report_revision(report_id: str, body: RevisionRequest, request: Request) -> dict:
    """冻结报告变更通道（REQ-0060）：新数据/新裁决触发新修订，不原地改历史结论。

    新修订从 draft 重新走完整评审链（reviewer/expert 重新审），旧报告保留痕迹。
    R06 §4.1：source=business_review 的修订 payload 同样服务端解析——
    新修订引用的材料必须重新指向已冻结复核（通常为新复核），自报材料无效。
    """
    principal = current_principal(request)
    check_permission(principal, "report:transition")
    with db_session() as session:
        row = session.get(ReportRow, report_id)
        if row is None:
            raise NotFoundError(f"报告 {report_id} 不存在")
        _guard_report_access(session, principal, row)
        payload = dict(body.payload or {})
        client_id = row.client_id
        current_payload = json.loads(row.payload or "{}")
        bound_review_id = _bound_review_id(current_payload)
        if bound_review_id:
            # R08 §3.1 + R11 §4.3.A：修订出口同样按服务端绑定解析——新修订默认继承原绑定材料；
            # 指向其他材料必须显式换 review_id 且客户一致（换客户必须新报告）。
            new_review_id = str(payload.get("review_id") or "") or bound_review_id
            if new_review_id != bound_review_id:
                # R11 §4.3.A：换 review 的修订写入即权威重算——不依赖请求 source 字段，
                # 直接按新 review_id 强制服务端解析（缺 source 不能放伪值等冻结才阻断）。
                payload = _force_resolve_material(session, principal, payload, new_review_id)
                if row.client_id and payload.get("review_id") and row.client_id != _review_client_id(
                        session, payload["review_id"]):
                    raise ValidationError("修订引用的材料客户与原报告绑定客户不一致，拒绝创建")
                client_id = _review_client_id(session, payload["review_id"]) or row.client_id
            else:
                payload = _apply_bound_material(session, principal, payload, bound_review_id)
                client_id = row.client_id
        elif str(payload.get("review_id") or ""):
            # R11 §4.3.A：旧无绑定报告的新修订携带 review_id（即使无 source）同样权威解析建立绑定
            payload = _force_resolve_material(session, principal, payload, str(payload["review_id"]))
            if row.client_id and payload.get("review_id") and row.client_id != _review_client_id(
                    session, payload["review_id"]):
                raise ValidationError("修订引用的材料客户与原报告绑定客户不一致，拒绝创建")
            client_id = _review_client_id(session, payload["review_id"]) or row.client_id
        new_row = ReportRow(
            id=new_id("report"),
            report_type=row.report_type,
            payload=json.dumps(payload, ensure_ascii=False),
            revision=row.revision + 1,
            client_id=client_id,
        )
        session.add(new_row)
        audit(
            session,
            actor=principal.username,
            action="report.new_revision",
            entity_type="report",
            entity_id=new_row.id,
            old_ref=report_id,
            reason=body.reason,
        )
        session.commit()
        return {
            "report": {
                "id": new_row.id,
                "state": "draft",
                "revision": new_row.revision,
                "supersedes": report_id,
                "note": "新修订须重新走完整评审链，不继承旧报告状态",
            }
        }


class TransitionRequest(BaseModel):
    to_state: str
    reason: str = ""


def _payload_hash(payload: str) -> str:
    return "sha256:" + hashlib.sha256((payload or "").encode("utf-8")).hexdigest()


@router.post("/api/reports/{report_id}/transitions")
def transition_report(report_id: str, body: TransitionRequest, request: Request) -> dict:
    principal = current_principal(request)
    check_permission(principal, "report:transition")
    with db_session() as session:
        row = session.get(ReportRow, report_id)
        if row is None:
            raise NotFoundError(f"报告 {report_id} 不存在")
        _guard_report_access(session, principal, row)
        allowed = TRANSITIONS.get(row.state, set())
        if body.to_state not in allowed:
            raise ConflictError(f"不允许从 {row.state} 跳转到 {body.to_state}；合法目标：{sorted(allowed) or '无（终态）'}")
        old = row.state
        edge = f"{row.state}->{body.to_state}"
        role_gate = TRANSITION_ROLES.get(edge)
        if role_gate is None or principal.role not in role_gate:
            raise ForbiddenError(f"角色 {principal.role} 不能执行 {edge}；需要 {sorted(role_gate or set())}")
        # G16：pilot 与 formal 同样应用证据门禁——换报告类型不能绕过正式证据合同。
        # demo 可发布但必须带非正式水印标识（受控演示范围）。
        if body.to_state in ("frozen", "published"):
            # R06 §4.1 + R08 §3.1：冻结/发布前按服务端绑定核验材料一致性——
            # 绑定判定依据已存储 payload 的 review_id（不可被删/改 source 绕过），
            # 服务端重算材料 hash 必须与冻结复核一致（防"冻结前换料/去源固化伪值"）。
            # R09 §4.3（R03/F09）：hash 字符串控制不够——必须同时核验报告当前
            # payload 的实际材料内容（snapshot+revision 规范化重算）与冻结复核一致，
            # 直接损坏快照/采用值但保留 hash 字符串的行同样被拒。
            payload = json.loads(row.payload or "{}")
            bound_review_id = _bound_review_id(payload)
            if bound_review_id:
                review = session.get(BusinessReviewRow, bound_review_id)
                if review is None or review.state != "frozen":
                    raise ForbiddenError(
                        f"报告材料来源 {bound_review_id} 不存在或未冻结，不能{('冻结固化' if body.to_state == 'frozen' else '发布')}"
                    )
                material = json.loads(review.material or "{}")
                revision = json.loads(review.revision_payload or "{}") or None
                from .reviews import _material_hash as _review_hash

                server_hash = _review_hash({"snapshot": material, "revision": revision})
                if payload.get("material_hash") != server_hash or payload.get("source") != "business_review":
                    raise ForbiddenError(
                        "报告 payload 的材料 hash 或来源标记与冻结复核记录不一致（材料可能已被篡改或来源已被删除/替换），"
                        "不能进入不可变状态；请从冻结材料重建报告"
                    )
                # R09 §4.3：实际材料内容校验——报告自存 snapshot/revision 必须与
                # 权威复核逐字节一致（规范化 JSON 重算 hash 双向比对），
                # 而不是只比对两个复制的 hash 字符串。
                stored_content_hash = _review_hash(
                    {"snapshot": payload.get("snapshot"), "revision": payload.get("revision")})
                if stored_content_hash != server_hash:
                    raise ForbiddenError(
                        "报告实际材料内容与冻结复核不一致（内容校验 hash 不匹配；快照/采用值可能已被损坏），"
                        f"不能{('冻结固化' if body.to_state == 'frozen' else '发布')}；请从冻结材料重建报告"
                    )
                # R09 §4.3：有效采用值核验——payload.effective_outputs 的采用值
                # 必须能由 权威材料+修订 重新推导（防 effective_outputs 单独被篡改）。
                expected_effective = _effective_outputs(material, revision)
                if payload.get("effective_outputs") != expected_effective:
                    raise ForbiddenError(
                        "报告有效采用值与权威材料推导结果不一致（effective_outputs 可能已被损坏），"
                        f"不能{('冻结固化' if body.to_state == 'frozen' else '发布')}"
                    )
        if body.to_state == "published" and row.report_type in ("formal", "pilot"):
            payload = json.loads(row.payload or "{}")
            if row.report_type == "formal":
                raise ForbiddenError(
                    "正式效果报告发布需批准协议、有效真实Pair与统计判定；当前业务效果 not_established，不能发布"
                )
            # pilot：试点效果声称同样要求证据（批准协议 + 真实有效配对 + 统计判定）
            # R05 §4.3：三个字段都必须由服务端解析为真实实体，"非空字符串"不再放行
            # R06 §4.1 补充边界：实体存在 ≠ 资格成立——Pair 须有独立裁决、
            # 双套正式计时、统计来源分析须 completed（非 failed/not_established）
            evidence = payload.get("evidence", {})
            gate_errors = _resolve_pilot_evidence(evidence)
            if gate_errors:
                raise ForbiddenError(
                    "pilot 试点效果报告发布需批准协议、真实有效配对与独立统计判定；"
                    f"证据解析失败：{'；'.join(gate_errors)}。"
                    "无证据不得发布效果声称；演示请使用 demo 类型并带水印"
                )
        # demo 类型发布必须携带非正式水印标识（G16 受控演示范围）
        if body.to_state == "published" and row.report_type == "demo":
            payload = json.loads(row.payload or "{}")
            if not payload.get("non_official_watermark"):
                raise ForbiddenError("demo 报告发布必须携带 non_official_watermark 非正式水印标识（受控演示，不冒充正式效果）")
        row.state = body.to_state
        if body.to_state == "frozen":
            row.frozen_at = utcnow().isoformat()
            # 冻结时固化 payload hash（REQ-0060）：此后任何 payload 原地变更都可检测
            if not row.payload_hash:
                row.payload_hash = _payload_hash(row.payload)
        elif body.to_state == "published":
            row.published_at = utcnow().isoformat()
        elif body.to_state == "retracted":
            row.retracted_at = utcnow().isoformat()
        audit(
            session,
            actor=principal.username,
            action=f"report.{edge}",
            entity_type="report",
            entity_id=report_id,
            old_ref=old,
            new_ref=body.to_state,
            reason=body.reason)
        session.commit()
        return {"report": {"id": row.id, "state": row.state, "payload_hash": row.payload_hash or None}}


def _resolve_pilot_evidence(evidence: dict, detail: dict | None = None) -> list[str]:
    """R05 §4.3：pilot 证据服务端解析——协议/Pair/统计结论必须指向库内真实实体。

    任何不存在、未批准、未采分套计时的引用都阻断；原型阶段没有真实统计产物时
    统计结论无法解析 → 安全阻断（宁可全拒，不可"非空即放行"）。

    R06 §4.1 补充边界：实体存在 ≠ 资格成立——
    - Pair 必须有至少一条独立裁决（裁决人 ≠ 采集者）且为 yes/arbitrated_yes，
      无未解决 no/disputed；
    - 计时必须是 timing_by_baseline 双套齐备（B0/B4），旧单套 timing 或缺失一律阻断；
    - 统计结论引用的分析行 status 必须为 completed（failed 同样拒绝，
      不只是 not_established）。
    R09 §4.3 补充边界：局部非空/状态字段不再构成完整资格——
    - 统计分析必须与报告证据声明同一协议（protocol_id+revision 一致）；
    - completed 分析的 report_payload 必须含非空统计结论内容（空报告体不能作为证据）；
    - 独立裁决必须绑定 Pair 最新修订（旧修订裁决不能为新修订背书）。
    R11 §4.3.B 补充边界：完整资格合同（与 pair_eligibility/协议 min_N 同口径）——
    - B0/B4 计时须通过正式 TimingRecord Schema 校验（五分项数值、防重复计数、
      manual_estimate 须 note），非计时字典（如 {"started_at": ...}）不构成正式计时；
    - synthetic Pair（payload.data_mode=synthetic 或客户映射指向合成客户）不进试点分子；
    - 从批准协议 statistics.min_n 解析样本门，统计当前合格 Pair 数（独立单元去重），
      N < min_n → 阻断（N 足只是样本门，不自动证明效应成立）。
    R12 §5 补充边界（完整资格收口）——
    - scope 交集：合格 Pair 的 target_run 必须落在批准协议 scope
      （run_ids/task_suites/domain/population 交集，复用 scope_matches_protocol）；
      无 target_run/Run 不存在/scope 外 → 该 Pair 不合格并报错；
    - 独立 N 身份解析：client_mapping_ref 为空 → 报错且不计入独立 N
      （不按 pair_id 回退凑数）；映射客户必须能解析为库内真实客户
      （data_mode 非 mock/reference）；
    - 统计产物消费样本一致性：分析报告体声明 pairs 样本集时，须与报告证据
      valid_pairs 一致（统计结论不能为另一组 Pair 背书）。
    R13 §5 补充边界（统计样本必填合同，R03/F09 收口）——
    - completed 分析必须携带 statistical_artifact 严格合同（StatisticalArtifact 模型）：
      pairs/pair_manifest/pair_revision/pair_content_hash/independent_units/protocol_ref/
      trial_id/metrics/conclusion 全必填、类型严格（无隐式转换）；缺失/null/字符串/对象/
      空列表/类型错误一律不合格——"若声明则检查"升级为"必须声明且可验证"；
    - 样本一致性校验：artifact.pairs 与 valid_pairs 集合一致；artifact.protocol_ref
      与报告证据协议一致；
    - 独立单元核算一致：artifact.independent_units 与服务端合格独立单元去重数一致。
    R14 §5 补充边界（内容服务端验真，R03/F09 收口）——
    - trial 一致：artifact.trial_id 与统计结论引用的分析行 trial_id 一致（跨试点关闭）；
    - 样本 manifest 重算：pair_manifest 逐条按权威 PairRevisionRow 重算 content_hash
      比对（旧修订/内容 hash 伪造关闭）；pair_content_hash 为 manifest 整体 canonical
      hash，服务端重算比对（全 0 伪造关闭）；混合修订集合可合法表达；
    - 批准指标约束：metrics key 须在批准协议 primary+secondary 指标内；
    - 数值/判定绑定计算来源：服务端按权威计时重算配对差（B4-B0）核对 value，
      verdict 须与值方向一致（协议 tolerances 容差→non_inferior）；
      计算来源缺失的指标不合格（任意编造值/伪判定关闭）。
    R15 §4 补充边界（批准协议完整消费，R03/F09 收口）——
    - 三方 trial 闭合：Analysis.trial_id 必须与批准协议 payload.trial_id 一致
      （artifact↔Analysis 两者一起错不能互相背书；分析行 trial 自报值参与
      与协议 trial 的闭合比对）；
    - 主要指标完备性：comparison.primary_metrics 每个指标必须出现在
      artifact.metrics 且可复算（选择性漏报主要指标不能形成完整效果证据；
      secondary 保持"若提交则在批准集合内"，不强制齐全）；
    - 批准改善准则消费：协议声明结构化 improvement_thresholds 时，
      improved 判定须达到阈值（方向+最小绝对变化量）；未达阈值不能判 improved；
      improvement_criteria 为非空文本且无结构化阈值时，该规则不可机读执行——
      improved/not_improved 判定 unsupported（不允许内置"均值下降=改善"
      替代已批准条件）。无任何准则的旧协议保持 R14 方向判定（向后兼容）。
    R16 §4.3 补充边界（逐指标规则资格，R03/F09 收口）——
    - detail 传入时收集逐指标资格（supported/missing/computed_value/
      expected_verdict/失败原因），供只读资格出口（详情/预览/发布共用同一
      判定，前端不再猜门禁）；判定本身不因 detail 缺省而变化。
    """
    from ..evaluation.protocol import EvaluationProtocol

    errors: list[str] = []
    with db_session() as session:
        ref = str(evidence.get("approved_protocol_ref") or "")
        evidence_protocol_id = ""
        evidence_protocol_rev: int | None = None
        proto = None
        if not ref:
            errors.append("缺少批准协议引用 approved_protocol_ref")
        else:
            protocol_id = ref.split("@")[0]
            evidence_protocol_id = protocol_id
            q = session.query(ProtocolRow).filter(ProtocolRow.protocol_id == protocol_id)
            if "@" in ref:
                try:
                    evidence_protocol_rev = int(ref.split("@")[1])
                    q = q.filter(ProtocolRow.revision == evidence_protocol_rev)
                except ValueError:
                    q = q.filter(ProtocolRow.revision == -1)
            proto = q.order_by(ProtocolRow.revision.desc()).first()
            if proto is None:
                errors.append(f"协议 {ref} 不存在")
            elif proto.revoked:
                errors.append(f"协议 {ref} 已撤销")
            elif not proto.approved_at:
                errors.append(f"协议 {ref} 未批准")
        # R11 §4.3.B：从批准协议解析 min_N（无协议时视为未定，稍后按无资格处理）
        # R12 §5：同时保留协议对象供 scope 交集校验
        min_n: int | None = None
        proto_obj: EvaluationProtocol | None = None
        if proto is not None:
            proto_payload = json.loads(proto.payload or "{}")
            stats_cfg = proto_payload.get("statistics") or {}
            if isinstance(stats_cfg, dict) and isinstance(stats_cfg.get("min_n"), int) and stats_cfg["min_n"] >= 1:
                min_n = stats_cfg["min_n"]
            else:
                errors.append(f"协议 {ref} 的 statistics.min_n 无效，样本门缺失（先参与判定，REQ-0059）")
            try:
                proto_obj = EvaluationProtocol.model_validate(proto_payload)
            except Exception as exc:  # noqa: BLE001 - 协议 payload 损坏按无效处理
                errors.append(f"协议 {ref} payload 无法解析为完整协议实体（scope 校验缺失）：{exc}")
        pairs = evidence.get("valid_pairs")
        qualified_units: set[str] = set()  # R11 §4.3.B：合格 Pair 的独立单元（client_mapping_ref 去重）
        if not pairs or not isinstance(pairs, list):
            errors.append("缺少有效配对清单 valid_pairs")
        else:
            for pid in pairs:
                pair = session.get(PilotPairRow, str(pid))
                if pair is None:
                    errors.append(f"配对 {pid} 不存在")
                    continue
                # R11 §4.3.B：synthetic Pair 不进试点分子——与 pair_eligibility
                # synthetic_pair 同口径：payload.data_mode=synthetic 或映射客户是合成客户
                pair_payload = json.loads(pair.payload or "{}")
                if str(pair_payload.get("data_mode") or "") == "synthetic":
                    errors.append(f"配对 {pid} 为 synthetic 演示数据（data_mode=synthetic），不进入试点正式分子/分母")
                    continue
                # R12 §5：独立 N 身份解析——client_mapping_ref 为空不能解析客户身份，
                # 不计入独立 N（不按 pair_id 回退凑数）；映射客户须为库内真实客户
                client_resolved = False
                if not pair.client_mapping_ref:
                    errors.append(
                        f"配对 {pid} 无客户映射（client_mapping_ref 为空），无法解析独立客户身份，"
                        "不能计入试点独立 N（R12 §5；匿名 Pair 按行数凑 N 不构成真实试点证据）"
                    )
                    continue
                if pair.client_mapping_ref:
                    cp = (
                        session.query(ClientProfileRow)
                        .filter(
                            ClientProfileRow.tenant_id == "demo-tenant",
                            ClientProfileRow.client_id == pair.client_mapping_ref,
                        )
                        .first()
                    )
                    if cp is None:
                        errors.append(
                            f"配对 {pid} 的客户映射 {pair.client_mapping_ref} 无法解析为库内客户（不存在），"
                            "不构成真实试点证据（R12 §5）"
                        )
                        continue
                    if cp.data_mode in ("mock", "reference"):
                        errors.append(
                            f"配对 {pid} 的客户映射 {pair.client_mapping_ref} 为合成客户（data_mode={cp.data_mode}），"
                            "不构成真实试点证据"
                        )
                        continue
                    client_resolved = True
                latest = (
                    session.query(PairRevisionRow)
                    .filter(PairRevisionRow.pair_id == str(pid))
                    .order_by(PairRevisionRow.revision.desc())
                    .first()
                )
                if latest is None:
                    errors.append(f"配对 {pid} 无修订内容")
                    continue
                content = json.loads(latest.content or "{}")
                tbb = content.get("timing_by_baseline") or {}
                missing = [b for b in ("B0", "B4") if not tbb.get(b)]
                if missing:
                    errors.append(f"配对 {pid} 未采 B0/B4 分套计时（缺 {missing}），不构成有效试点证据")
                    continue
                if content.get("timing") and not tbb:
                    errors.append(f"配对 {pid} 仅有旧单套计时（legacy_incomplete），不能作为正式成对证据")
                    continue
                # R11 §4.3.B：B0/B4 计时须通过正式 TimingRecord Schema——
                # 非空字典但非计时五分项（如 {"started_at":...}）不能冒充正式计时
                timing_invalid = []
                for b in ("B0", "B4"):
                    try:
                        TimingRecord.model_validate(tbb.get(b))
                    except PydanticValidationError as exc:
                        timing_invalid.append(f"{b}: {str(exc).splitlines()[0]}")
                if timing_invalid:
                    errors.append(
                        f"配对 {pid} 的 B0/B4 计时未通过正式 TimingRecord Schema 校验（{'; '.join(timing_invalid)}），"
                        "非正式计时不能作为试点证据"
                    )
                    continue
                # R06 §4.1：独立裁决资格——至少一条非采集者的 yes/arbitrated_yes，
                # 且无未解决 no/disputed（与 pair_eligibility 同口径）
                adjs = (
                    session.query(PairAdjudicationRow)
                    .filter(PairAdjudicationRow.pair_id == str(pid))
                    .all()
                )
                # R09 §4.3：裁决必须绑定最新修订——旧修订裁决不能为新修订背书
                effective = [a for a in adjs if a.adjudicator != pair.collector and a.pair_revision == latest.revision]
                pair_qualified = False
                if not effective:
                    if any(a.adjudicator != pair.collector for a in adjs):
                        errors.append(f"配对 {pid} 的独立裁决均绑定旧修订（最新 r{latest.revision} 无裁决），不能作为有效试点证据")
                    else:
                        errors.append(f"配对 {pid} 无有效独立裁决（裁决人不能是采集者），不构成有效试点证据")
                else:
                    unresolved = [a for a in effective if a.decision in ("no", "disputed")]
                    if unresolved:
                        errors.append(f"配对 {pid} 存在未解决 no/disputed {len(unresolved)} 条，不能作为有效证据")
                    elif not any(a.decision in ("yes", "arbitrated_yes") for a in effective):
                        errors.append(f"配对 {pid} 无通过裁决（yes/arbitrated_yes），不能作为有效证据")
                    else:
                        pair_qualified = True
                # R12 §5：scope 交集——合格 Pair 的 target_run 必须落在批准协议范围。
                # 无 target_run / Run 不存在 / scope 外（run_ids/task_suites/domain/
                # population 交集失败）均不能进入试点分子。
                if pair_qualified:
                    if not pair.target_run_id:
                        errors.append(
                            f"配对 {pid} 未绑定目标 Run（target_run_id 为空），无法核验协议范围，"
                            "不能作为有效试点证据（R12 §5 scope 交集）"
                        )
                        pair_qualified = False
                    else:
                        target_run = session.get(EvalRunRow, pair.target_run_id)
                        if target_run is None:
                            errors.append(
                                f"配对 {pid} 的目标 Run {pair.target_run_id} 不存在，不能作为有效试点证据（R12 §5）"
                            )
                            pair_qualified = False
                        elif proto_obj is None:
                            errors.append(
                                f"配对 {pid} 的协议范围无法解析（协议 payload 非完整实体），"
                                "scope 交集不能核验，不能作为有效试点证据（R12 §5）"
                            )
                            pair_qualified = False
                        else:
                            # Run 冻结 suite 快照（与 Qualification 同口径，不信任当前数据）
                            run_suites = {
                                c.get(
                                    "suite",
                                    "") for c in json.loads(
                                    target_run.input_snapshot or "{}").get(
                                    "cases",
                                    [])}
                            ok, why = scope_matches_protocol(
                                proto_obj,
                                run_suites,
                                str(pair.target_run_id),
                                domain=str(pair_payload.get("domain") or ""),
                                population=str(pair_payload.get("population") or ""),
                            )
                            if not ok:
                                errors.append(f"配对 {pid} 不在批准协议范围：{why}（R12 §5 scope 交集）")
                                pair_qualified = False
                # R11 §4.3.B：合格 Pair 计入独立单元（同客户映射去重吸收——
                # 同客户多条 Pair 不自动增加独立 N，REQ-0049）
                # R12 §5：仅身份解析成功的合格 Pair 计入（client_mapping_ref 空/客户
                # 不存在已在上方 continue，此处 client_resolved 恒真——防御性保留）
                if pair_qualified and client_resolved:
                    unit = str(pair.client_mapping_ref)
                    qualified_units.add(unit)
        # R11 §4.3.B：独立 N 样本门——从批准协议 min_N 先参与判定
        if min_n is not None:
            current_n = len(qualified_units)
            if current_n < min_n:
                errors.append(
                    f"独立 N 不足：当前合格独立单元 {current_n} < 批准协议 min_N={min_n}（REQ-0059 先参与判定），"
                    "样本门不满足不能发布试点效果声称"
                )
        stats = evidence.get("statistical_conclusion")
        if not isinstance(stats, dict) or not stats.get("conclusion"):
            errors.append("缺少独立统计判定 statistical_conclusion.conclusion")
        else:
            # 统计结论必须指向已建立的分析实体（非 not_established）
            analysis_id = str(stats.get("analysis_id") or "")
            if not analysis_id:
                errors.append("statistical_conclusion 缺少 analysis_id，无法解析统计产物来源")
            else:
                analysis = session.get(AnalysisRow, analysis_id)
                if analysis is None:
                    errors.append(f"统计分析 {analysis_id} 不存在")
                elif analysis.status != "completed":
                    errors.append(
                        f"统计分析 {analysis_id} 状态为 {analysis.status}（须为 completed 的冻结统计结论），"
                        "未完成或失败的分析不能作为发布证据"
                    )
                else:
                    # R09 §4.3：统计范围一致性——分析绑定的协议必须与报告证据声明的
                    # 协议一致（另一协议/修订的分析不能为本报告背书）
                    if analysis.protocol_id != evidence_protocol_id or (
                        evidence_protocol_rev is not None and analysis.protocol_revision != evidence_protocol_rev
                    ):
                        errors.append(
                            f"统计分析 {analysis_id} 绑定协议 {analysis.protocol_id}@r{analysis.protocol_revision}"
                            f" 与报告证据声明协议 {evidence_protocol_id}@r{evidence_protocol_rev} 不一致，"
                            "统计范围不匹配"
                        )
                    # R15 §4.1：三方 trial 闭合——分析行 trial_id 必须与批准协议
                    # payload.trial_id 一致。artifact↔Analysis 两者一起指向另一
                    # trial 时互相背书不能替代与批准 Protocol 的关系闭合
                    # （协议已解析成功的分支才可比对；协议缺失/未批准已在前文报错）。
                    if proto is not None:
                        proto_trial = str(json.loads(proto.payload or "{}").get("trial_id") or "")
                        if not proto_trial:
                            errors.append(
                                f"批准协议 {ref} payload 缺少 trial_id，试点归属关系无法闭合"
                                "（R15 §4.1：批准协议必须先参与资格）"
                            )
                        elif analysis.trial_id != proto_trial:
                            errors.append(
                                f"统计分析 {analysis_id} 绑定试点 {analysis.trial_id!r}"
                                f" 与批准协议 {ref} 试点 {proto_trial!r} 不一致"
                                "（R15 §4.1：分析行与统计产物不能脱离批准协议的试点归属互相背书）"
                            )
                    # R09 §4.3：completed 分析必须有真实统计内容——空报告体不能作为证据
                    report_body = json.loads(analysis.report_payload or "{}")
                    stat_content = report_body.get("statistical_conclusion") or report_body.get("conclusion")
                    if not isinstance(stat_content, (str, dict)) or not stat_content:
                        errors.append(
                            f"统计分析 {analysis_id} 报告体为空（无统计结论内容），"
                            "状态 completed 不能单独构成统计证据"
                        )
                    # R13 §5（R03/F09）：统计样本必填合同——completed 分析的 report_payload
                    # 必须含 statistical_artifact 且能解析为完整 StatisticalArtifact。
                    # "若声明则检查"升级为"必须声明且可验证"：缺失/null/字符串/对象/空列表/
                    # 类型错误一律不合格，删除证据字段反而放行的绕过被关闭。
                    from ..evaluation.statistics import StatisticalArtifact

                    artifact_raw = report_body.get("statistical_artifact")
                    artifact: StatisticalArtifact | None = None
                    if artifact_raw is None:
                        errors.append(
                            f"统计分析 {analysis_id} 缺少 statistical_artifact 统计产物合同"
                            "（必填：pairs/pair_revision/pair_content_hash/independent_units/"
                            "protocol_ref/trial_id/metrics/conclusion；任意非空结论不能替代统计产物，R13 §5）"
                        )
                    else:
                        try:
                            artifact = StatisticalArtifact.model_validate(artifact_raw)
                        except PydanticValidationError as exc:
                            first = str(exc).splitlines()[0] if str(exc) else ""
                            errors.append(
                                f"统计分析 {analysis_id} 的 statistical_artifact 未通过严格合同校验"
                                f"（{first}；R13 §5：缺失/类型错误/空值一律不合格）"
                            )
                    if artifact is not None:
                        # 样本 Pair 集一致：artifact.pairs 必须与报告证据 valid_pairs 完全一致
                        evidence_pairs = {str(p) for p in (pairs or []) if isinstance(p, (str, int))}
                        if set(artifact.pairs) != evidence_pairs:
                            errors.append(
                                f"统计分析 {analysis_id} statistical_artifact.pairs 与报告证据 valid_pairs 不一致，"
                                "统计结论不能为另一组配对背书（R13 §5）"
                            )
                        # R14 §5.3.2：试点一致——artifact.trial_id 须与分析行 trial_id 一致
                        # （分析行 trial 绑定协议 trial；跨试点字段未核对反例关闭）
                        if artifact.trial_id != analysis.trial_id:
                            errors.append(
                                f"统计分析 {analysis_id} statistical_artifact.trial_id={artifact.trial_id!r}"
                                f" 与分析行绑定试点 {analysis.trial_id!r} 不一致（R14 §5.3.2：跨试点产物不能为本分析背书）"
                            )
                        # R14 §5.3.1：样本 manifest 服务端重算——逐 Pair 条目按库内权威
                        # PairRevisionRow 重算 content_hash 并比对；单值 pair_revision
                        # 不再单独采信（混合修订集合按 manifest 逐条表达）。
                        from ..evaluation.pair import PairContent
                        from ..evaluation.protocol import canonical_hash as _canon

                        manifest_bad: list[str] = []
                        recomputed_manifest = []
                        for entry in artifact.pair_manifest:
                            pair = session.get(PilotPairRow, entry.pair_id)
                            if pair is None:
                                manifest_bad.append(f"{entry.pair_id}: Pair 不存在")
                                continue
                            latest_rev_row = (
                                session.query(PairRevisionRow)
                                .filter(PairRevisionRow.pair_id == entry.pair_id)
                                .order_by(PairRevisionRow.revision.desc())
                                .first()
                            )
                            if latest_rev_row is None:
                                manifest_bad.append(f"{entry.pair_id}: 无修订内容")
                                continue
                            try:
                                content_obj = PairContent.model_validate(json.loads(latest_rev_row.content or "{}"))
                                recomputed_hash = content_obj.content_hash()
                            except Exception:  # noqa: BLE001 - 权威内容损坏按不匹配处理
                                manifest_bad.append(f"{entry.pair_id}: 权威修订内容不可解析")
                                continue
                            if entry.revision != latest_rev_row.revision:
                                manifest_bad.append(
                                    f"{entry.pair_id}: manifest 修订 r{entry.revision} ≠ "
                                    f"最新 r{latest_rev_row.revision}（旧修订不能背书）"
                                )
                            elif entry.content_hash != recomputed_hash:
                                manifest_bad.append(
                                    f"{entry.pair_id}: manifest content_hash 不匹配（"
                                    f"声明 {entry.content_hash!r}，服务端重算 {recomputed_hash!r}）"
                                )
                            else:
                                recomputed_manifest.append(
                                    {
                                        "pair_id": entry.pair_id,
                                        "revision": entry.revision,
                                        "content_hash": entry.content_hash,
                                    }
                                )
                        if manifest_bad:
                            errors.append(
                                f"统计分析 {analysis_id} statistical_artifact.pair_manifest 未通过服务端重算校验："
                                f"{'; '.join(manifest_bad[:4])}（R14 §5.3.1：样本 hash 必须按权威存储重算一致，"
                                "非可解析即不合格）"
                            )
                        elif len(recomputed_manifest) == len(artifact.pair_manifest):
                            # manifest 整体 hash 重算（canonical 排序后逐条 hash）
                            recomputed_whole = _canon(
                                sorted(recomputed_manifest, key=lambda m: m["pair_id"])
                            )
                            if artifact.pair_content_hash != recomputed_whole:
                                errors.append(
                                    f"统计分析 {analysis_id} statistical_artifact.pair_content_hash 不匹配："
                                    f"声明 {artifact.pair_content_hash!r}，服务端按权威 manifest 重算 {recomputed_whole!r}"
                                    "（R14 §5.3.1：样本 manifest 整体 hash 未守住）"
                                )
                        # R14 §5.3.3：批准指标约束——metrics 每个 key 须在批准协议
                        # primary_metrics + secondary_metrics 内（未批准指标不能支持正式效果结论）
                        if proto is not None:
                            proto_payload_metrics = json.loads(proto.payload or "{}")
                            cmp_cfg = proto_payload_metrics.get("comparison") or {}
                            approved_metrics = set(
                                list(cmp_cfg.get("primary_metrics") or [])
                                + list(cmp_cfg.get("secondary_metrics") or [])
                            )
                            unapproved = [k for k in artifact.metrics if k not in approved_metrics]
                            if unapproved:
                                errors.append(
                                    f"统计分析 {analysis_id} statistical_artifact.metrics 含未批准指标 {unapproved}；"
                                    f"批准方案指标为 {sorted(approved_metrics)}（R14 §5.3.3：未批准指标不能支持正式效果结论，"
                                    "可另行诊断展示）"
                                )
                            # R15 §4.2：主要指标完备性——批准协议 primary_metrics 每个
                            # 指标必须出现在 artifact.metrics（选择性漏报主要指标不能
                            # 形成完整效果证据；secondary 不强制齐全）。
                            primary_metrics = [str(m) for m in (cmp_cfg.get("primary_metrics") or [])]
                            missing_primary = [m for m in primary_metrics if m not in artifact.metrics]
                            if missing_primary:
                                errors.append(
                                    f"统计分析 {analysis_id} statistical_artifact.metrics 缺少批准主要指标 {missing_primary}"
                                    f"（已提交 {sorted(artifact.metrics)}；R15 §4.2：主要指标的结果/缺失必须显式呈现，"
                                    "选择性漏报后不能作为完整效果证据发布）"
                                )
                            # R16 §4.3-1：逐指标改善规则资格（取代 R15 全局字典非空判断）——
                            # 协议声明非空文本 improvement_criteria 时，每个指标各自判定：
                            # 该指标无对应结构化阈值（或阈值配置损坏）→ 其 improved/
                            # not_improved 判定 unsupported，不允许内置"均值下降=改善"
                            # 替代已批准条件。一个 secondary 的阈值不能替代另一个
                            # primary 的规则（反例 A/B：任意指标有阈值不再抑制
                            # 缺阈值指标的 unsupported 检查）。
                            criteria_text = str(cmp_cfg.get("improvement_criteria") or "").strip()
                            thresholds_raw = cmp_cfg.get("improvement_thresholds") or {}
                            thresholds: dict[str, tuple[str, float]] = {}
                            thresholds_bad = False
                            if isinstance(thresholds_raw, dict) and thresholds_raw:
                                for tname, tcfg in thresholds_raw.items():
                                    if not isinstance(tcfg, dict):
                                        thresholds_bad = True
                                        continue
                                    tdir = str(tcfg.get("direction") or "")
                                    tval = tcfg.get("min_abs_change")
                                    if tdir not in ("decrease", "increase") or not isinstance(
                                            tval, (int, float)) or isinstance(tval, bool) or tval < 0:
                                        thresholds_bad = True
                                        continue
                                    thresholds[str(tname)] = (tdir, float(tval))
                            # R18 §4.4-2/5（P1 QUAL-UNSUPPORTED 收口）：整体资格
                            # 聚合——必需 primary 指标的改善规则不可机读执行
                            # （文本准则且无结构化阈值/阈值配置损坏）时，无论调用方
                            # 自报 verdict 是 improved/not_improved/inconclusive/
                            # non_inferior 哪一种，该指标都不能构成"效果证据合格"
                            # 的整体 pass（预检 blocked、发布 403）。不再以 verdict
                            # 字符串集合决定是否追加 errors——换标签不能把不可执行
                            # 的必需规则变成合格效果证据；材料/权限/状态合格不覆盖
                            # 此项（REQ-0055 错误/未知不能变通过）。secondary 指标
                            # unsupported 仅行级如实展示，不单独阻断（R15 §4.2 同
                            # 口径：secondary 不强制齐全）；协议把该指标列为
                            # primary 时即阻断。聚合在下方 detail 逐指标循环外
                            # 执行：有/无 detail 的消费者共享同一控制流，判定不因
                            # detail 缺省而变化。
                            if criteria_text:
                                primary_set = set(primary_metrics)
                                for mk, mv in artifact.metrics.items():
                                    if mk not in primary_set or mk in thresholds:
                                        continue
                                    reason = (
                                        "阈值配置损坏（improvement_thresholds 存在无效条目）"
                                        if thresholds_bad
                                        else "无该指标的结构化 improvement_thresholds"
                                    )
                                    errors.append(
                                        f"统计分析 {analysis_id} metrics[{mk}]（必需主要指标）改善规则不可机读执行："
                                        f"协议 improvement_criteria 为非空文本（{criteria_text[:60]!r}）且指标 {mk} {reason}，"
                                        f"整体效果资格不成立——声明 verdict={mv.verdict} 不能替代可执行的批准规则，"
                                        "不能以'效果证据合格'发布（R18 §4：必需指标规则 unsupported/来源 unknown 时"
                                        "effect_qualification 不得 pass；可在协议 improvement_thresholds 中以 "
                                        "direction+min_abs_change 为该指标结构化声明后支持；"
                                        "不改善/零差/容差内非劣在规则可执行时仍可如实披露，本条不禁止负结果）"
                                    )
                            # R14 §5.3.4：数值/判定与计算来源绑定——服务端按权威数据重算
                            # 配对差（B4-B0，timing_by_baseline 指标字段），与声明 value 核对；
                            # verdict 须与值方向一致（下降=改善口径：value<0→improved，
                            # >0→not_improved；协议 tolerances 声明容差时 |value|≤容差→non_inferior）。
                            # 计算来源不可得的指标（权威计时缺项）→ 该指标不合格。
                            # R15 §4.3：verdict 判定优先消费批准协议结构化阈值
                            # improvement_thresholds（方向+最小绝对变化量），未达阈值不能
                            # 判 improved；无准则旧协议保持方向判定（向后兼容）。
                            manifest_ok_ids = {e.pair_id for e in artifact.pair_manifest} if not manifest_bad else set()
                            for mk, mv in artifact.metrics.items():
                                # R16 §4.3-1：逐指标规则资格快照（detail 出口用）
                                # R17 §5：行级资格语义——qualification_status（passed/failed/
                                # unknown/unsupported）+ reasons[]；任何适用硬检查失败则该行
                                # 不可 passed，前端不再以 failure 字段缺失推定通过。
                                mq: dict = {
                                    "metric": mk,
                                    "reported_verdict": mv.verdict,
                                    "reported_value": mv.value,
                                    "rule_status": (
                                        "supported_threshold" if mk in thresholds
                                        else "unsupported_text_criteria" if criteria_text
                                        else "legacy_default_direction"
                                    ),
                                }
                                row_reasons: list[str] = []
                                if mk in thresholds:
                                    mq["rule"] = {"direction": thresholds[mk][0], "min_abs_change": thresholds[mk][1]}
                                elif criteria_text:
                                    mq["rule_missing_reason"] = (
                                        "improvement_thresholds 配置损坏（无效条目）"
                                        if thresholds_bad
                                        else "该指标无结构化 improvement_thresholds"
                                    )
                                diffs = []
                                for entry in artifact.pair_manifest:
                                    if entry.pair_id not in manifest_ok_ids:
                                        continue  # manifest 已不合格，逐条 hash 校验已报错
                                    latest_rev_row = (
                                        session.query(PairRevisionRow)
                                        .filter(PairRevisionRow.pair_id == entry.pair_id)
                                        .order_by(PairRevisionRow.revision.desc())
                                        .first()
                                    )
                                    if latest_rev_row is None:
                                        continue
                                    content = json.loads(latest_rev_row.content or "{}")
                                    tbb = content.get("timing_by_baseline") or {}
                                    b0 = (tbb.get("B0") or {}).get(mk)
                                    b4 = (tbb.get("B4") or {}).get(mk)
                                    if isinstance(
                                            b0, (int, float)) and isinstance(
                                            b4, (int, float)) and not isinstance(
                                            b0, bool) and not isinstance(
                                            b4, bool):
                                        diffs.append(float(b4) - float(b0))
                                if not diffs:
                                    errors.append(
                                        f"统计分析 {analysis_id} metrics[{mk}] 计算来源缺失：权威样本计时中无该指标"
                                        f"可复算的 B0/B4 数值（R14 §5.3.4：数值须与可信计算来源绑定）"
                                    )
                                    mq["computed_value"] = None
                                    mq["expected_verdict"] = None
                                    mq["qualification_status"] = "unknown"
                                    mq["reasons"] = ["计算来源缺失：权威样本计时无该指标可复算的 B0/B4 数值（R14 §5.3.4）"]
                                    mq["failure"] = "计算来源缺失（权威样本计时无该指标可复算的 B0/B4 数值）"
                                    if isinstance(detail, dict):
                                        detail.setdefault("metrics", []).append(mq)
                                    continue
                                recomputed_value = sum(diffs) / len(diffs)
                                mq["computed_value"] = recomputed_value
                                if abs(mv.value - recomputed_value) > 1e-6:
                                    errors.append(
                                        f"统计分析 {analysis_id} metrics[{mk}].value={mv.value} 与服务端重算配对差均值"
                                        f" {recomputed_value} 不一致（B4-B0，{len(diffs)} 个样本；R14 §5.3.4："
                                        "数值须由权威数据可复算，不接受任意编造值）"
                                    )
                                    row_reasons.append(f"数值不一致：声明 {mv.value}，服务端按权威计时重算 {recomputed_value}（R14 §5.3.4）")
                                tolerance = (cmp_cfg.get("tolerances") or {}).get(mk)
                                threshold = thresholds.get(mk)
                                # R17 §5.3-3：规则不可机读执行（文本准则且该指标无结构化
                                # 阈值）→ 不存在批准结论，expected_verdict 置 null；方向
                                # 推导仅作诊断展示（diagnostic_default_verdict），不冒充
                                # 批准结论，行状态 unsupported。
                                if threshold is not None:
                                    # R15 §4.3：结构化阈值优先——方向+最小绝对变化量
                                    tdir, tmin = threshold
                                    direction_ok = recomputed_value < 0 if tdir == "decrease" else recomputed_value > 0
                                    if abs(recomputed_value) <= 1e-9:
                                        expected_verdict = "inconclusive"
                                    elif direction_ok and abs(recomputed_value) >= tmin - 1e-9:
                                        expected_verdict = "improved"
                                    elif (
                                        isinstance(tolerance, (int, float))
                                        and not isinstance(tolerance, bool)
                                        and abs(recomputed_value) <= float(tolerance)
                                    ):
                                        expected_verdict = "non_inferior"
                                    else:
                                        expected_verdict = "not_improved"
                                else:
                                    # 诊断用方向推导（非批准结论）——R15 向后兼容：无准则
                                    # 旧协议（无文本准则）时即为 legacy 方向规则；R16 逐指标
                                    # 资格下文本准则指标的该值仅诊断展示。
                                    if isinstance(tolerance, (int, float)) and not isinstance(tolerance, bool):
                                        if abs(recomputed_value) <= float(tolerance):
                                            diagnostic_verdict = "non_inferior"
                                        elif recomputed_value < 0:
                                            diagnostic_verdict = "improved"
                                        else:
                                            diagnostic_verdict = "not_improved"
                                    elif recomputed_value < -1e-9:
                                        diagnostic_verdict = "improved"
                                    elif recomputed_value > 1e-9:
                                        diagnostic_verdict = "not_improved"
                                    else:
                                        diagnostic_verdict = "inconclusive"
                                    if criteria_text:
                                        mq["diagnostic_default_verdict"] = diagnostic_verdict
                                        mq["expected_verdict"] = None
                                        mq["qualification_status"] = "unsupported"
                                        mq["reasons"] = list(row_reasons) or [
                                            "改善规则不可机读执行：协议 improvement_criteria 为文本准则，"
                                            "未提供该指标的结构化 improvement_thresholds（R16 §4.3），"
                                            "不存在批准结论，方向推导仅作诊断（R17 §5）"
                                        ]
                                        if isinstance(detail, dict):
                                            detail.setdefault("metrics", []).append(mq)
                                        continue
                                    expected_verdict = diagnostic_verdict
                                # 数值一致 + 规则可执行：verdict 与期望比对
                                if mv.verdict != expected_verdict:
                                    if threshold is not None:
                                        errors.append(
                                            f"统计分析 {analysis_id} metrics[{mk}].verdict={mv.verdict} 未满足批准改善阈值"
                                            f"（重算配对差 {recomputed_value}，批准阈值 direction={threshold[0]} "
                                            f"min_abs_change={threshold[1]} → 应为 {expected_verdict}；R15 §4.3："
                                            "未达到批准改善条件不能判 improved，固定方向规则不能替代已批准准则）"
                                        )
                                        failure = (
                                            f"重算配对差 {recomputed_value} 未满足批准阈值"
                                            f"（direction={
                                                threshold[0]}, min_abs_change={
                                                threshold[1]} → 应为 {expected_verdict}）"
                                        )
                                    else:
                                        errors.append(
                                            f"统计分析 {analysis_id} metrics[{mk}].verdict={mv.verdict} 与重算值方向不一致"
                                            f"（重算 {recomputed_value} → 应为 {expected_verdict}；R14 §5.3.4："
                                            "判定不能与数值/方向任意脱节）"
                                        )
                                        failure = f"声明 verdict 与重算值方向不一致（应为 {expected_verdict}）"
                                    row_reasons.append(failure)
                                    mq["failure"] = failure
                                # R17 §5：行级资格终局——任一适用硬检查失败则 failed
                                mq["expected_verdict"] = expected_verdict
                                if row_reasons:
                                    mq["qualification_status"] = "failed"
                                    mq["reasons"] = row_reasons
                                else:
                                    mq["qualification_status"] = "passed"
                                if isinstance(detail, dict):
                                    detail.setdefault("metrics", []).append(mq)
                        # 协议引用一致：artifact.protocol_ref 须与报告证据协议一致
                        if artifact.protocol_ref != f"{evidence_protocol_id}@{evidence_protocol_rev}":
                            errors.append(
                                f"统计分析 {analysis_id} statistical_artifact.protocol_ref={artifact.protocol_ref}"
                                f" 与报告证据声明协议 {evidence_protocol_id}@r{evidence_protocol_rev} 不一致（R13 §5）"
                            )
                        # 独立单元数一致：artifact.independent_units 须与服务端按合格独立单元去重计算一致
                        if len(qualified_units) != artifact.independent_units:
                            errors.append(
                                f"统计分析 {analysis_id} statistical_artifact."
                                f"independent_units={artifact.independent_units}"
                                f" 与服务端独立单元核算 {len(qualified_units)} 不一致（样本门与统计产物矛盾，R13 §5）"
                            )
    return errors
