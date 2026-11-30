"""智能体工作台：Run/工具/流式/取消、统一受控上下文与双向记忆。

接线：
- 普通「发送」与 SSE 共享同一 purpose 出口（X-Purpose 或 body.purpose），不一致即修。
- runtime.run 前 recall 记忆并按当前 State/Consent 重验，召回项随上下文注入。
- 画像 → 记忆写入含 state_version_ref（可失效），提问与画像摘要都进 Memory。
- AIRun 真实状态（finished/failed/cancelled）+ 工具轨迹 + duration；SSE 持久化同等审计。
- Skill 运行激活接线：allowed-tools 与运行工具目录交集非空才注入提示，激活/停用记审计。
"""

from __future__ import annotations

import asyncio
import difflib
import logging
import re
from datetime import UTC, datetime

from fastapi import APIRouter, Depends, Header
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.orm import Session

from app.api.deps import get_db, get_principal
from app.core.errors import ConflictError, DependencyError, ForbiddenError, NotFoundError, UnprocessableEntityError
from app.core.ids import new_id
from app.db import models as m
from app.domain.validator import validate_full_sentence_quote
from app.security.authz import check_customer_access
from app.security.principal import PrincipalContext
from app.services.agent_runtime import RUN_ERROR_CANCELLED, RunEventData, ToolSpec, build_runtime
from app.services.agui import AgUiEventEncoder, sse_line
from app.services.audit import audit
from app.services.memory_adapter import MemoryAdapter, memory_status, record_memory_ref
from app.services.recompute import capture_input_revision
from app.services.skills import active_skills_for_run, skills_summary
from app.services.state_service import query_states

router = APIRouter()

# 运行中的流式任务（取消入口用）：run_id -> asyncio.Task
_stream_tasks: dict[str, asyncio.Task] = {}
# 流式任务归属登记（D-CANCEL-OWNER）：run_id -> 启动者 actor_id
_stream_owners: dict[str, str] = {}


def build_tools(session: Session, principal: PrincipalContext, customer_id: str) -> list[ToolSpec]:
    """工具 Schema 由同一类型契约生成；只读/写分离。

    工具参数不能越过主体门卫——customer_id 参数在
    每次调用时过 check_customer_access，范围外客户（如 cust004）返回 403
    语义错误而非数据；不是只在建工具时锁定默认值。

    页面已有
    事实出口（状态历史/证据原文/行动详情与 Outcome/迁移历史）接入智能体
    受控读取——复用现有应用服务与公开合同，不新开授权旁路：
    - get_customer_states 增加 include_history 参数（默认 false，与 360
      含历史口径同一 query_states 语义）；
    - get_evidence_texts 读取证据原文（quote_text），逐条核验证据归属
      当前客户并过同一客户门卫；
    - get_action_details 读取行动详情（drill/status/outcomes/history/
      basis），门卫与行动详情公开 API（_require_action_governance）
      同口径。
    list_customer_actions 返回补 drill 与状态语义说明——
    状态码是确定业务事实（converted=系统记录已转化），不能因"谨慎"
    把已知状态过度未知化。
    """

    def _guard_customer(view: str) -> m.Subject | None:
        subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
        if subj is None:
            return None
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if not decision.allow:

            raise ForbiddenError(f"no access to customer ({decision.reason_code})")
        return subj

    def _effective_view() -> str:
        return (
            "audit"
            if "auditor" in set(principal.roles) and not (set(principal.roles) & {"rm", "lead", "admin"})
            else "customer_service"
        )

    def get_customer_states(customer_id: str = customer_id, include_history: bool = False) -> dict:
        subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
        if subj is None:
            return {"error": "unknown customer", "status": 404}
        view = _effective_view()
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if not decision.allow:
            return {"error": decision.reason_code, "status": 403}
        # include_history=true 走 360 含历史同一语义（is_current_effective
        # 逐行裁决 + decisions 裁决记录），回答"以前与现在如何变化"不再缺内容。
        result = query_states(
            session,
            principal=principal,
            customer_id=customer_id,
            now=datetime.now(UTC),
            include_history=bool(include_history),
        )
        # mode="json"：datetime → ISO 字符串，tool_trace 落 JSON 列可序列化
        data = result.model_dump(mode="json")
        # 工具返回必须自带视图与过滤语义说明——
        # 1) 视图由服务端按当前 Principal 固定绑定（customer_service/audit），
        #    工具不接受 view 参数是安全边界，不代表视图未生效；
        # 2) returned < state_rows 的差额是历史版本过滤，不是数据缺失/裁剪；
        # 3) 核验维度看每条 state 的 verification 字段，不靠 decisions 推断。
        # decisions 为空=本次未加载（默认视图不加载 Decision），
        # 不是"无任何裁决记录"；historical_filtered 已给出历史版本数量，
        # 其存在已知、未知的是具体内容。
        # include_history=true 时返回全部版本（含历史），decisions
        # 同时加载——可解释过去→现在的变化与裁决依据。
        # coverage 语义按视图分支如实说明——含历史
        # 视图下 historical_returned 即已返回的历史版本数（历史_filtered=0，
        # 无额外被过滤行），不得把已返回的历史行再说成"内容未知"或
        # "另加 N 条只知数量"；默认视图历史确实未加载，如实说内容未查询。
        if include_history:
            hist_returned = int(data.get("coverage", {}).get("historical_returned", 0))
            data["_view_note"] = (
                f"当前视图={view}（由服务端按你的身份自动绑定）。本次为含历史查询：共"
                f"{data.get('coverage', {}).get('state_rows', 0)} 条状态版本已全部返回，其中当前有效"
                f"{data.get('coverage', {}).get('current_effective', 0)} 条、历史版本 {hist_returned} 条"
                "（is_current_effective=false 的行即历史版本，其内容本次已返回、可直接引用）。"
                "每条非当前行带有 noncurrent_reason 确定性成因：revoked=本行记录一次明确撤回"
                "（自撤回时点起遮蔽该键，valid_to 常为空，不是自然到期）；superseded=被同键"
                "较新版本取代的旧版本（旧版本自身窗口可能尚未结束，也不是自然到期）；"
                "expired=有效期窗口自然结束（含窗口已到但终止版本尚未落库的行）；"
                "corrected=被纠错修正替代；future=尚未生效。"
                "解释非当前行时按 noncurrent_reason 与 status 说明成因，并把本行与被其遮蔽的"
                "旧版本分开表述，不混成一个身份。"
                "本次没有额外被过滤的历史版本（historical_filtered=0）。"
                "decisions 为状态变更裁决记录（含决策类型与依据），本次已随含历史查询加载——"
                "decisions 为空仅当本客户确实没有裁决记录时出现，不得据此补说'未加载'。"
                "同一 state_key 的多个版本按 commit_revision 新旧排列，可对比过去与现在的变化及原因。"
                "时间呈现优先引用带时区的 display_from/display_to 权威显示；返回了确定性窗口字段时，"
                "窗口起止关系是确定事实应如实说明（如终止时间晚于当前时点即'尚未到期'），"
                "不要另行抄录无时区原始时间自行推算，也不要对已返回的窗口弃权说无法判断。"
            )
        else:
            data["_view_note"] = (
                f"当前视图={view}（由服务端按你的身份自动绑定，工具不接受 view 参数是安全边界，"
                "不代表视图未生效）。返回列表仅含当前有效状态；coverage.historical_filtered 条为"
                "本次未加载的历史版本——历史版本被正常过滤（数量已知，本次未返回其内容，需要时以"
                " include_history=true 查询即可获得），不是数据缺失；返回行为空只说明当前无有效状态。"
                "核验与否看每条 state 的 verification 字段；decisions 为空只说明本次查询未加载"
                "决策记录（默认视图不加载），不代表本客户无裁决记录。"
                "如需比较历史变化，请以 include_history=true 再次调用。"
            )
        return data

    def get_evidence_texts(evidence_ids: list[str] | None = None) -> dict:
        """读取证据原文——页面 360 证据区已有原文，
        工具此前只带 evidence_ids 不能读正文。逐条核验证据归属当前客户，
        并过同一客户门卫；跨客户证据不披露（403 语义），不整库放开。"""
        try:
            _guard_customer(_effective_view())
        except Exception as exc:  # noqa: BLE001 - 工具边界返回语义错误而非抛 500

            if isinstance(exc, ForbiddenError):
                return {"error": "no access to customer", "status": 403}
            raise
        ids = [str(e).strip() for e in (evidence_ids or []) if str(e).strip()][:10]
        if not ids:
            # 未指定时返回当前客户可用证据索引（id/时间/核验态），正文按需读取
            rows = (
                session.execute(
                    select(m.Evidence).where(m.Evidence.customer_id == customer_id).order_by(m.Evidence.created_at)
                )
                .scalars()
                .all()
            )
            return {
                "customer_id": customer_id,
                "items": [
                    {
                        "id": ev.id,
                        "occurred_at": ev.occurred_at.isoformat() if ev.occurred_at else None,
                        "verified": ev.verified,
                        "source_namespace": ev.source_namespace,
                    }
                    for ev in rows[:20]
                ],
                "note": "传入 evidence_ids 列表可读取证据原文（quote_text）。",
            }
        rows = session.execute(select(m.Evidence).where(m.Evidence.id.in_(ids))).scalars().all()
        by_id = {ev.id: ev for ev in rows}
        items: list[dict] = []
        missing: list[str] = []
        denied: list[str] = []
        for eid in ids:
            ev = by_id.get(eid)
            if ev is None:
                missing.append(eid)
                continue
            if ev.customer_id != customer_id:
                # 他人客户的证据不披露（与"不存在"同口径，避免资源枚举）
                denied.append(eid)
                continue
            items.append(
                {
                    "id": ev.id,
                    "quote_text": ev.quote_text,
                    "occurred_at": ev.occurred_at.isoformat() if ev.occurred_at else None,
                    "verified": ev.verified,
                    "source_namespace": ev.source_namespace,
                }
            )
        return {
            "customer_id": customer_id,
            "items": items,
            "missing": missing,
            "denied": denied,
            "_note": (
                "本工具已接入证据正文调阅：quote_text 为系统保存的客户原话引文，可直接引用"
                "（引用时可说明出自哪个证据）；verified 仅指证据本身的核验状态，不等于客户"
                "状态已人工核验。missing 为未找到的 ID；denied 为不属于当前客户的证据"
                "（不可读取）。注意：quote_text 是系统保存的引文，不保证覆盖完整录音/"
                "整场对话原文；人工核验流程记录与整场原始材料如未在返回中提供，"
                "按未查询处理，不得编造。"
            ),
        }

    def get_action_details(action_id: str = "") -> dict:
        """行动详情回看——正式/演练（drill）、
        状态、Outcome 结果（含 manual/evidence）与迁移历史。门卫与行动
        详情公开 API 同口径（任务归属 ∩ 客户当前归属）。"""
        from app.services.actions import _require_action_governance

        aid = (action_id or "").strip()
        if not aid:
            return {"error": "action_id required", "status": 422}
        action = session.execute(select(m.Action).where(m.Action.id == aid)).scalar_one_or_none()
        if action is None:
            return {"error": "unknown action", "status": 404}
        if action.customer_id != customer_id:
            # 归属其他客户：与不存在同口径，避免跨客户枚举
            return {"error": "unknown action", "status": 404}
        try:
            _require_action_governance(session, principal, action)
        except Exception as exc:  # noqa: BLE001 - 工具边界返回语义错误

            if isinstance(exc, ForbiddenError):
                return {"error": "no access to action for this principal", "status": 403}
            raise
        outcomes = (
            session.execute(select(m.Outcome).where(m.Outcome.action_id == aid).order_by(m.Outcome.created_at))
            .scalars()
            .all()
        )
        history = (
            session.execute(
                select(m.AuditLog)
                .where(
                    m.AuditLog.target.in_(
                        [aid, *[row.id for row in outcomes]],
                    )
                )
                .order_by(m.AuditLog.at, m.AuditLog.id)
            )
            .scalars()
            .all()
        )
        return {
            "action_id": aid,
            "customer_id": action.customer_id,
            "title": action.title,
            "action_type": action.action_type,
            "status": action.status,
            "is_drill": bool(action.drill),
            "owner": action.owner,
            "purpose": action.purpose,
            "product": action.product,
            "target_product": action.target_product,
            "basis": list(action.basis or []),
            "created_at": action.created_at.isoformat(),
            "updated_at": action.updated_at.isoformat(),
            "outcomes": [
                {
                    "id": row.id,
                    "outcome_type": row.outcome_type,
                    "manual": row.manual,
                    "source": row.source,
                    "occurred_at": row.occurred_at.isoformat() if row.occurred_at else None,
                    "evidence": row.evidence or {},
                }
                for row in outcomes
            ],
            "history": [
                {
                    "at": r.at.isoformat() if r.at else None,
                    "actor": r.actor,
                    "action": r.action,
                    "reason": r.reason,
                }
                for r in history
            ],
            "_status_note": (
                "status 是确定业务状态码：converted=系统记录该任务已转化（终态）；"
                "pending=待处理；contacted=已触达。converted 不单独证明客户真实购买了"
                "某产品/金额或已获营销同意——具体结果看 outcomes（含 outcome_type 与"
                "evidence），是否演练看 is_drill（true=演练，false=正式）。"
                "数据来源与流程类型是两个独立维度：outcomes.evidence.source 标注"
                "synthetic/demo 等合成来源说明该结果证据是演示/合成数据，不等于真实"
                "客户交易；is_drill=false 说明该任务走的是正式流程。演示包中的正式流程"
                "样本两者并存（正式流程+合成结果证据）并不矛盾——应分别说明"
                "“正式流程、结果证据为合成演示数据（非真实购买/收益）”，不得凭标题"
                "“（演示）”推翻 is_drill 字段，也不得宣称二者必互斥。"
            ),
        }

    def get_action_assist(action_id: str = "", draft_text: str = "") -> dict:
        """行动协助生成门禁的真实受控入口。

        - 与 GUI `POST /api/actions/{id}/assist` 同一服务出口（不新开授权旁路）；
        - `draft_text` 为空 → 返回服务端模板草稿（`draft_source=template`），
          不冒充模型生成；传入模型草稿 → 服务端**在草稿产出后**重验依据/
          资格/指标/同意并记录 `draft_source=llm`；
        - 阻断时 `allow=false` 且不返回草稿；不发送、不迁移状态、不写 State。

        受控写工具用**独立短事务**完成——写完后立即提交并
        关闭该 Session，不把写锁带进后续模型等待；请求长 Session 只承载读取，
        避免其他合法写入被整次 run 阻塞。
        """
        from app.db.base import get_session_factory
        from app.services.actions import assist_action

        aid = (action_id or "").strip()
        if not aid:
            return {"error": "action_id required", "status": 422}
        write_session = get_session_factory()()
        try:
            action = write_session.execute(select(m.Action).where(m.Action.id == aid)).scalar_one_or_none()
            if action is None or action.customer_id != customer_id:
                # 归属其他客户与不存在同口径，避免跨客户枚举
                return {"error": "unknown action", "status": 404}
            result = assist_action(
                write_session,
                principal=principal,
                action_id=aid,
                now=datetime.now(UTC),
                draft_text=draft_text or "",
            )
            write_session.commit()
            return result
        except ForbiddenError:
            write_session.rollback()
            return {"error": "no access to action for this principal", "status": 403}
        except NotFoundError:
            write_session.rollback()
            return {"error": "unknown action", "status": 404}
        except Exception:  # noqa: BLE001 - 写失败不冒充成功，也不留半截草稿记录
            write_session.rollback()
            _log_safe_exception("get_action_assist write failed", action_id, RuntimeError("assist_write_failed"))
            return {"error": "assist_write_failed", "status": 503}
        finally:
            write_session.close()

    def list_customer_actions(customer_id: str = customer_id) -> dict:
        subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
        if subj is None:
            return {"error": "unknown customer", "status": 404}
        view = _effective_view()
        decision = check_customer_access(
            principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
        )
        if not decision.allow:
            return {"error": decision.reason_code, "status": 403}
        from app.services.actions import list_actions as svc_list_actions

        rows = svc_list_actions(session, principal=principal, customer_id=customer_id)[:20]
        return {
            "items": [
                {
                    "id": a.id,
                    "title": a.title,
                    "status": a.status,
                    # drill 一并返回——"正式还是演练"不再缺字段；
                    # 状态语义说明随工具返回（converted=系统记录已转化）。
                    "is_drill": bool(a.drill),
                }
                for a in rows
            ],
            "_status_note": (
                "status 是确定业务状态码：converted=系统记录该任务已转化（终态）；"
                "pending=待处理；contacted=已触达；lost=已流失；cancelled=已取消。"
                "converted 只说明任务被记录为已转化，不单独证明具体购买产品/金额或"
                "营销同意；is_drill=true 为演练任务、false 为正式任务（数据来源是否"
                "合成是另一维度，看 get_action_details 的 outcomes.evidence.source，"
                "两者不互斥）。需要结果与迁移历史时，请用 get_action_details 回看"
                "该行动的 outcomes/history。"
            ),
        }

    def run_prospect_query(filters: list[dict] | None = None, sort: str = "aum_desc", limit: int = 50) -> dict:
        """受控圈选工具——自然语言→QueryPlan→范围内名单。

        与 GUI 同一 query_plans 服务出口（字段/运算符白名单 + 授权过滤 +
        确定性查询），GUI 与 Agent 同结果；不开放自由 SQL。
        purpose 由当前 Principal 可信上下文绑定，不接受工具参数覆盖。

        SDK SchemaUtils.format_with_schema 对无显式 default 的非
        required 字段填充 None——此处显式归一化（None → 函数签名默认值），
        不用 truthiness（保留 0/false/空串的业务差异）。
        """
        from app.services.prospects import query_plans as svc_query_plans

        try:
            return svc_query_plans(
                session,
                principal=principal,
                plan={
                    "filters": list(filters) if filters is not None else [],
                    "sort": sort if sort is not None else "aum_desc",
                    "limit": int(limit) if limit is not None else 50,
                    "purpose": principal.purpose or "customer_service",
                    "as_of": None,
                },
                now=datetime.now(UTC),
            )
        except UnprocessableEntityError as exc:
            return {"error": str(exc), "status": 400}
        except ForbiddenError as exc:
            return {"error": str(exc), "status": 403}

    def get_action_funnel_by_type(drill: bool = False, window_days: int = 30, outcome_origin: str = "all") -> dict:
        """分类型漏斗只读工具——与 GUI 同一服务出口。

        口径/去重/小样本语义随返回说明；不泄漏跨册聚合。
        SDK 省略可选参数时收到 None——显式归一化为声明默认值
        （drill=False 正式、window_days=30），不用 truthiness（保留 False/0
        的业务差异）。outcome_origin 为第二独立维度
        （real/synthetic/unknown，"all" 不过滤），与 drill 正交。
        """
        from app.services.actions import action_funnel_by_type

        try:
            return action_funnel_by_type(
                session,
                principal=principal,
                drill=bool(drill) if drill is not None else False,
                window_days=int(window_days) if window_days is not None else 30,
                now=datetime.now(UTC),
                outcome_origin=None if not outcome_origin or outcome_origin == "all" else outcome_origin,
            )
        except ForbiddenError as exc:
            return {"error": str(exc), "status": 403}
        except UnprocessableEntityError as exc:
            return {"error": str(exc), "status": 400}

    def list_referral_packs(customer_id: str = "") -> dict:
        """转介包只读工具——列表出口逐包重验，
        失效包脱敏（still_valid=false 无 pack_content）。

        暴露可选 customer_id
        ——服务层 list_packs(customer_id=...) 过滤已有，工具层补全后可按
        当前会话客户精确归属；SDK 省略参数收到 None 时归一化为空串
        （不过滤，整体列表语义保持）。空结果即"该客户当前无可见转介包"，
        不是"无法归属到该客户"。
        """
        from app.services.professionals import list_packs as svc_list_packs

        try:
            items = svc_list_packs(session, principal=principal, customer_id=customer_id or None)
            return {
                "items": [
                    {
                        "id": p["id"],
                        "party_id": p["party_id"],
                        "customer_id": p["customer_id"],
                        "case_ref": p["case_ref"],
                        "purpose": p["purpose"],
                        "still_valid": p.get("still_valid"),
                        "recheck": p.get("recheck"),
                        "missing_items": p.get("missing_items", []),
                        "expires_at": p.get("expires_at"),
                    }
                    for p in items[:20]
                ],
                "_note": "读取时重验：still_valid=false 的包已脱敏（无内容披露）；仅保留审计身份。"
                "传 customer_id 按该客户过滤；空 items 即该客户当前无可见转介包。",
            }
        except ForbiddenError as exc:
            return {"error": str(exc), "status": 403}

    return [
        ToolSpec(
            name="get_customer_states",
            description=(
                "读取客户状态（含授权裁剪与有效窗口）。默认返回当前有效状态；"
                "include_history=true 返回全部历史版本与状态变更裁决（decisions），"
                "用于解释需求/状态过去与现在如何变化"
            ),
            parameters={
                "type": "object",
                "properties": {
                    "customer_id": {"type": "string"},
                    "include_history": {
                        "type": "boolean",
                        "description": "是否包含历史版本与裁决记录，默认 false",
                        "default": False,
                    },
                },
                "required": [],
            },
            func=get_customer_states,
            read_only=True,
        ),
        ToolSpec(
            name="get_evidence_texts",
            description="读取客户证据原文：传入 evidence_ids 列表返回原文正文；不传则返回该客户可用证据索引",
            parameters={
                "type": "object",
                "properties": {"evidence_ids": {"type": "array", "items": {"type": "string"}}},
                "required": [],
            },
            func=get_evidence_texts,
            read_only=True,
        ),
        ToolSpec(
            name="list_customer_actions",
            description="列出客户的正式/演练行动（含状态与 is_drill）",
            parameters={"type": "object", "properties": {"customer_id": {"type": "string"}}, "required": []},
            func=list_customer_actions,
            read_only=True,
        ),
        ToolSpec(
            name="get_action_details",
            description="读取行动详情：正式/演练（is_drill）、状态、Outcome 结果（含 manual/evidence）与迁移历史",
            parameters={
                "type": "object",
                "properties": {"action_id": {"type": "string"}},
                "required": ["action_id"],
            },
            func=get_action_details,
            read_only=True,
        ),
        # 行动协助的真实受控入口（此前 Skill 承诺"调用协助决策"，
        # 但运行时工具目录只有 list_customer_actions——承诺与能力不一致）。
        # 该工具会写 last_assist 与审计（非只读），阻断时不产出草稿。
        ToolSpec(
            name="get_action_assist",
            description=(
                "行动协助生成门禁（受控写入：记录 last_assist 与审计，不发送、不改行动状态）。"
                "服务端重验依据是否变化、资格合同、指标硬门与同意决策：allow=false 时"
                "必须如实说明阻断原因且**不得输出草稿**；allow=true 时返回草稿与"
                "draft_source（template=服务端模板，非模型生成）。若你要生成模型草稿，"
                "把草稿全文放进 draft_text 再调用一次——服务端会在草稿生成结束时重验"
                "依据/资格/同意后才记录（draft_source=llm），仍不等于已发送。"
            ),
            parameters={
                "type": "object",
                "properties": {
                    "action_id": {"type": "string", "description": "已存在的正式行动 ID"},
                    "draft_text": {
                        "type": "string",
                        "description": "可选：模型生成的草稿全文；省略则返回服务端模板草稿",
                        "default": "",
                    },
                },
                "required": ["action_id"],
            },
            func=get_action_assist,
            read_only=False,
        ),
        # 圈选/漏斗/转介包三工具接入（与 GUI 同一服务出口，无授权旁路）
        # 可选参数在 schema 中显式声明 default——SDK
        # SchemaUtils.format_with_schema 只按 schema default 填充非 required
        # 字段，无 default 时填 None 直达函数体；声明与函数内 None 归一化
        # 双保险（省略/显式值/非法值在真实 LocalFunction 边界验证）。
        ToolSpec(
            name="run_prospect_query",
            description=(
                "受控圈选（工作台名单）：按城市/分层/风险/归属/当前有效意图或行为标签/"
                "AUM 下限筛选当前权限范围内客户。filters 为 [{field,op,value}] 数组；"
                "字段白名单 city/tier/risk_level/owner/intent/behavior/min_aum；"
                "运算符 eq/in/ge。tier 官方分层值（必须使用这些中文业务值，"
                "不要自行翻译成英文编码）：普通/金卡/白金/私行/小微；传入英文别名"
                "（gold/platinum 等）由服务端映射，未知值会被拒绝并返回合法值域。"
                "owner 字段支持第一人称指代：self/me/本人/我/我负责/我名下——"
                "服务端按当前登录身份自动解析为本人客户经理范围（返回 plan."
                "owner_ref=principal:<id> 表示已解析），也可直接传具体归属名"
                "（如 rm_demo_1）精确过滤；不要因指代解析失败回答'无法对齐'，"
                "也不要向用户索要内部账号名。"
                "返回范围内总数、命中名单与每人入选原因/依据引用。"
                "与 GUI 圈选同结果；目的用途由服务端绑定不可指定。"
            ),
            parameters={
                "type": "object",
                "properties": {
                    "filters": {
                        "type": "array",
                        "items": {
                            "type": "object",
                            "properties": {
                                "field": {"type": "string"},
                                "op": {"type": "string"},
                                "value": {},
                            },
                            "required": ["field", "op", "value"],
                        },
                    },
                    "sort": {"type": "string", "default": "aum_desc"},
                    "limit": {"type": "integer", "default": 50},
                },
                "required": ["filters"],
            },
            func=run_prospect_query,
            read_only=True,
        ),
        ToolSpec(
            name="get_action_funnel_by_type",
            description=(
                "按行动类型分组转化漏斗（只读统计）：正式/演练分别统计，"
                "窗口天数可指定（默认 30）；小样本隐藏比率只报计数；"
                "口径/去重/相关性说明随返回。"
                "outcome_origin 为结果来源第二维度（real/synthetic/unknown，"
                "默认 all 不过滤），与正式/演练正交。"
                "返回体携带 by_origin 三档分组（real/synthetic/unknown 各自"
                "的分组计数，与分别传 outcome_origin=X 过滤完全同口径）——"
                "组合统计问题（如分别列三来源的创建/触达/转化计数）一次调用"
                "即可完成，无需三次调用；三档存在跨档重叠，不得直接相加。"
            ),
            parameters={
                "type": "object",
                "properties": {
                    "drill": {"type": "boolean", "description": "false=正式（默认），true=演练", "default": False},
                    "window_days": {"type": "integer", "description": "统计窗口天数，默认 30", "default": 30},
                    "outcome_origin": {
                        "type": "string",
                        "description": "结果证据来源维度：real=真实、synthetic=合成演示、unknown=来源未知；默认 all 不过滤",
                        "default": "all",
                        "enum": ["real", "synthetic", "unknown", "all"],
                    },
                },
                "required": [],
            },
            func=get_action_funnel_by_type,
            read_only=True,
        ),
        ToolSpec(
            name="list_referral_packs",
            description=(
                "列出专业协作转介包（只读）：读取时逐包重验当前准入/冲突/案件/同意/"
                "有效期，失效包脱敏（still_valid=false，仅审计身份）。"
                "可选 customer_id 按该客户过滤（空结果即该客户当前无可见转介包，"
                "不是无法归属）；不传返回权限范围内整体列表。"
            ),
            parameters={
                "type": "object",
                "properties": {
                    "customer_id": {
                        "type": "string",
                        "description": "按客户过滤转介包；省略时返回权限范围内整体列表",
                        "default": "",
                    },
                },
                "required": [],
            },
            func=list_referral_packs,
            read_only=True,
        ),
    ]


def _recall_and_recheck(
    session: Session,
    adapter: MemoryAdapter,
    *,
    principal: PrincipalContext,
    customer_id: str,
    query: str,
) -> list[dict]:
    """召回记忆并重验：召回项须能在当前权威 State 中找到对应，否则排除并留痕。

    记忆不替代 Evidence/Claim/State：召回内容只作提示线索，不在消费端直接放行。
    scope 含 purpose/recipient/case（P0）：同客户换用途/接收方召回不到原记忆。
    """
    if adapter.mode == "disabled" or adapter.degraded:
        return []
    items = adapter.recall(
        user=principal.actor_id,
        customer_id=customer_id,
        session_key=principal.purpose,  # 会话键按用途隔离，不跨用途串会话
        query=query,
        top_k=5,
        purpose=principal.purpose,
        recipient=principal.recipient,
        case_id=principal.case_id,
    )
    if not items:
        return []
    # 重验：逐条记忆回链当前权威 State，
    # 不能因“还有任意 active”就放行所有旧快照。画像摘要格式为
    # "[画像摘要 rev=...] intent:topic=active(至 ...)"，按各 state_key 逐条匹配
    # 当前 active/review_due 且在有效期内；已撤回/过期/复核主题的记忆必须排除。
    # 同键状态值也必须
    # 重验——快照写 active 而当前已 review_due 时，不得仍宣称当前 active；
    # 重写为当前状态并标注，不能只验证键仍存在。
    states = query_states(session, principal=principal, customer_id=customer_id, now=datetime.now(UTC))
    from app.core.clock import to_utc

    now_utc = datetime.now(UTC)
    current_status: dict[str, str] = {
        s.state_key: s.status
        for s in states.states
        if s.status in {"active", "review_due"} and (s.valid_to is None or now_utc < to_utc(s.valid_to))
    }
    kept: list[dict] = []
    dropped: list[str] = []
    trimmed: list[str] = []
    for i in items:
        # （X-MEMORY-MIXED-SNAPSHOT）：逐段抽取
        # state_key 单独校验当前有效性；混合快照中失效段必须裁剪并说明，
        # 不能因另一有效项（如养老仍 active）为整条快照背书放行旧结论。
        content = i.content
        prefix = ""
        if content.startswith("[画像摘要"):
            close = content.find("]")
            if close != -1:
                prefix = content[: close + 1]
                content = content[close + 1:].strip()
        segments = [s.strip() for s in content.split("；") if s.strip()]
        rebuilt: list[str] = []
        rewritten = False
        for seg in segments:
            key, _, rest = seg.partition("=")
            key = key.strip()
            if key not in current_status:
                continue
            claimed = rest.split("(", 1)[0].strip()
            if claimed != current_status[key]:
                # 同键状态已变化（如 active→review_due），重写为当前
                # 权威状态并标注，不得沿用旧结论。
                rebuilt.append(f"{key}={current_status[key]}(状态已按当前权威重验更新)")
                rewritten = True
                continue
            rebuilt.append(seg)
        valid = rebuilt
        if not valid:
            dropped.append(i.unit_id)
            continue
        if not rewritten and len(valid) == len(segments):
            kept.append({"unit_id": i.unit_id, "content": i.content})
        else:
            # 含失效项或状态重写：重建内容并明确标注，不沿用旧结论
            new_content = "；".join(valid)
            if prefix:
                new_content = f"{prefix} {new_content}"
            # 合同（X-MEMORY-MIXED-SNAPSHOT）的裁剪标记保持不变；
            # 状态重写场景用独立标记。
            if rewritten:
                new_content += "（已按当前权威状态重验更新）"
            else:
                new_content += "（已按当前权威状态重验并裁剪失效项）"
            kept.append({"unit_id": i.unit_id, "content": new_content})
            trimmed.append(i.unit_id)
    if dropped or trimmed:
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="memory.recall.recheck_excluded",
            target=customer_id,
            reason="state_refs_no_longer_current",
            context={
                "dropped": dropped,
                "trimmed": trimmed,
                "kept": len(kept),
                "purpose": principal.purpose,
            },
        )
    return kept


def _remember_profile_snapshot(
    session: Session,
    adapter: MemoryAdapter,
    *,
    principal: PrincipalContext,
    customer_id: str,
    now: datetime,
) -> None:
    """画像 → 记忆：写入含 state_version_ref 的可失效摘要（shadow）。

    助手建议/模型输出不写为客户事实；本函数只写权威 State 摘要 + 输入 revision，
    state_version_ref 使撤权/更正/到期后可按版本失效。
    """
    if adapter.mode == "disabled" or adapter.degraded:
        return
    states = query_states(session, principal=principal, customer_id=customer_id, now=now)
    if not states.states:
        return
    summary = "；".join(f"{s.state_key}={s.status}(至 {s.display_to or '未定'})" for s in states.states[:8])
    revision = capture_input_revision(session, customer_id)
    unit_id = adapter.remember(
        user=principal.actor_id,
        customer_id=customer_id,
        session_key=principal.purpose,
        content=f"[画像摘要 rev={revision}] {summary}",
        tags=["profile_snapshot"],
        purpose=principal.purpose,
        recipient=principal.recipient,
        case_id=principal.case_id,
    )
    if unit_id:
        record_memory_ref(
            session,
            adapter=adapter,
            unit_id=unit_id,
            customer_id=customer_id,
            user=principal.actor_id,
            purpose=principal.purpose,
            recipient=principal.recipient,
            now=now,
            state_version_ref=revision,
            session_key=principal.purpose,
            case_id=principal.case_id,
        )


def build_run_context(
    session: Session,
    principal: PrincipalContext,
    *,
    customer_id: str,
    query: str,
    tools: list[ToolSpec],
    adapter: MemoryAdapter | None = None,
) -> tuple[dict, MemoryAdapter]:
    """AG-UI 与 A2A
    共用的场景上下文构建——统一 purpose、active Skills、记忆召回与当前权威
    State 重验。外层协议出口只做适配，不另建裸 runtime 上下文路径；授权仍由
    各出口执行前的 _require_run_access 与工具内门卫逐次校验。
    """
    adapter = adapter or MemoryAdapter()
    skills = active_skills_for_run([t.name for t in tools])
    recalled = _recall_and_recheck(session, adapter, principal=principal, customer_id=customer_id, query=query)
    context = {"customer_id": customer_id, "purpose": principal.purpose, "recall": recalled, "skills": skills}
    return context, adapter


class RunIn(BaseModel):
    customer_id: str
    query: str = Field(min_length=1, max_length=2000)
    session_key: str = "default"
    purpose: str | None = None  # 与 SSE 共享同一 purpose 出口
    stream: bool = False
    # 客户端可选指定
    # run_id（与 SSE ui-* 形态一致）。普通发送前端有硬超时（如 40 秒 Abort），
    # 请求中止后响应体不可读——由客户端预生成 run_id，超时后可经
    # GET /api/agent/runs/{run_id} 回读同一 run 的终态结果，不静默重跑。
    # 缺省仍由服务端生成；服务端登记归属（actor）后其他主体不可读取。
    run_id: str = Field(default="", max_length=64, pattern=r"^[A-Za-z0-9\-_]*$")


class AgUiRunIn(BaseModel):
    """AG-UI 标准 RunAgentInput：POST /api/agent/run → SSE 事件流。

    - `messages`：对话消息（取最后一条 user 消息为本次查询）。
    - `metadata.customer_id`：受控客户主体（必须，与 GET 出口同门卫）。
    - `threadId`/`runId`：缺省由服务端生成（runId 与 SSE 事件/run 审计一致）。
    """

    threadId: str = ""
    runId: str = ""
    messages: list[dict] = Field(min_length=1)
    metadata: dict = Field(default_factory=dict)


def _effective_purpose(principal: PrincipalContext, body_purpose: str | None) -> str:
    """普通发送与 SSE 统一：body.purpose 显式优先，否则用 principal 的用途头。"""
    if body_purpose and body_purpose != principal.purpose:
        # 显式传入与用途头不一致 → 拒绝，不静默取宽松值
        raise UnprocessableEntityError("purpose mismatch between body and header")
    return principal.purpose


def _require_run_access(session: Session, principal: PrincipalContext, customer_id: str) -> None:
    """受控 Run 执行前客户门卫：范围外客户进 runtime 前拒绝。"""
    subj = session.execute(select(m.Subject).where(m.Subject.id == customer_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("unknown customer")
    roles = set(principal.roles)
    view = "audit" if "auditor" in roles and not (roles & {"rm", "lead", "admin"}) else "customer_service"
    decision = check_customer_access(
        principal, customer_owner=subj.owner, customer_org=subj.org, view=view, purpose=principal.purpose
    )
    if not decision.allow:

        raise ForbiddenError(f"no access to customer ({decision.reason_code})")



# 运行生命周期状态机——实证：AIRun 在 runtime 结束后才由
# _finish_ai_run 建立，执行中 GET /api/agent/runs/{run_id} 一律 404；前端把
# 首次 404 当"运行未建立/被授权拦截"立即终止，12×10s 恢复轮询从未生效，
# >40 秒正常运行结果在页面上丢失。合同：受理（accepted）→执行中（running）
# →终态（finished/failed/cancelled）三段可观测，同一 run_id 只产生一次
# runtime 执行；终态写回受理行（单行生命周期，见 _finish_ai_run pre_run）。
RUN_STATUS_ACCEPTED = "accepted"
RUN_STATUS_RUNNING = "running"
# 补充：单行生命周期——受理行即最终行，终态由 _finish_ai_run
# 写回同一行（pre_run 参数），run_id 不产生第二行；SSE/A2A 出口不预登记，
# 维持每请求一行（合同不回归）。


def _model_fingerprint() -> str:
    """当前模型配置指纹（/H-PROVIDER-SAMPLE）。

    provider 采样按指纹分组：切换模型/base_url 后旧样本不再冒充新配置健康。
    规则降级运行记 rule_fallback 指纹，天然与健康采样分离。
    """
    from app.config import get_settings

    settings = get_settings()
    base = (settings.llm_base_url or "").rstrip("/")
    host = base.split("//")[-1] if base else "default"
    return f"{host}/{settings.llm_model}"


# AI 运行失败类型化七类。
# 业务任务成败（授权拒绝/管道失败/取消）与 provider 是否健康分离——
# 授权失败不污染 provider 故障分母，也不能靠过滤一切失败制造 healthy。
ERROR_CATEGORY_SUCCESS = "success"
ERROR_CATEGORY_RULE_FALLBACK = "rule_fallback"
ERROR_CATEGORY_AUTH_BEFORE = "auth_denied_before"
ERROR_CATEGORY_AUTH_AFTER = "auth_denied_after"
ERROR_CATEGORY_PROVIDER = "provider_error"
ERROR_CATEGORY_PIPELINE = "pipeline_error"
ERROR_CATEGORY_CANCELLED = "cancelled"
# 本地运行配置/SDK 构造
# 错误单独分类——实证：空 base_url 时 SDK 构造 ValidationError 被
# 计作 provider_error（模型从未被调用，健康误报 degraded/告警误开）。配置/
# 构造失败是本地问题，不计 provider 故障分母、不触发 llm_provider_error 告警。
ERROR_CATEGORY_CONFIG = "config_error"


# 真实模型运行时 mode 集合：DeepAgent 为首选，ReAct 为回退）
REAL_MODEL_MODES = frozenset({"openjiuwen_deepagent", "openjiuwen_react"})
# DeepAgent 构造失败回退 ReAct 的复合 mode——回退链仍是真实模型主链
# （不再是 DeepAgent 形态，但也不是规则降级），成败按回退实际执行结果判定。
DEEP_FALLBACK_MODE_PREFIX = "openjiuwen_deepagent→fallback:openjiuwen_react"


def _is_real_model_mode(runtime_mode: str) -> bool:
    """真实模型链判定：deepagent/react 原生 mode 或 Deep→ReAct 回退复合 mode。

    旧实现 `runtime_mode not in REAL_MODEL_MODES` 会把回退成功的复合 mode
    误判为规则降级（error_category=rule_fallback、模型指纹 rule_fallback）。
    """
    return runtime_mode in REAL_MODEL_MODES or runtime_mode.startswith(DEEP_FALLBACK_MODE_PREFIX)


def _derive_error_category(*, status: str, error_summary: str, runtime_mode: str, explicit: str = "") -> str:
    """失败类别推导：显式传入优先；缺省按 error_summary 前缀；未识别的
    failed 保守计 provider_error（不静默过滤）。

    本地配置/SDK 构造失败（agent_error:config:* / agent_error:pre_stream
    前的构造类 ValidationError）计 config_error——模型未被调用，不是 provider
    故障；不计 provider 分母、不触发 llm_provider_error 告警。
    """
    if explicit:
        return explicit
    if status == "finished":
        return ERROR_CATEGORY_RULE_FALLBACK if not _is_real_model_mode(runtime_mode) else ERROR_CATEGORY_SUCCESS
    if status == "cancelled":
        return ERROR_CATEGORY_CANCELLED
    if error_summary.startswith("a2a_continued_access_denied"):
        return ERROR_CATEGORY_AUTH_AFTER
    if error_summary.startswith("a2a_access_denied"):
        return ERROR_CATEGORY_AUTH_BEFORE
    if error_summary.startswith("agent_error:config"):
        # 本地配置/SDK 构造失败——模型未被调用，不是 provider 故障；
        # 不计 provider 分母、不触发 llm_provider_error 告警
        return ERROR_CATEGORY_CONFIG
    if error_summary.startswith(("agent_error:pre_stream", "agent_error:a2a_context")):
        # 上下文构建失败（DB/记忆/授权上下文准备），未触达模型（合同：
        # a2a_context 构造失败=管道错误，保持既有分类不回归）
        return ERROR_CATEGORY_PIPELINE
    # runtime 调用链失败（a2a_send/a2a_stream/模型流错误事件/未知前缀）：
    # 模型调用未成功完成，保守计 provider 故障
    return ERROR_CATEGORY_PROVIDER



# 审计/持久存储异常脱敏统一出口——依赖/上游异常可能携带密钥、客户原文或
# 内部路径，截短不是脱敏；持久审计与备份出口不得原样保存任意敏感异常文本。
# 合同：持久层（AIRun.error_summary / AuditLog.context）只保存安全类别
# （error_class）、异常类型（exc_type）与关联 run_id；原始异常文本一律
# 由调用方决定是否入服务端日志（标准 logging，不入持久存储）。
_SENSITIVE_CONTEXT_KEYS = frozenset({"error", "server_error_detail"})


def _safe_exception_fields(exc: BaseException, *, run_id: str = "") -> dict:
    """把异常转成可持久化的安全字段（不含原始异常文本）。

    - error_class：受控错误类别（起按异常类型映射，供排障分类）；
    - exc_type：异常类型名（`type(exc).__name__`，无参数与消息，安全）；
    - run_id：关联运行（可定位，非敏感）。
    """
    return {
        "error_class": _classify_exception(exc),
        "exc_type": type(exc).__name__,
        **({"run_id": run_id} if run_id else {}),
    }


def _classify_exception(exc: BaseException) -> str:
    """异常类型的安全分类（不携带原始消息文本）。"""
    name = type(exc).__name__
    if isinstance(exc, ForbiddenError):
        return "auth"
    if isinstance(exc, (DependencyError, ConnectionError, TimeoutError)):
        return "dependency"
    if isinstance(exc, UnprocessableEntityError):
        return "validation"
    if isinstance(exc, asyncio.CancelledError):
        return "cancelled"
    return f"exc:{name}"


def sanitize_audit_context(context: dict | None, *, run_id: str = "", exc: BaseException | None = None) -> dict:
    """审计 context 脱敏——敏感键（原始异常文本）替换为安全字段。

    - 已是安全结构（error_class/exc_type）的键保持；
    - error/server_error_detail 等携带原始异常文本的键替换为
      _safe_exception_fields(exc)（无 exc 时只给 error_class="unclassified"）；
    - 其余键原样保留（tool_calls/recalled 等非敏感诊断字段）。
    """
    ctx = dict(context or {})
    if exc is not None:
        safe = _safe_exception_fields(exc, run_id=run_id)
        for key in list(ctx.keys()):
            if key in _SENSITIVE_CONTEXT_KEYS:
                ctx[key] = safe
        if not any(key in _SENSITIVE_CONTEXT_KEYS for key in ctx):
            ctx["error"] = safe
    return ctx


def _log_safe_exception(message: str, run_id: str, exc: BaseException) -> None:
    """（沿 /0012，
    标准 logger 安全异常出口。

    实证：`logging.getLogger("cdp.agent").exception(...)` 的
    消息即便只写异常类型，record.exc_info 仍携带完整原始异常消息与栈——
    把原文从审计搬到 logger 不等于日志脱敏。合同：
    - 消息文本只含 run_id 与安全字段（error_class/exc_type），不含 str(exc)；
    - 不传 exc_info（不附原始异常/栈到任意日志 handler）；
    - 失败可定位性由持久 AIRun（error_summary 安全前缀）与 AuditLog
      （sanitize_audit_context 安全结构）承担，logger 与审计同一安全口径。
    """
    safe = _safe_exception_fields(exc, run_id=run_id)
    logging.getLogger("cdp.agent").error(
        "%s [run_id=%s error_class=%s exc_type=%s]",
        message,
        run_id,
        safe["error_class"],
        safe["exc_type"],
    )


def _finish_ai_run(
    session: Session,
    *,
    run_id: str,
    principal: PrincipalContext,
    customer_id: str,
    runtime_mode: str,
    tools: list[ToolSpec],
    started_at: datetime,
    status: str,
    error_summary: str,
    adapter_mode: str,
    tool_trace: list[dict],
    result_text: str = "",
    error_category: str = "",
    pre_run: m.AIRun | None = None,
) -> m.AIRun:
    """终态持久化 + 真实采样与告警开/解闭环。

    同步入口传入 pre_run（受理预登记行）时终态写回同一行——
    单行生命周期（accepted→running→终态），run_id 不产生第二行；
    SSE/A2A 出口不传 pre_run，维持每请求一行（合同不回归）。
    """
    category = _derive_error_category(
        status=status, error_summary=error_summary, runtime_mode=runtime_mode, explicit=error_category
    )
    if pre_run is not None:
        ai_run = pre_run
        ai_run.model = _model_fingerprint() if _is_real_model_mode(runtime_mode) else "rule_fallback"
        ai_run.tools = [t.name for t in tools]
        ai_run.tool_trace = tool_trace  # 工具轨迹持久化，可核（同步/流式同等）
        ai_run.status = status
        ai_run.memory_mode = adapter_mode
        ai_run.finished_at = datetime.now(UTC)
        ai_run.duration_ms = int((datetime.now(UTC) - started_at).total_seconds() * 1000)
        ai_run.error_summary = error_summary[:240]
        ai_run.error_category = category
        ai_run.result_text = result_text or ""
    else:
        ai_run = m.AIRun(
            id=new_id("air"),
            run_id=run_id,
            actor=principal.actor_id,
            customer_id=customer_id,
            # 模型指纹（H-PROVIDER-SAMPLE）：external:<host>/<model> 或 rule_fallback，
            # 健康采样只统计与当前配置匹配的指纹，不混用旧 provider 样本
            model=_model_fingerprint() if _is_real_model_mode(runtime_mode) else "rule_fallback",
            prompt_version="agent-v1",
            tools=[t.name for t in tools],
            tool_trace=tool_trace,  # 工具轨迹持久化，可核（同步/流式同等）
            status=status,
            memory_mode=adapter_mode,
            started_at=started_at,
            finished_at=datetime.now(UTC),
            duration_ms=int((datetime.now(UTC) - started_at).total_seconds() * 1000),
            error_summary=error_summary[:240],
            error_category=category,
            # 最小结果文本随终态持久（A2A 冷路径回读）
            result_text=result_text or "",
        )
    session.add(ai_run)
    # AI 运行真实采样——成功/失败计数 + 模型错误告警开/解闭环
    from app.services.metrics import M_AI_FAIL, M_AI_OK, incr, open_alert, resolve_alert

    now = datetime.now(UTC)
    incr(session, M_AI_OK if status == "finished" else M_AI_FAIL, now=now)
    # 修正：llm_provider_error 告警仅对真实 provider 故障开/解——授权
    # 拒绝/取消/管道失败/本地配置与构造失败（config_error）不误报
    # 模型降级；成功（含规则降级成功）解告警
    if category == ERROR_CATEGORY_PROVIDER:
        open_alert(session, key="llm_provider_error", reason=error_summary, now=now)
    elif category in (ERROR_CATEGORY_SUCCESS, ERROR_CATEGORY_RULE_FALLBACK):
        resolve_alert(session, key="llm_provider_error", now=now)
    return ai_run


def _sse_text_chunks(text: str, size: int = 120):
    """把服务端追加的权威结论切成流式增量（保持 AG-UI 文本事件形态）。"""
    for i in range(0, len(text), size):
        yield text[i:i + size]


def _trace_result_dicts(tool_trace: list[dict], key: str) -> list[dict]:
    """从工具轨迹中筛出带某结构化键的结果（结果结构判定，不依赖工具名）。"""
    out: list[dict] = []
    for entry in tool_trace:
        result = entry.get("result")
        if isinstance(result, dict) and isinstance(result.get(key), str) and result[key].strip():
            out.append(result)
    return out


def _funnel_results(tool_trace: list[dict]) -> list[dict]:
    return [
        entry["result"]
        for entry in tool_trace
        if isinstance(entry.get("result"), dict) and isinstance(entry["result"].get("by_origin"), dict)
    ]


_ORIGIN_WORDS = {
    "real": ("real", "真实"),
    "synthetic": ("synthetic", "合成", "演示"),
    "unknown": ("unknown", "未知"),
}

# 阶段词表：counts 必须绑定到字段，不能拿"全文出现过的数字集合"判语义。
_STAGE_WORDS: tuple[tuple[str, tuple[str, ...]], ...] = (
    ("unique_customers", ("去重客户", "客户总数", "客户数", "人数", "客户")),
    ("created", ("创建", "新建", "生成")),
    ("contacted", ("触达", "联系")),
    ("feedback", ("反馈", "回访")),
    ("converted", ("转化", "成交")),
    ("lost", ("流失",)),
)

# 合法日期/窗口/阈值语境：这些数字不是"计数"，误杀等于删掉正确解释。
_THRESHOLD_WORDS = (
    "不足",
    "少于",
    "低于",
    "至少",
    "超过",
    "高于",
    "最多",
    "阈值",
    "上限",
    "下限",
    "以上",
    "以下",
    "约",
)
_DATE_UNITS = ("天", "日", "周", "月", "年", "小时", "分钟", "秒", "%", "％")
_CN_DIGIT = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
_CN_UNIT = {"十": 10, "百": 100, "千": 1000}
_CN_COUNTERS = ("条", "个", "人", "次", "笔", "项", "名", "位", "只")
_NUM_RE = re.compile(r"\d+|[零〇一二两三四五六七八九十百千]+")


def _empty_stage_values() -> dict[str, dict[str, set[int]]]:
    return {origin: {stage: {0} for stage, _ in _STAGE_WORDS} for origin in _ORIGIN_WORDS}


def _stats_values_by_origin_and_stage(stats_list: list[dict]) -> dict[str, dict[str, set[int]]]:
    """权威统计结构 → {来源档: {阶段/客户数: 允许的取值集合}}。

    每个档都允许 0：空档的"没有/0"是权威结构本身可推出的结论。
    按 stage/客户数逐字段比对，不再用"该档出现过的全部数字"做集合判定。
    """
    values = _empty_stage_values()
    for stats in stats_list:
        for origin, block in (stats.get("by_origin") or {}).items():
            if origin not in values or not isinstance(block, dict):
                continue
            for group in block.get("groups") or []:
                if not isinstance(group, dict):
                    continue
                for stage, value in (group.get("stages") or {}).items():
                    if stage not in values[origin]:
                        continue
                    try:
                        values[origin][stage].add(int(value))
                    except (TypeError, ValueError):
                        continue
                try:
                    values[origin]["unique_customers"].add(int(group.get("unique_customers") or 0))
                except (TypeError, ValueError):
                    continue
    return values


def _stats_buckets(stats_list: list[dict]) -> list[dict]:
    """每次统计工具返回单独一档，保留 scope/窗口，供句子按维度绑定。"""
    buckets: list[dict] = []
    for stats in stats_list:
        window = stats.get("window")
        days = window.get("days") if isinstance(window, dict) else None
        buckets.append(
            {
                "scope": str(stats.get("scope") or ""),
                "days": days,
                "values": _stats_values_by_origin_and_stage([stats]),
            }
        )
    return buckets


def _merge_bucket_values(buckets: list[dict]) -> dict[str, dict[str, set[int]]]:
    merged = _empty_stage_values()
    for bucket in buckets:
        for origin, stages in bucket["values"].items():
            for stage, allowed in stages.items():
                merged[origin][stage] |= allowed
    return merged


def _values_for_sentence(buckets: list[dict], sentence: str) -> dict[str, dict[str, set[int]]]:
    """按句子显式提到的正式/演练维度与窗口天数收窄比对范围。

    多次工具查询（不同 scope/窗口）不能混成一个数字池；句子没提
    维度时保持全量（不会被误判成另一维度）。
    """
    chosen = buckets
    if "正式" in sentence:
        subset = [b for b in chosen if b["scope"] == "formal"]
        if subset:
            chosen = subset
    elif "演练" in sentence:
        subset = [b for b in chosen if b["scope"] == "drill"]
        if subset:
            chosen = subset
    window = re.search(r"(\d+)\s*[天日]", sentence)
    if window:
        days = int(window.group(1))
        subset = [b for b in chosen if b["days"] == days]
        if subset:
            chosen = subset
    return _merge_bucket_values(chosen)


def _cn_number_to_int(token: str) -> int | None:
    total = 0
    section = 0
    number = 0
    for char in token:
        if char in _CN_DIGIT:
            number = _CN_DIGIT[char]
        elif char in _CN_UNIT:
            unit = _CN_UNIT[char]
            if number == 0:
                number = 1
            section += number * unit
            number = 0
        else:
            return None
    return total + section + number


def _nearest_origin_in_sentence(origins: list[tuple[int, int, str]], start: int) -> str:
    """数字归属哪个来源档：取同句最近的来源提及（同距离优先前置）。"""
    best = origins[0][2]
    best_dist = abs(origins[0][0] - start)
    for begin, end, origin in origins:
        if begin <= start < end:
            return origin
        dist = start - end if begin < start else begin - start
        if dist < best_dist:
            best, best_dist = origin, dist
    return best


def _nearest_stage(sentence: str, start: int, end: int) -> str | None:
    best: str | None = None
    best_dist = 99
    window_start = max(0, start - 8)
    window_end = min(len(sentence), end + 8)
    for stage, words in _STAGE_WORDS:
        for word in words:
            idx = sentence.find(word, window_start, window_end)
            while idx != -1:
                w_end = idx + len(word)
                if w_end <= start:
                    dist = start - w_end
                elif idx >= end:
                    dist = idx - end
                else:
                    dist = 0
                if dist < best_dist:
                    best, best_dist = stage, dist
                idx = sentence.find(word, idx + 1, window_end)
    return best


def _is_date_or_threshold(sentence: str, start: int, end: int) -> bool:
    prefix = sentence[max(0, start - 8):start]
    if any(word in prefix for word in _THRESHOLD_WORDS):
        return True
    following = sentence[end:end + 2]
    return bool(following) and following.startswith(_DATE_UNITS)


def _is_count_expression(sentence: str, start: int, token: str) -> bool:
    """中文数词是否真的在计数（"统一口径"里的"一"不是计数）。"""
    if token[0].isdigit():
        return True
    end = start + len(token)
    following = sentence[end:end + 1]
    if following in _CN_COUNTERS:
        return True
    return _nearest_stage(sentence, start, end) is not None


def _sentence_conflicts(sentence: str, values: dict[str, dict[str, set[int]]]) -> bool:
    origins: list[tuple[int, int, str]] = []
    for origin, words in _ORIGIN_WORDS.items():
        for word in words:
            idx = sentence.find(word)
            while idx != -1:
                origins.append((idx, idx + len(word), origin))
                idx = sentence.find(word, idx + 1)
    if not origins:
        return False
    for match in _NUM_RE.finditer(sentence):
        raw = match.group()
        if raw[0].isdigit():
            value = int(raw)
        else:
            if not _is_count_expression(sentence, match.start(), raw):
                continue
            parsed = _cn_number_to_int(raw)
            if parsed is None:
                continue
            value = parsed
        if _is_date_or_threshold(sentence, match.start(), match.end()):
            continue
        origin = _nearest_origin_in_sentence(origins, match.start())
        stage = _nearest_stage(sentence, match.start(), match.end())
        if stage is not None:
            allowed = values[origin][stage]
        else:
            # 未绑定阶段的数字退回到"该档所有已返回计数"的并集，
            # 日期/阈值已在上面排除，不会把窗口天数误判为计数。
            allowed = set().union(*values[origin].values())
        if value not in allowed:
            return True
    return False


def _filter_conflicting_narration(narrative: str, buckets: list[dict]) -> tuple[str, bool]:
    """逐句剔除与权威字段冲突的解释，保留其它正确分项（不整题清空）。"""
    if not narrative:
        return "", False
    segments = re.findall(r"[^。！？!?；;\n]+[。！？!?；;\n]?", narrative)
    kept: list[str] = []
    suppressed = False
    for segment in segments:
        if not segment.strip():
            continue
        if _sentence_conflicts(segment, _values_for_sentence(buckets, segment)):
            suppressed = True
            continue
        kept.append(segment)
    return "".join(kept).strip(), suppressed


def _assist_drafts_by_action(tool_trace: list[dict]) -> dict[str, list[str]]:
    """按行动收集本次全部已产出的草稿正文。

    真实 Skill 固定先取服务端模板、再把模型稿作为 `draft_text` 调同一工具，
    因此同一行动会有多条成功结果。重验去重按行动，**产物收集不能跳过后续
    草稿**——否则拒绝时只清首条模板，模型稿仍会披露。
    """
    drafts: dict[str, list[str]] = {}
    for entry in tool_trace:
        result = entry.get("result")
        if entry.get("tool") != "get_action_assist" or not isinstance(result, dict):
            continue
        if not result.get("allow"):
            continue
        action_id = str(result.get("action_id") or "")
        if not action_id:
            continue
        text = str(result.get("text") or "").strip()
        collected = drafts.setdefault(action_id, [])
        if text and text not in collected:
            collected.append(text)
    return drafts


def _assist_end_gate_results(
    session: Session | None, principal: PrincipalContext | None, tool_trace: list[dict]
) -> tuple[list[str], list[dict], list[str]]:
    """生成结束门禁：对本次已产出草稿的行动再次只读重验。

    返回 `(notices, blocked_actions, draft_texts)`：拒绝时给出可观察的阻断结果
    （行动 ID/原因/恢复步骤）并交回该行动的**全部**草稿正文，由收口函数从最终
    输出中移除；重验只做一次去重，不跳过同行动的后续草稿。
    """
    if session is None or principal is None:
        return [], [], []
    from app.services.actions import recheck_assist

    notices: list[str] = []
    blocked: list[dict] = []
    drafts: list[str] = []
    for action_id, outputs in _assist_drafts_by_action(tool_trace).items():
        try:
            # 结束重验必须读新鲜权威：先结束运行期间的读事务（WAL 快照隔离），
            # 否则生成期间发生的撤权/依据变化不可见。
            session.commit()
            session.expire_all()
            again = recheck_assist(session, principal=principal, action_id=action_id, now=datetime.now(UTC))
            allowed = bool(again.get("allow"))
            reason = str(again.get("reason_code") or "")
        except Exception:  # noqa: BLE001 - 取不到结论时不编造"仍允许"
            allowed, reason = False, "recheck_unavailable"
        if allowed:
            continue
        blocked.append(
            {
                "action_id": action_id,
                "reason_code": reason,
                "recovery": "按原因处理（如重新取得客户同意、更新依据）后重新生成协助草稿",
            }
        )
        drafts.extend(outputs)
        notices.append(
            f"结束门禁重验：行动 {action_id} 当前已不允许输出草稿（原因 {reason}），"
            "该草稿已从回答中移除且未发送。恢复步骤：按原因处理（如重新取得客户同意、"
            "更新依据）后重新生成协助草稿。"
        )
    return notices, blocked, drafts


_MARKUP_CHARS = set(" \t\r\n\u3000*#>`~_")


def _normalized_without_markup(text: str) -> str:
    return "".join(ch for ch in text if ch not in _MARKUP_CHARS).lower()


def _action_section_headers(text: str, action_ids: set[str]) -> list[tuple[int, str]]:
    """回答中带冒号的行动区段标题位置。

    授权属于 action_id 及其裁决，不属于字符串。回答若以「行动<action_id>：」
    这类区段标题给出草稿，标题就是该段草稿的归属证据；只把普通叙述里出现
    的行动 ID 当作归属会把不同区段混为一谈，因此这里要求 ID 后紧跟冒号。
    """
    headers: list[tuple[int, str]] = []
    for action_id in action_ids:
        if not action_id:
            continue
        pattern = re.compile(rf"(?<![A-Za-z0-9_-]){re.escape(action_id)}(?![A-Za-z0-9_-])\s*[：:]")
        headers.extend((match.start(), action_id) for match in pattern.finditer(text))
    return sorted(headers)


def _draft_owner(pos: int, headers: list[tuple[int, str]]) -> str:
    """某个位置之前最近的行动区段标题所属 action_id；无标题时返回空串。"""
    owner = ""
    for start, action_id in headers:
        if start >= pos:
            break
        owner = action_id
    return owner


def _protected_spans(
    text: str,
    keep_texts: list[str],
    headers: list[tuple[int, str]] | None = None,
    allowed_ids: set[str] | None = None,
) -> list[tuple[int, int]]:
    """获准行动完整草稿在最终文本中的区间。

    授权属于 action_id 及其裁决，不属于字符串：这些区间内的文字由合法行动
    拥有，删除被拒草稿时不能按全文 replace 一并抹掉。回答带有行动区段标题时，
    只有归属获准行动的命中才算合法区间——同文双区段里被拒段落不会被另一个
    获准行动的相同文字"顺带保护"；没有标题证据时沿用全文保护，避免误删。
    """
    spans: list[tuple[int, int]] = []
    headers = headers or []
    allowed = allowed_ids or set()
    for keep in keep_texts:
        body = (keep or "").strip()
        if not body:
            continue
        start = text.find(body)
        while start != -1:
            if not headers or _draft_owner(start, headers) in allowed:
                spans.append((start, start + len(body)))
            start = text.find(body, start + 1)
    return spans


def _unprotected_ranges(start: int, end: int, protected: list[tuple[int, int]]) -> list[tuple[int, int]]:
    """一次草稿命中去掉合法区间后，真正需要删除的字符区间。"""
    ranges: list[tuple[int, int]] = []
    cursor = start
    for span_start, span_end in sorted(protected):
        if span_end <= cursor or span_start >= end:
            continue
        if span_start > cursor:
            ranges.append((cursor, span_start))
        cursor = max(cursor, span_end)
        if cursor >= end:
            break
    if cursor < end:
        ranges.append((cursor, end))
    return ranges


def _delete_ranges(text: str, ranges: list[tuple[int, int]]) -> str:
    merged: list[list[int]] = []
    for start, end in sorted(ranges):
        if end <= start:
            continue
        if merged and start <= merged[-1][1]:
            merged[-1][1] = max(merged[-1][1], end)
        else:
            merged.append([start, end])
    parts: list[str] = []
    cursor = 0
    for start, end in merged:
        parts.append(text[cursor:start])
        cursor = end
    parts.append(text[cursor:])
    return "".join(parts)


def _reproduces_draft(segment: str, draft_norm: str, keep_norms: list[str]) -> bool:
    """判断回答片段是否在复述该草稿（容许空白/Markdown 强调差异）。

    逐字相同之外还要覆盖模型重新排版或轻度复述：片段包含草稿全文，或与草稿
    字符重合度 ≥ 70% 视为复述；但片段若本身在复述**合法**草稿则不算，避免
    把允许输出的行动草稿一起误删。
    """
    segment_norm = _normalized_without_markup(segment)
    if not segment_norm:
        return False
    if draft_norm in segment_norm:
        return True
    if len(draft_norm) < 12:  # 过短草稿只做包含判断，避免误判普通短句
        return False

    def _overlap(source: str) -> float:
        matcher = difflib.SequenceMatcher(None, source, segment_norm, autojunk=False)
        matched = sum(block.size for block in matcher.get_matching_blocks())
        return matched / len(source)

    if any(keep_norm and _overlap(keep_norm) >= 0.7 for keep_norm in keep_norms):
        return False
    return _overlap(draft_norm) >= 0.7


def _strip_blocked_drafts(
    text: str,
    blocked_by_action: dict[str, list[str]],
    allowed_by_action: dict[str, list[str]],
) -> str:
    """移除被拒行动的草稿正文，其它正确分项保留。

    授权按行动归属：先按回答中的「行动<action_id>：」区段标题判定每处命中属于
    哪个行动，再只删除被拒行动的命中；获准行动的相同文字（含完全同文）保持
    完整。没有区段标题证据时沿用 的合法区间保护（不按全文 replace 误删），
    模型改变排版/轻度复述时仍按句子粒度屏蔽被拒内容。
    """
    keep_texts = [draft for outputs in allowed_by_action.values() for draft in outputs]
    keep_norms = [n for n in (_normalized_without_markup(t) for t in keep_texts) if n]
    allowed_ids = {action_id for action_id in allowed_by_action if action_id}
    blocked_ids = {action_id for action_id in blocked_by_action if action_id}
    headers = _action_section_headers(text, allowed_ids | blocked_ids)
    protected = _protected_spans(text, keep_texts, headers, allowed_ids)
    pending: list[str] = []
    for drafts in blocked_by_action.values():
        for draft in drafts:
            body = (draft or "").strip()
            if not body or not text:
                continue
            occurrences: list[tuple[int, int]] = []
            pos = text.find(body)
            while pos != -1:
                occurrences.append((pos, pos + len(body)))
                pos = text.find(body, pos + 1)
            if not occurrences:
                pending.append(body)
                continue
            # 逐字命中：只删除被拒行动真正拥有的字符，合法行动草稿区间保持完整。
            ranges: list[tuple[int, int]] = []
            for start, end in occurrences:
                section_owner = _draft_owner(start, headers)
                if headers and section_owner in allowed_ids:
                    # 该命中位于获准行动区段：归属获准行动，不得因同文被删。
                    continue
                ranges.extend(_unprotected_ranges(start, end, protected))
            if ranges:
                text = _delete_ranges(text, ranges).strip()
                headers = _action_section_headers(text, allowed_ids | blocked_ids)
                protected = _protected_spans(text, keep_texts, headers, allowed_ids)
    for body in pending:
        draft_norm = _normalized_without_markup(body)
        if not draft_norm or not text:
            continue
        segments = re.findall(r"[^。！？!?；;\n]+[。！？!?；;\n]?", text)
        kept: list[str] = []
        removed = False
        for segment in segments:
            if segment.strip() and _reproduces_draft(segment, draft_norm, keep_norms):
                removed = True
                continue
            kept.append(segment)
        if removed:
            text = "".join(kept).strip()
    return text


def _finalize_answer(
    session: Session,
    principal: PrincipalContext,
    answer: str,
    tool_trace: list[dict],
) -> tuple[str, dict]:
    """最终答案忠实性收口。

    统一结果被同步、AG-UI、A2A 同步/流式与 AIRun 持久化共同消费：

    - 统计类工具结果：服务端确定性表是数字真源；模型叙述按
      "来源档 + 阶段/客户数"逐字段比对，只删除冲突分句并保留其它正确分项，
      合法日期/窗口/阈值不误杀；
    - 行动协助：运行结束时对已产出草稿的行动再重验一次，拒绝时**移除该行动
      全部草稿正文**（服务端模板与模型稿都算）并给出行动 ID/原因/恢复步骤；
      其它正确分项保留，只有确实没有其它可输出正文时才用统一阻断兜底。
    """
    meta: dict = {
        "authoritative_statistics": False,
        "model_narration_suppressed": False,
        "assist_end_gate": [],
        "blocked_actions": [],
    }
    text = (answer or "").strip()
    notices, blocked, _drafts = _assist_end_gate_results(session, principal, tool_trace)
    drafts_by_action = _assist_drafts_by_action(tool_trace)
    blocked_ids = {str(item.get("action_id") or "") for item in blocked}
    blocked_by_action: dict[str, list[str]] = {}
    for action_id, outputs in drafts_by_action.items():
        if action_id in blocked_ids:
            blocked_by_action[action_id] = outputs
    allowed_by_action = {
        action_id: outputs for action_id, outputs in drafts_by_action.items() if action_id not in blocked_ids
    }
    text = _strip_blocked_drafts(text, blocked_by_action, allowed_by_action)
    meta["blocked_actions"] = blocked

    stats_list = _funnel_results(tool_trace)
    parts: list[str] = []
    if stats_list:
        meta["authoritative_statistics"] = True
        blocks = [r["authoritative_markdown"] for r in _trace_result_dicts(tool_trace, "authoritative_markdown")]
        # 去掉被重复的同一张表（同一次运行可能多次调用同一工具）
        for block in blocks:
            if block not in parts:
                parts.append(block)
        if text:
            text, suppressed = _filter_conflicting_narration(text, _stats_buckets(stats_list))
            meta["model_narration_suppressed"] = suppressed
            if text:
                parts.append("## 模型解读（数字以上表为准）\n" + text)
            if suppressed:
                parts.append("说明：模型叙述中与工具返回不一致的来源/阶段数字已省略；数字口径以权威表为准。")
        text = "\n\n".join(parts).strip()
    elif blocked and not text:
        # 只有被阻断的草稿而没有其它内容：给出可观察的阻断结果，不留空白回答。
        text = "已阻断：协助草稿在结束门禁被拒绝，草稿未发送。"

    if notices:
        meta["assist_end_gate"] = notices
        text = (text + "\n\n" + "\n".join(notices)).strip()
    return text, meta


def _register_run_lifecycle(
    session: Session,
    *,
    run_id: str,
    principal: PrincipalContext,
    customer_id: str,
    runtime_mode: str,
    started_at: datetime,
) -> m.AIRun:
    """运行受理即预登记 AIRun（status=accepted）。

    执行前拦截已过（_require_run_access），受理行证明"运行已建立"——
    GET /api/agent/runs/{run_id} 在执行中不再 404；终态由 _finish_ai_run
    写回同一行（pre_run），受理行不计入成功/失败分母
    （M_AI_OK/M_AI_FAIL 只在终态计入）。
    """
    pre = m.AIRun(
        id=new_id("air"),
        run_id=run_id,
        actor=principal.actor_id,
        customer_id=customer_id,
        model=_model_fingerprint() if _is_real_model_mode(runtime_mode) else "rule_fallback",
        prompt_version="agent-v1",
        tools=[],
        tool_trace=[],
        status=RUN_STATUS_ACCEPTED,
        memory_mode="shadow",
        started_at=started_at,
        finished_at=None,
        duration_ms=None,
        error_summary="",
        error_category="",
        result_text="",
    )
    session.add(pre)
    session.flush()
    return pre


def _mark_run_running(run: m.AIRun) -> None:
    """受理行状态推进 running（runtime 调用前）。"""
    run.status = RUN_STATUS_RUNNING


@router.post("/api/agent/runs")
def run_agent_endpoint(
    body: RunIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    now = datetime.now(UTC)
    purpose = _effective_purpose(principal, body.purpose)
    # 客户端可预生成 run_id——前端超时 Abort 后响应体不可读，
    # 凭预生成 run_id 回读同一 run 终态；服务端登记归属（AIRun.actor），
    # 其他主体不可读取。与已存在 run_id 冲突时拒绝（不静默覆盖他人运行）。
    run_id = body.run_id or new_id("run")
    if body.run_id:
        existing = session.execute(select(m.AIRun).where(m.AIRun.run_id == body.run_id).limit(1)).scalars().first()
        if existing is not None:
            raise ConflictError(f"run_id already exists: {body.run_id}", retry_safe=False)
    # 执行前拦截：范围外客户的受控 Run 在
    # runtime 调用前被拒，不进入模型、不产生轨迹。
    _require_run_access(session, principal, body.customer_id)

    # 受理即预登记
    # AIRun（accepted）并立即提交——实证：终态行在 runtime
    # 结束后才建立，执行中 GET 回读 404 被前端判"运行未建立"，>40 秒运行的
    # 12×10s 恢复轮询从未生效。预登记行含归属（actor）与客户（customer_id），
    # 执行中回读返回 status=running；不计入成功/失败分母（M_AI_OK/M_AI_FAIL
    # 只在终态计入，llm_health 只数 finished/failed 终态行）。放在工具构建/
    # MemoryAdapter 初始化（含向量索引构建，秒级）之前，尽早消除 404 窗口。
    runtime = build_runtime()
    pre_run = _register_run_lifecycle(
        session,
        run_id=run_id,
        principal=principal,
        customer_id=body.customer_id,
        runtime_mode=runtime.mode,
        started_at=now,
    )
    session.commit()

    # 准备段（工具/Skill/召回/上下文）任一步失败：受理行必须落 failed 终态，
    # 不留永久 running 行：受理即承诺生命周期可观测）。
    try:
        tools = build_tools(session, principal, body.customer_id)
        adapter = MemoryAdapter()
        # Skill 运行激活：启用且 allowed-tools 与运行工具目录有交集的 Skill 注入提示
        skills = active_skills_for_run([t.name for t in tools])
    except Exception as exc:  # noqa: BLE001 - 终态必须持久化后放行受控错误
        error_summary = f"agent_error:prepare:{type(exc).__name__}"[:240]
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=body.customer_id,
            runtime_mode=runtime.mode,
            tools=[],
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode="shadow",
            tool_trace=[],
            pre_run=pre_run,
        )
        _log_safe_exception("agent run %s prepare failed", run_id, exc)
        session.commit()
        raise DependencyError("agent runtime failed before completion; see run audit") from exc
    _mark_run_running(pre_run)
    session.commit()

    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="agent.run.start",
        target=run_id,
        reason=runtime.mode,
        context={"purpose": purpose, "skills": [s["name"] for s in skills]},
    )

    # run 前 recall + 重验，召回线索注入上下文（不替代权威）
    # （沿 关联 0012）：召回/
    # 重验属已受理后的准备阶段——实证：此段在 runtime try 之外，
    # 抛错时裸 500 且受理行永久停留 running（finished_at 为空）。与 build_tools
    # 准备异常同一终态收束：持久化 failed 终态、安全审计与 logger、语义化 503，
    # 不留永久非终态记录。
    try:
        recalled = _recall_and_recheck(
            session, adapter, principal=principal, customer_id=body.customer_id, query=body.query
        )
    except Exception as exc:  # noqa: BLE001 - 终态必须持久化后放行受控错误
        error_summary = f"agent_error:prepare:{type(exc).__name__}"[:240]
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=body.customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
            pre_run=pre_run,
        )
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="agent.run.finish",
            target=run_id,
            reason="failed",
            context=sanitize_audit_context({"phase": "recall_prepare"}, run_id=run_id, exc=exc),
        )
        _log_safe_exception("agent run %s recall prepare failed", run_id, exc)
        session.commit()
        raise DependencyError("agent runtime failed before completion; see run audit") from exc
    context = {"customer_id": body.customer_id, "purpose": purpose, "recall": recalled, "skills": skills}
    # run_id 进入运行时上下文——取消入口据此把取消投递到运行线程；
    # 整次时限也由此识别同一 run（回退链共用同一预算）。
    context["run_id"] = run_id
    # LLM 等待期间不得持有写事务——start 审计先提交，
    # 外部模型等待与工具读取期间无待写行；终态在运行结束后用短事务提交。
    session.commit()

    # runtime 执行兜底——同步入口未捕获异常沿 FastAPI 默认 500 裸抛
    # 且无 AIRun 终态（实证：普通发送 Internal Server Error 无运行
    # 记录）。任何 runtime 链异常都持久化 failed 终态并返回语义化 503，不裸 500。
    # 审计 context 不再写 str(exc)——持久审计/备份出口不得保存
    # 上游任意敏感异常文本（截短不是脱敏）；改为安全类别/异常类型/关联
    # run_id，原始异常文本只入服务端标准日志。
    # result_text 持久化同步入口同样适用——前端超时后可经
    # GET /api/agent/runs/{run_id} 冷路径回读同一 run 的完成结果。
    # api.agent 根 span（noop 默认零开销；local 模式
    # 捕获请求→Agent→工具父子关联，属性键白名单脱敏，不出域）。
    try:
        from app.services.tracing import get_tracer

        with get_tracer().span(
            "api.agent.run", attrs={"customer_id": body.customer_id, "run_id": run_id, "purpose": purpose}
        ):
            result = runtime.run(query=body.query, tools=tools, context=context)
    except Exception as exc:  # noqa: BLE001 - 终态必须持久化后放行受控错误
        error_summary = f"agent_error:run:{type(exc).__name__}"[:240]
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=body.customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
            pre_run=pre_run,
        )
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="agent.run.finish",
            target=run_id,
            reason="failed",
            context=sanitize_audit_context({"phase": "runtime"}, run_id=run_id, exc=exc),
        )
        # 标准 logger 同样不携带原始异常文本——logging.exception
        # 会自动附 str(exc) 与栈（实证），改走安全出口。
        _log_safe_exception("agent run %s failed", run_id, exc)
        session.commit()
        raise DependencyError("agent runtime failed before completion; see run audit") from exc
    tool_trace = list(result.get("tool_results") or [])

    # 真实状态：模型错误 → failed，不再统一 finished（关联）
    # 取消是独立终态（不冒充 provider 故障），超时按 failed 记。
    error_text = str(result.get("error") or "")
    if error_text == RUN_ERROR_CANCELLED:
        run_status = "cancelled"
    else:
        run_status = "failed" if error_text else "finished"

    # 最终答案忠实性收口（权威统计表 + 结束门禁重验），
    # 在终态持久化之前完成，保证持久文本与返回文本一致。
    answer_fidelity: dict | None = None
    if run_status == "finished":
        try:
            final_answer, answer_fidelity = _finalize_answer(
                session, principal, str(result.get("answer") or ""), tool_trace
            )
            result = {**result, "answer": final_answer}
        except Exception as exc:  # noqa: BLE001 - 收口失败不伪造成功答案
            answer_fidelity = {"error": type(exc).__name__}
            result = {**result, "answer": ""}
            run_status = "failed"
            error_text = f"agent_error:answer_finalize:{type(exc).__name__}"

    _finish_ai_run(
        session,
        run_id=run_id,
        principal=principal,
        customer_id=body.customer_id,
        runtime_mode=runtime.mode,
        tools=tools,
        started_at=now,
        status=run_status,
        error_summary=error_text,
        adapter_mode=adapter.mode,
        tool_trace=tool_trace,
        # 最小结果文本随终态持久——普通发送超时
        # （如 40 秒前端 Abort）后前端用 run_id 回读同一 run 的答案，
        # 不静默重跑、不丢结果
        result_text=str(result.get("answer") or "") if run_status == "finished" else "",
        pre_run=pre_run,
    )

    # 用户提问 → 记忆（含 state_version_ref，可失效；shadow；scope 含 purpose/recipient）
    if adapter.mode != "disabled" and not adapter.degraded:
        revision = capture_input_revision(session, body.customer_id)
        unit_id = adapter.remember(
            user=principal.actor_id,
            customer_id=body.customer_id,
            session_key=purpose,
            content=f"用户提问: {body.query}",
            tags=["agent_run"],
            purpose=purpose,
            recipient=principal.recipient,
            case_id=principal.case_id,
        )
        if unit_id:
            record_memory_ref(
                session,
                adapter=adapter,
                unit_id=unit_id,
                customer_id=body.customer_id,
                user=principal.actor_id,
                purpose=purpose,
                recipient=principal.recipient,
                now=now,
                state_version_ref=revision,
                session_key=purpose,
                case_id=principal.case_id,
            )
        # 画像 → 记忆（双向）
        _remember_profile_snapshot(session, adapter, principal=principal, customer_id=body.customer_id, now=now)

    session.flush()
    audit(
        session,
        at=datetime.now(UTC),
        actor=principal.actor_id,
        action="agent.run.finish",
        target=run_id,
        reason=run_status,
        context={"tool_calls": [t.get("tool") for t in tool_trace], "recalled": len(recalled)},
    )
    return {
        "run_id": run_id,
        "mode": runtime.mode,
        "purpose": purpose,
        "recall": recalled,
        "skills": [s["name"] for s in skills],
        **result,
        "memory": memory_status(adapter),
        "note": "SDK 同步结果 tool_results 恒空不代表未调用工具；工具轨迹见 tool_trace 与审计",
        "tool_trace": tool_trace,
        # 权威统计表与结束门禁重验的真实结果，供核对（不冒充额外能力）
        "answer_fidelity": answer_fidelity or {},
    }


def _agui_stream_response(
    session: Session,
    principal: PrincipalContext,
    *,
    run_id: str,
    thread_id: str,
    customer_id: str,
    query: str,
) -> StreamingResponse:
    """AG-UI SSE 出口：GET /api/agent/runs/{id}/stream 与
    POST /api/agent/run 共用同一执行链与门卫，wire 事件为 AG-UI 标准。
    """
    # 执行前拦截：SSE 与普通发送同等，范围外客户进 runtime 前拒绝
    _require_run_access(session, principal, customer_id)
    runtime = build_runtime()
    tools = build_tools(session, principal, customer_id)
    adapter = MemoryAdapter()
    now = datetime.now(UTC)
    purpose = principal.purpose  # SSE 已传 X-Purpose（get_principal 解析），两出口一致

    # 先落 start 审计：后续任何一步失败都有持久起点（4.3）。
    audit(
        session,
        at=now,
        actor=principal.actor_id,
        action="agent.run.start",
        target=run_id,
        reason=runtime.mode,
        context={"purpose": purpose, "stream": True},
    )
    session.commit()

    # 启动前阶段（记忆召回/Skill 组装）失败也必须形成准确、持久的 AIRun 终态
    # 不能 500 后无终态记录）。
    try:
        # 上下文构建收敛到
        # 共享入口——AG-UI 与 A2A 出口同源（purpose/Skills/记忆召回重验），
        # 出口只做协议适配，不另建裸 runtime 上下文路径。
        context, _ = build_run_context(
            session, principal, customer_id=customer_id, query=query, tools=tools, adapter=adapter
        )
    except Exception as exc:  # noqa: BLE001 - 终态必须持久化后放行原始异常语义
        error_summary = f"agent_error:pre_stream:{type(exc).__name__}"[:240]
        _finish_ai_run(
            session,
            run_id=run_id,
            principal=principal,
            customer_id=customer_id,
            runtime_mode=runtime.mode,
            tools=tools,
            started_at=now,
            status="failed",
            error_summary=error_summary,
            adapter_mode=adapter.mode,
            tool_trace=[],
        )
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="agent.run.finish",
            target=run_id,
            reason="failed",
            context=sanitize_audit_context({"stream": True, "phase": "pre_stream"}, run_id=run_id, exc=exc),
        )
        # pre_stream 同一安全 logger 出口（不附原始异常/栈）
        _log_safe_exception("agent stream %s pre_stream failed", run_id, exc)
        session.commit()
        raise

    # run_id 进入运行时上下文（流式取消由 _stream_tasks 管理，这里同步
    # 供整次时限识别同一 run）；上下文构建的读事务先提交，流式期间不持写事务。
    context["run_id"] = run_id
    session.commit()

    encoder = AgUiEventEncoder(thread_id=thread_id, run_id=run_id)

    async def gen():
        tool_events: list[dict] = []
        final_status = "finished"
        error_summary = ""
        server_error_detail: dict | str = ""
        # 答案文本持久化；失败/取消不留半截答案（result_text 仅 finished）。
        # 最终答复在**披露前**定稿——模型文本先缓冲，收口（权威统计表/
        # 结束门禁）完成后才作为唯一文本消息发出，避免"发过错数字再追加表"或
        # "新 messageId 没有 START"；等待期间仍实时发送工具生命周期事件。
        answer_parts: list[str] = []
        final_text = ""
        run_finished_data: dict = {}
        try:
            async for event in runtime.stream(query=query, tools=tools, context=context):
                if event.type == "tool_call":
                    tool_events.append({"tool": event.data.get("tool")})
                elif event.type == "tool_result":
                    tool_events.append(
                        {"tool": event.data.get("tool"), "has_result": True, "result": event.data.get("result")}
                    )
                elif event.type == "text_delta":
                    answer_parts.append(str(event.data.get("text", "")))
                    continue  # 定稿后再发，不提前披露
                elif event.type == "error":
                    final_status = "failed"
                    error_summary = str(event.data.get("message", ""))[:240]
                elif event.type == "run_finished":
                    run_finished_data = dict(event.data or {})
                    continue  # 文本定稿后再编码终态，保证 START/CONTENT/END 完整
                for wire_event in encoder.encode(event):
                    yield sse_line(wire_event)
            if final_status == "finished":
                original = "".join(answer_parts)
                try:
                    final_text, _fidelity = _finalize_answer(session, principal, original, tool_events)
                except Exception:  # noqa: BLE001 - 收口失败不伪造成功答案
                    final_status = "failed"
                    error_summary = "agent_error:answer_finalize"
                    final_text = ""
                    for wire_event in encoder.encode(RunEventData("error", {"message": error_summary})):
                        yield sse_line(wire_event)
                else:
                    # 未改写时保留模型原始增量边界（正常流式语义不变）；
                    # 改写后按定稿文本重新分片，wire 与持久回读完全一致。
                    chunks = answer_parts if final_text == original else list(_sse_text_chunks(final_text))
                    for chunk in chunks:
                        if not chunk:
                            continue
                        for wire_event in encoder.encode(RunEventData("text_delta", {"text": chunk})):
                            yield sse_line(wire_event)
            if not encoder.terminal:
                for wire_event in encoder.encode(RunEventData("run_finished", run_finished_data)):
                    yield sse_line(wire_event)
        except asyncio.CancelledError:
            final_status = "cancelled"
            # 取消确认后必须让浏览器链路收敛——在既有终态事件
            # RUN_FINISHED 的 metadata 里如实标注 cancelled（不发明新事件），
            # 前端据此结束等待并释放 busy；持久 AIRun 仍由 finally 落 cancelled。
            # 连接已断/重复取消时不再追加输出。
            if not encoder.terminal:
                try:
                    for wire_event in encoder.encode(RunEventData("run_finished", {"status": "cancelled"})):
                        yield sse_line(wire_event)
                except Exception:  # noqa: BLE001 - 取消中的连接可能已不可写
                    pass
            raise
        except Exception as exc:  # noqa: BLE001 - 流中未捕获异常必须记 failed 终态
            # （SSE-UNHANDLED-TERMINAL）：一般异常
            # 不得沿默认 finished 落库；向客户端补发 error + run_finished 事件，
            # 前端停止等待并展示安全原因。
            # 对外只保留
            # 安全错误类型，不透传 str(exc)——依赖异常可能含密钥/客户原文/内部
            # 路径；详细异常只入服务端审计（按策略脱敏保留排障能力）。
            # AG-UI 规范：RUN_ERROR 为终态事件，其后不再发事件。
            final_status = "failed"
            error_summary = f"agent_error:stream:{type(exc).__name__}"[:240]
            if not encoder.terminal:
                yield sse_line(
                    {
                        "type": "RUN_ERROR",
                        "message": error_summary,
                        "timestamp": int(datetime.now(UTC).timestamp() * 1000),
                    }
                )
            server_error_detail = _safe_exception_fields(exc, run_id=run_id)
        finally:
            # SSE 持久化同等 AIRun/Memory 审计：终态含 error/cancelled
            _finish_ai_run(
                session,
                run_id=run_id,
                principal=principal,
                customer_id=customer_id,
                runtime_mode=runtime.mode,
                tools=tools,
                started_at=now,
                status=final_status,
                error_summary=error_summary,
                adapter_mode=adapter.mode,
                tool_trace=tool_events,
                result_text=final_text if final_status == "finished" else "",
            )
            audit(
                session,
                at=datetime.now(UTC),
                actor=principal.actor_id,
                action="agent.run.finish",
                target=run_id,
                reason=final_status,
                context={
                    "stream": True,
                    "tool_calls": [t.get("tool") for t in tool_events],
                    # 服务端排障字段为安全结构（类别/类型/关联
                    # run_id），不保存原始异常文本
                    **({"server_error_detail": server_error_detail} if server_error_detail else {}),
                },
            )
            session.commit()
            _stream_tasks.pop(run_id, None)
            _stream_owners.pop(run_id, None)

    task = asyncio.current_task()
    if task is not None:
        _stream_tasks[run_id] = task
    # 归属登记（D-CANCEL-OWNER）：取消入口按启动者校验，非本人/无受托范围一律拒
    _stream_owners[run_id] = principal.actor_id
    return StreamingResponse(gen(), media_type="text/event-stream")


@router.get("/api/agent/runs/{run_id}")
def get_agent_run(
    run_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """普通运行终态回读（冷路径）。

    - 前端普通发送有硬超时（40 秒 Abort）——请求中止后响应体不可读，但
      后端运行继续并持久化终态（AIRun.finished + result_text）。本端点让
      前端凭预生成 run_id 轮询同一 run 的终态，超出 40 秒的正常运行
      结果可恢复交付，不静默重跑、不重复消耗模型资源。
    - 归属：仅运行所有者本人，或 lead（owner 在 owner_scope 内）/admin；
      审计角色无权读取他人运行结果（与 cancel/A2A GetTask 同口径）。

      归属通过后必须重验当前客户权限（run.customer_id 的 book/purpose/
      实时裁决）——"曾由我运行"不是永久读取许可。客户转出/范围变化后
      按统一 404 拒绝（不披露存在性），与 State/A2A GetTask 同口径；
      本人在册、合法 lead、admin 正向对照保持。
    - status="running"/"accepted"：运行仍在进行，前端继续轮询；终态
      finished/failed/cancelled 携带 result_text / error_summary（安全
      摘要，非原始异常）。
    - 运行尚未落库（授权拒绝等执行前拦截无 AIRun 记录）按 404 呈现。
    """
    run = session.execute(select(m.AIRun).where(m.AIRun.run_id == run_id).order_by(m.AIRun.id.desc())).scalars().first()
    if run is None:
        raise NotFoundError("agent run not found")
    roles = set(principal.roles)
    if run.actor != principal.actor_id and not (
        "admin" in roles or ("lead" in roles and run.actor in principal.owner_scope)
    ):
        # 非归属者读取他人运行：404 同口径，不泄露运行存在性
        raise NotFoundError("agent run not found")
    # 回读当次重验当前客户权限——只验"曾经由我运行"会让转出客户
    # 的旧快照/轨迹继续可读（实证）。与 A2A GetTask
    # `_require_task_access` 同构：归属 + 当前客户门卫双条件。失权按统一
    # 404 拒绝（不披露存在性），与 State/A2A 同口径；本人在册、合法 lead、
    # admin 正向对照保持。
    if run.customer_id:
        try:
            _require_run_access(session, principal, str(run.customer_id))
        except (ForbiddenError, UnprocessableEntityError):
            raise NotFoundError("agent run not found") from None
    return {
        "run_id": run.run_id,
        "status": run.status,
        "mode": run.model,
        "actor": run.actor,
        "customer_id": run.customer_id,
        "result_text": str(run.result_text or ""),
        "error_summary": run.error_summary,
        "error_category": run.error_category,
        "started_at": run.started_at.isoformat() if run.started_at else None,
        "finished_at": run.finished_at.isoformat() if run.finished_at else None,
        "duration_ms": run.duration_ms,
        "tool_trace": run.tool_trace or [],
        "note": "result_text 为该 run 的持久化结果；running/accepted 表示仍在执行，请稍后重试",
    }


@router.get("/api/agent/runs/{run_id}/stream")
async def stream_agent(
    run_id: str,
    customer_id: str,
    query: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
    x_purpose: str | None = Header(default=None, alias="X-Purpose"),
) -> StreamingResponse:
    """既有 SSE 出口（wire 已升级为 AG-UI 标准事件）。"""
    return _agui_stream_response(
        session, principal, run_id=run_id, thread_id=f"th-{run_id}", customer_id=customer_id, query=query
    )


@router.post("/api/agent/run")
async def agui_run(
    body: AgUiRunIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> StreamingResponse:
    """AG-UI 标准传输端点：POST RunAgentInput → SSE AG-UI 事件流。

    - 取最后一条 user 消息为本次查询；无 user 消息 422。
    - 客户主体必须经 `metadata.customer_id` 显式声明（缺省拒绝，不猜测）。
    - runId/threadId 未提供时由服务端生成；与 GET 出口同一门卫与审计链。
    """
    customer_id = str(body.metadata.get("customer_id") or "")
    if not customer_id:
        raise UnprocessableEntityError("agui run requires metadata.customer_id")
    user_messages = [m for m in body.messages if str(m.get("role", "")).lower() == "user"]
    if not user_messages:
        raise UnprocessableEntityError("agui run requires at least one user message")
    query = str(user_messages[-1].get("content") or "").strip()
    if not query:
        raise UnprocessableEntityError("agui run user message content is empty")
    run_id = body.runId or new_id("run")
    thread_id = body.threadId or f"th-{run_id}"
    return _agui_stream_response(
        session, principal, run_id=run_id, thread_id=thread_id, customer_id=customer_id, query=query
    )


@router.post("/api/agent/runs/{run_id}/cancel")
async def cancel_stream(
    run_id: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """取消入口：取消运行中的流式任务。

    归属校验：只允许任务所有者本人或其 owner_scope 覆盖该所有者的团队长/管理员取消；
    知道 run_id 不等于有权取消（评审探针：审计角色取消他人 Run 必须被拒）。
    """
    task = _stream_tasks.get(run_id)
    if task is None or task.done():
        # 同步/非流式运行（普通发送、A2A SendMessage）同样可被停下——
        # 运行时把取消回调登记在 run_control，这里只做归属校验后投递取消。
        from app.services import run_control

        if run_control.active(run_id):
            row = (
                session.execute(select(m.AIRun).where(m.AIRun.run_id == run_id).order_by(m.AIRun.id.desc()))
                .scalars()
                .first()
            )
            sync_owner = str(row.actor) if row is not None else ""
            roles = set(principal.roles)
            if not sync_owner:
                raise ForbiddenError("run owner unregistered: deny cancel by default")
            if sync_owner != principal.actor_id and not (
                "admin" in roles or ("lead" in roles and sync_owner in principal.owner_scope)
            ):
                raise ForbiddenError("cannot cancel another actor's run")
            delivered = run_control.request_cancel(run_id)
            audit(
                session,
                at=datetime.now(UTC),
                actor=principal.actor_id,
                action="agent.run.cancel_requested",
                target=run_id,
                reason="sync_run",
            )
            session.commit()
            return {"run_id": run_id, "cancelled": delivered, "channel": "sync"}
        return {"run_id": run_id, "cancelled": False, "note": "no active stream"}
    # 归属校验（D-CANCEL-OWNER）：只允许任务所有者本人，或 owner_scope 覆盖
    # 该所有者的团队长/管理员取消；审计角色无取消权，知道 run_id 不等于有权取消。
    owner = _stream_owners.get(run_id, "")
    roles = set(principal.roles)
    if not owner:
        # （D-CANCEL-OWNER）：任务存在但归属登记
        # 缺失时默认拒绝，不默认放行或按 admin 处理（缺上下文默认拒绝）。
        audit(
            session,
            at=datetime.now(UTC),
            actor=principal.actor_id,
            action="agent.run.cancel_denied",
            target=run_id,
            reason="run_owner_unregistered",
            context={"roles": sorted(roles)},
        )
        session.commit()
        raise ForbiddenError("run owner unregistered: deny cancel by default")
    if owner != principal.actor_id:
        authorized = "admin" in roles or ("lead" in roles and owner in principal.owner_scope)
        if not authorized:
            raise ForbiddenError("cannot cancel another actor's run")
    task.cancel()
    return {"run_id": run_id, "cancelled": True}


@router.get("/api/skills")
def list_skills(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    return skills_summary()


@router.get("/api/agent/tools")
def list_agent_tools(
    customer_id: str = "",
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """真实工具目录端点。

    返回当前身份经 build_tools 实际构建的工具清单（与真实运行同一出口，
    不另建硬编码目录）——前端工具目录动态同步真实可用能力，不再把已接入
    的圈选/漏斗/转介包工具标"规划/未接入"。

    - customer_id 缺省时取当前权限范围内第一位客户构建目录（目录内容
      不依赖具体客户，仅工具闭包绑定客户门卫）；
    - 每项含 name/description/参数 schema（含 default 声明）/read_only；
    - 范围内无客户（如纯审计角色）返回空目录 + 原因，不冒充有工具。
    """
    target = customer_id.strip()
    if not target:
        rows = session.execute(select(m.Subject).where(m.Subject.subject_type == "PERSON").limit(200)).scalars().all()
        for subj in rows:
            decision = check_customer_access(
                principal,
                customer_owner=subj.owner,
                customer_org=subj.org,
                view="customer_service",
                purpose=principal.purpose,
            )
            if decision.allow:
                target = subj.id
                break
    if not target:
        return {
            "items": [],
            "total": 0,
            "note": "当前权限范围内无客户主体，未构建工具目录。",
        }
    tools = build_tools(session, principal, target)
    return {
        "customer_id": target,
        "items": [
            {
                "name": t.name,
                "description": t.description,
                "parameters": t.parameters,
                "read_only": t.read_only,
            }
            for t in tools
        ],
        "total": len(tools),
        "note": "目录由 build_tools 按当前身份实时构建，与真实运行同一出口；"
        "available=true 表示当前身份可实际调用该工具。",
    }


@router.get("/api/memory/status")
def get_memory_status(session: Session = Depends(get_db), principal: PrincipalContext = Depends(get_principal)) -> dict:
    return memory_status(MemoryAdapter())


@router.get("/api/memory/recall")
def recall(
    customer_id: str,
    query: str,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    adapter = MemoryAdapter()
    items = _recall_and_recheck(session, adapter, principal=principal, customer_id=customer_id, query=query)
    return {
        "mode": adapter.mode,
        "degraded": adapter.degraded,
        "items": items,
        "note": "记忆可召回且已按当前 State 重验，不替代 Evidence/Claim/State",
    }


class MemoryQuoteIn(BaseModel):
    """Memory → 受控 Assertion 入口。"""

    customer_id: str
    text: str = Field(min_length=1, max_length=2000)
    speaker: str = "customer"  # assistant 陈述不写为客户事实
    unit_id: str = ""  # 来源记忆单元（可追溯）


@router.post("/api/memory/quote-to-assertion")
def memory_quote_to_assertion(
    body: MemoryQuoteIn,
    session: Session = Depends(get_db),
    principal: PrincipalContext = Depends(get_principal),
) -> dict:
    """客户原话经记忆入口 → 同一抽取/治理链生成画像（关闭条件）。

    - 记忆不替代 Evidence/Claim/State：文本走与 events 相同的 ingest→recompute 主链，
      严格校验、Reducer、审计与投影一致；本入口不绕过任何门卫。
    - speaker 保留：assistant/third_party 陈述不归客户本人。
    - unit_id 留痕：MemoryRef 记录来源记忆单元，可追溯。
    """
    from app.api.events import EventIn, create_event

    speaker = body.speaker if body.speaker in {"customer", "assistant", "third_party"} else "customer"
    if not body.unit_id:
        # （D-MEMORY-SOURCE-TIME）：记忆写回必须可溯源到真实单元，
        # 无来源单元的原话走 /api/events 接入，不经本入口发布。
        raise UnprocessableEntityError("memory quote requires a real memory unit (unit_id)")
    # 写回前核验来源单元真实存在于当前授权 scope（user/customer/purpose/recipient/case
    # 同维隔离）；不存在的 unit_id 不得发布。
    source_adapter = MemoryAdapter()
    unit = source_adapter.find_unit(
        user=principal.actor_id,
        customer_id=body.customer_id,
        session_key=principal.purpose,
        unit_id=body.unit_id,
        purpose=principal.purpose,
        recipient=principal.recipient,
        case_id=principal.case_id,
    )
    if unit is None:
        raise UnprocessableEntityError("memory unit not found in authorized scope")
    # ID 溯源只完成一半——
    # 必须把提交文本绑定到单元真实内容：原文完全一致或为单元内容的真实连续
    # 片段才可发布；换一段文本不能借合法 unit_id 背书（关闭条件：拒绝不相符
    # body，不静默替换内容）。speaker 从单元 tags 提取权威来源角色，标签声明
    # 的归属与 body 不一致时拒绝，不静默替换客户/助手归属。
    unit_content = str(getattr(unit, "content", "") or "")
    # 子串匹配只完成内容
    # 对应的一半——提交文本必须与单元内容句界对齐（完整引用或连续完整句
    # 组合）；裁掉否定词的子串（"我不需要教育金。"→"需要教育金"）语义
    # 反转，拒绝发布。合法肯定与明确撤回整句仍正确写回，重复引用幂等。
    if not unit_content:
        raise UnprocessableEntityError("memory quote text does not match source unit content")
    validate_full_sentence_quote(body.text, unit_content)
    unit_tags = [str(t) for t in (getattr(unit, "tags", None) or [])]
    tagged_speakers = [t.split(":", 1)[1] for t in unit_tags if t.startswith("speaker:")]
    if tagged_speakers and speaker not in tagged_speakers:
        raise UnprocessableEntityError("memory quote speaker conflicts with source unit attribution")
    # 发生时间取单元记录的原始时间（t_event/t_message/t_ingest），
    # 未知时间不得补 now 发布新需求。
    temporal = getattr(unit, "temporal", None)
    occurred_at = (
        getattr(temporal, "t_event", None)
        or getattr(temporal, "t_message", None)
        or getattr(temporal, "t_ingest", None)
    )
    if occurred_at is None:
        raise UnprocessableEntityError("memory unit has no adjudicable original time")
    # 幂等键：同单元重放幂等；发布载荷以来源单元全量内容为准
    source_key = f"mem:{body.unit_id}"
    now_utc = datetime.now(UTC)
    if body.unit_id:
        # 同单元重放幂等：occurred_at 取自单元原始时间，不参与内容比较；
        # 同文本+同 speaker → 返回既有事件；不同内容 → 冲突拒绝，不吞修改
        existing = session.execute(
            select(m.Event).where(
                m.Event.customer_id == body.customer_id,
                m.Event.source_namespace == "memory",
                m.Event.source_event_id == source_key,
            )
        ).scalar_one_or_none()
        if existing is not None:
            if existing.raw_text == unit_content and str((existing.payload or {}).get("speaker", "")) == speaker:
                session.flush()
                return {
                    "event_id": existing.id,
                    "accepted_source_id": existing.accepted_source_id,
                    "duplicate": True,
                    "recompute_status": existing.recompute_status,
                    "retry_safe": True,
                    "note": "记忆单元已入库：幂等返回既有事件，不重复抽取/投影",
                }

            raise ConflictError("memory unit already used with different content", retry_safe=False)
    # （S-MEMORY-SENTENCE-CONTEXT）：事件载荷以
    # 来源单元全量内容为准——引用句只用于句界校验与定位，截取早先完整句
    # 不能省略同一来源随后的明确纠正；纠正句进入同一断言链并按 sequence_no
    # 归约，归约层后写遮蔽先写。
    resp = create_event(
        EventIn(
            customer_id=body.customer_id,
            source_namespace="memory",
            source_event_id=source_key,
            event_type="conversation",
            raw_text=unit_content,
            payload={"speaker": speaker},
            # 原始时间来自来源单元记录（非 now）：窗口从真实事件时间起算
            occurred_at=occurred_at,
        ),
        session=session,
        principal=principal,
    )
    audit(
        session,
        at=now_utc,
        actor=principal.actor_id,
        action="memory.quote_to_assertion",
        target=body.customer_id,
        reason="memory_to_controlled_assertion",
        context={"unit_id": body.unit_id, "speaker": speaker, "event_id": resp.get("event_id", "")},
    )
    session.flush()
    return {
        **resp,
        "note": "记忆原话已进入同一抽取/治理主链；助手建议不写为客户事实",
    }
