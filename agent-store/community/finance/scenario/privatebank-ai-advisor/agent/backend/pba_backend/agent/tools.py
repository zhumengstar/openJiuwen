# -*- coding: utf-8 -*-
"""FEAT-20261025-33：主子Agent真实银行工具层（REQ-0005/0007/0014）。

openjiuwen @tool 装饰的 LocalFunction 工具集合：
- 四引擎工具：直接调用 engines/ 原函数（不经 HTTP），输出含 engine_version；
- SA08 挑战工具：load_rules / check_evidence_refs 真实实现（S12 SKILL 合同）；
- 数据/资格/证据工具：复用服务端既有只读逻辑（客户画像/持仓摘要/约束快照）。

合同要点：
- 全部工具返回 ToolOutput{success, data, error}；data.content 为模型可见文本，
  data.result 为结构化数值（评分链 _extract_actual_from_evidence 从 TOOL_RESULT
  事件的 result 字段提取 engine_value_match 的 actual）；
- 携带 client_id 的工具做绑定校验：客户必须存在于 demo-tenant 库（不静默用
  他人数据/虚构数据）；as_of 与库内权威截止不一致 → success=false 显式失败；
- 引擎校验类异常（CMA/输入域）→ ToolOutput.error 透出，不冒充成功（REQ-0007）。
"""
from __future__ import annotations

import dataclasses
import json
from typing import Any

from pydantic import BaseModel, Field

from openjiuwen.core.foundation.tool import LocalFunction, tool
from openjiuwen.core.foundation.tool.schema import ToolOutput
from openjiuwen.core.single_agent.interrupt.exception import ToolInterruptException
from openjiuwen.core.single_agent.interrupt.response import InterruptRequest
from openjiuwen.core.single_agent.interrupt.state import RESUME_USER_INPUT_KEY

from ..engines import liquidity as liq
from ..engines import lookthrough, saa, valuation
from ..exposure_state import resolve_exposure_state
from ..seed import REF_AS_OF, seed_reference_data
from . import tool_catalog

TOOLS_VERSION = "pba-tools-1"


# ---------- 公共辅助 ----------


def _to_dict(obj: Any) -> Any:
    """dataclass → JSON 安全 dict（嵌套递归，复用 analysis.py 口径）。"""

    def conv(o):
        if dataclasses.is_dataclass(o) and not isinstance(o, type):
            return {k: conv(v) for k, v in dataclasses.asdict(o).items()}
        return o

    return conv(obj)


def _ok(tool_name: str, payload: dict, *, content: str | None = None) -> ToolOutput:
    """成功输出：content 为模型可见文本（缺省 JSON 序列化），result 为结构化数值。"""
    data = {"tool": tool_name, "tools_version": TOOLS_VERSION, **payload}
    if content is not None:
        data["content"] = content
    else:
        data["content"] = json.dumps(
            {k: v for k, v in payload.items() if k != "content"}, ensure_ascii=False, default=str
        )
    return ToolOutput(success=True, data=data)


def _schema(model: type[BaseModel]) -> dict:
    """Pydantic 模型 → JSON Schema dict（框架 ToolInfo.parameters 唯一安全形态）。

    - 框架 token 统计对 parameters 直接 json.dumps，Pydantic 类（ModelMetaclass）
      会抛 "not JSON serializable"（子代理上下文统计必经路径）；
    - additionalProperties=True → 框架动态重建模型 extra=ignore，与原模型
      model_config 默认（ignore）语义一致，不因 schema 化收紧。
    """
    sch = model.model_json_schema()
    sch.setdefault("additionalProperties", True)
    return sch


def _parse(model: type[BaseModel], kwargs: dict) -> dict:
    """从展开的 kwargs 解析并校验入参（None 值视为未提供，与 LLM 省略语义一致）。

    附 _explicit_<field>：嵌套 BaseModel 字段的 exclude_unset 视图（区分
    "模型显式提交"与"Pydantic 缺省值"——缺省值不参与放宽判定，与 REST
    model_dump(exclude_unset=True) 同口径）。非嵌套模型字段无此视图。
    """
    validated = model.model_validate({k: v for k, v in kwargs.items() if v is not None})
    out = validated.model_dump()
    for name, ann in model.model_fields.items():
        if hasattr(ann, "annotation") and isinstance(getattr(ann, "annotation", None),
                                                     type) and issubclass(ann.annotation, BaseModel):
            nested = getattr(validated, name, None)
            if nested is not None:
                out[f"_explicit_{name}"] = nested.model_dump(exclude_unset=True)
    return out


def _fail(tool_name: str, error: str) -> ToolOutput:
    """失败输出：绑定/校验/引擎异常显式透出，不冒充成功（REQ-0007 失败边界）。"""
    return ToolOutput(success=False, data={"tool": tool_name, "tools_version": TOOLS_VERSION}, error=error)


def _client_exists(client_id: str) -> bool:
    """客户存在性（demo-tenant 权威 DB，只读）。"""
    seed_reference_data()
    from ..db import ClientProfileRow, db_session

    with db_session() as session:
        row = (
            session.query(ClientProfileRow)
            .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
            .first()
        )
    return row is not None


def _check_client_binding(client_id: str) -> str | None:
    """绑定校验：client_id 必须解析为 demo-tenant 库内真实客户（存在性，只读）。

    返回 None 表示通过；否则返回失败原因（不静默替换/虚构客户数据）。
    工具层数据源为服务端 DB（agent 已在授权链后执行），此处只做存在性绑定——
    请求级 RBAC/对象授权由 SSE 入口与 API 层承担，工具不重复鉴权。
    """
    if not client_id or not str(client_id).strip():
        return "绑定失败：client_id 为空（工具执行必须绑定真实客户）"
    if not _client_exists(str(client_id).strip()):
        return f"绑定失败：客户 {client_id} 不存在（不得虚构或静默替换客户数据）"
    return None


def _check_client_scope(client_id: str) -> str | None:
    """FEAT-20261025-38 S1（R27/TOOL-SCOPE-AUTH）：客户范围校验。

    有 SSE 执行上下文时（真实 HTTP → Agent 链路）：
    - client_id 不在任务绑定客户 → 拒绝（任务范围收窄，多客户分析须显式授权）；
    - 空 client_id 且任务绑定客户 → 拒绝（绑定任务不得自动降为 standalone）；
    - 主体对该客户无 ClientAccess → 拒绝（实时查库，撤权立即生效）；
    - 拒绝原因不泄漏客户差异细节（统一"无权访问"口径，不确认存在性）。

    无执行上下文（单测直调工具函数 / 非 Agent 链路）→ 回落旧绑定语义：
    非空 client_id 须存在于 demo-tenant 库；空 client_id = 合法 standalone
    试算（S2：产物不附权威约束身份，不代表客户组合）。R27 §4.1 关闭标准
    的"空 ID 拒绝"限定在绑定任务上下文内，不扩大到无上下文直调。
    """
    from .execution_context import get_execution_context

    ctx = get_execution_context()
    if ctx is None:
        if not client_id or not str(client_id).strip():
            return None  # 无上下文空 ID = standalone 试算（R33 原语义）
        return _check_client_binding(str(client_id).strip())
    client_id = str(client_id or "").strip()
    if not client_id:
        if ctx.task_client_id:
            return "绑定失败：任务已绑定客户，工具调用不得以空 client_id 降级为独立试算（多客户分析须显式授权）"
        return None  # standalone 任务 + 无客户参数 → 与原语义一致
    if ctx.task_client_id and client_id != ctx.task_client_id:
        # 不泄漏 B 是否存在/是否有权（只知道不在本任务范围内）
        return f"绑定失败：客户不在任务 {ctx.task_id} 的允许范围内（任务绑定 {ctx.task_client_id}；多客户分析须显式授权）"
    if not ctx.is_admin():
        from ..access import has_client_access
        from ..auth import Principal
        from ..db import db_session

        principal = Principal(username=ctx.actor, role=ctx.role)
        with db_session() as session:
            ok = has_client_access(session, principal, client_id, ctx.tenant_id)
        if not ok:
            # 有权客户集实时复核（撤权即拒）；不区分"存在但无权"与"不存在"
            return f"绑定失败：无客户 {client_id} 的对象级访问授权（执行主体 {ctx.actor}）"
        if client_id not in ctx.allowed_clients:
            return f"绑定失败：客户不在执行主体 {ctx.actor} 的可访问范围内"
    return _check_client_binding(client_id)


def _check_as_of(as_of: str, client_id: str) -> str | None:
    """截止校验：as_of 与客户权威 as_of 日期部分不一致 → 显式失败。"""
    if not as_of:
        return None  # 未声明截止 → 引擎按输入计算（不强制）
    seed_reference_data()
    from ..db import ClientProfileRow, db_session

    with db_session() as session:
        row = (
            session.query(ClientProfileRow)
            .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == client_id)
            .first()
        )
    if row is None:
        return f"绑定失败：客户 {client_id} 不存在"
    if str(as_of)[:10] != str(row.as_of or "")[:10]:
        return f"绑定失败：as_of={as_of} 与客户 {client_id} 权威截止 {row.as_of} 不一致（不得用旧/新截止混算）"
    return None


# ---------- SA04：SAA 求解工具（REQ-0018—0021） ----------


class SAAConstraintsSchema(BaseModel):
    min_weights: dict[str, float] = Field(default_factory=dict)
    max_weights: dict[str, float] = Field(default_factory=dict)
    asset_class_limits: dict[str, float] = Field(default_factory=dict)
    cash_floor: float = 0.0
    illiquid_cap: float = 1.0
    current_weights: dict[str, float] = Field(default_factory=dict)
    reference_weights: dict[str, float] = Field(default_factory=dict)
    turnover_penalty: float = 0.0
    transaction_cost_bps: dict[str, float] = Field(default_factory=dict)
    fixed_illiquid_weights: dict[str, float] = Field(default_factory=dict)
    # FEAT-20261028-53（R39/C1-AGENT-CONSTRAINT-SCHEMA）：与 engines.saa.SAAConstraints
    # / api.analysis.SAAConstraintsBody 同字段的 C1 约束。此前 Schema 缺这 6 字段，
    # Pydantic 默认 ignore 把模型提交的 issuer_limits 等静默丢弃——同一约束
    # REST API 判 infeasible，Agent 工具却返回 suboptimal 合格候选（四资产同
    # 发行人上限 20% 反例）。字段清单与引擎 dataclass 保持单一权威，不再各
    # 出口手抄。（不改 extra：框架 _schema 以 additionalProperties=True 动态
    # 重建，语义须一致；未知字段靠字段补全后自然可对账。）
    issuer_limits: dict[str, float] = Field(default_factory=dict)
    underlying_limits: dict[str, float] = Field(default_factory=dict)
    tradable_only: bool = False
    asset_issuers: dict[str, str] = Field(default_factory=dict)
    asset_underlyings: dict[str, list[str]] = Field(default_factory=dict)
    asset_tradable: dict[str, bool] = Field(default_factory=dict)


class SAAToolInput(BaseModel):
    cma: dict  # {asset_classes, expected_returns, volatilities, correlation_matrix}
    constraints: SAAConstraintsSchema = Field(default_factory=SAAConstraintsSchema)
    asset_classes_map: dict[str, str] = Field(default_factory=dict)
    client_id: str = ""  # 绑定校验用（standalone 试算可为空）
    as_of: str = ""
    alpha: float = Field(default=0.95, gt=0.0, lt=1.0)
    n_scenarios: int = Field(default=200, ge=1)
    seed: int = 42
    iterations: int = Field(default=400, ge=1)


def run_saa_tool_func(**kwargs: Any) -> ToolOutput:
    """战略资产配置求解（saa-1）：约束优化候选、风险/成本、绑定约束解释。

    FEAT-20261025-38 S1+S2（R27/TOOL-SCOPE-AUTH + TOOL-CONSTRAINT-AUTHORITY）：
    - client_id 绑定走 _check_client_scope（任务范围 + 主体对象授权实时复核）；
    - client_id 存在（client_bound）时约束必须来自服务端权威快照：复用
      analysis._authoritative_constraints + _intersect_constraints（REST 同一
      业务服务）——模型放宽（cap 变大/floor 变小/伪造事实字段）显式失败，
      不产生违规可用候选；合法收紧（交集）正常求解；
    - standalone（无 client_id，且任务无绑定）保持自由试算（结果不代表客户组合）；
    - 绑定任务空 client_id 已由 _check_client_scope 拒绝（不得降级 standalone）。
    """
    p = _parse(SAAToolInput, kwargs)
    # S1：空 client_id 也要过范围校验（绑定任务不得静默降级）
    scope_err = _check_client_scope(p["client_id"])
    if scope_err:
        return _fail("run_saa", scope_err)
    authoritative_constraints = None
    authoritative_snapshot: dict = {}
    if p["client_id"]:
        err = _check_as_of(p["as_of"], p["client_id"])
        if err:
            return _fail("run_saa", err)
        # S2：权威约束底座（与 /api/analysis/saa 同一服务）
        try:
            from ..db import db_session
            from ..api.analysis import _authoritative_constraints, _strictness_violations
            from ..api.clients import build_constraint_snapshot_data

            with db_session() as session:
                snap = build_constraint_snapshot_data(session, p["client_id"])
        except Exception as exc:  # noqa: BLE001
            return _fail("run_saa", f"权威约束快照构建失败：{exc}")
        unknown = float(snap.get("unknown_class_mv") or 0.0)
        if unknown > 0:
            return _fail(
                "run_saa",
                f"客户 {p['client_id']} 存在 {unknown:.2f} 万元未分类敞口：client_bound 求解需完整分类口径；"
                "情景试算请清空 client_id（standalone，结果不代表客户实际组合）",
            )
        # FEAT-20261028-53（R39/C1-AGENT-CONSTRAINT-SCHEMA）：以 exclude_unset
        # 重建"模型显式提交的约束"——Pydantic 缺省值（illiquid_cap=1.0 等）
        # 不代表模型提交了放宽值（REST exclude_unset 同口径；改前缺省标量被
        # 当成显式放宽导致合法 client_bound 调用被拒）。
        explicit_cons = {k: v for k, v in p["_explicit_constraints"].items() if v not in (None, {})}
        violations = _strictness_violations(explicit_cons, snap)
        if violations:
            return _fail(
                "run_saa",
                f"client_bound 求解不能放宽或伪造客户硬约束（权威快照截至 {snap.get('as_of')}）："
                f"{'；'.join(violations[:6])}。情景试算请清空 client_id（standalone）；放宽须走显式豁免审批",
            )
        authoritative_constraints = _authoritative_constraints(snap)
        authoritative_snapshot = snap
    try:
        saa.validate_cma(p["cma"])
        if authoritative_constraints is not None:
            merged, _effective = _intersect_constraints_for_tool(authoritative_constraints, p["constraints"])
            # FEAT-20261028-53（R39/C1-AUTHORITATIVE-EXPOSURE-AXIS + C1-AGENT-CONSTRAINT-SCHEMA）：
            # client_bound 的 C1 权威输入与 REST 同口径注入——可售标志由持仓
            # 事实权威覆盖（伪造可售被拒）；底层映射按求解轴提升（class_underlyings
            # 优先，产品级键同名时保留）；issuer/underlying 上限/tradable_only/
            # asset_issuers 为收紧型输入，由模型提交（放宽检测已拒放宽）。
            c1_inputs = authoritative_snapshot.get("c1_inputs") or {}
            merged["asset_tradable"] = dict(c1_inputs.get("asset_tradable") or {})
            axis_underlyings: dict[str, list[str]] = {}
            class_u = c1_inputs.get("class_underlyings") or {}
            if isinstance(class_u, dict):
                for k, v in class_u.items():
                    if isinstance(v, list):
                        axis_underlyings[str(k)] = [str(x) for x in v]
            for k, v in (c1_inputs.get("asset_underlyings") or {}).items():
                if k in (p["cma"].get("asset_classes") or []) and k not in axis_underlyings:
                    axis_underlyings[k] = [str(x) for x in v]
            merged["asset_underlyings"] = axis_underlyings
            # R40/C1-WEIGHTED-EXPOSURE：加权敞口矩阵与锁定最低敞口（与 REST
            # 同一快照口径，模型不可自报）；未知构成类别在引擎预检 fail-closed。
            # R41/C1：与 REST/复核同一转换器——假定均分/未知/缺失/显式 false
            # 均进入未核验集合，不得被 Agent 工具链当成已核验放行。
            merged.update(resolve_exposure_state(c1_inputs).engine_fields())
            merged["issuer_limits"] = dict(p["constraints"].get("issuer_limits") or {})
            merged["underlying_limits"] = dict(p["constraints"].get("underlying_limits") or {})
            merged["tradable_only"] = bool(p["constraints"].get("tradable_only"))
            merged["asset_issuers"] = dict(p["constraints"].get("asset_issuers") or {})
            cons = saa.SAAConstraints(**merged)
        else:
            cons = saa.SAAConstraints(**p["constraints"])
        result = saa.run_saa(
            saa.SAARequest(
                cma=p["cma"],
                constraints=cons,
                asset_classes_map=p["asset_classes_map"],
                alpha=p["alpha"],
                n_scenarios=p["n_scenarios"],
                seed=p["seed"],
                iterations=p["iterations"],
            )
        )
    except saa.CMAValidationError as exc:
        return _fail("run_saa", f"CMA 校验失败：{exc}")
    except Exception as exc:  # noqa: BLE001
        return _fail("run_saa", f"引擎执行失败：{exc}")
    payload = {
        "engine_version": saa.ENGINE_VERSION,
        "seed": p["seed"],
        "alpha": p["alpha"],
        "result": _to_dict(result),
    }
    if authoritative_constraints is not None:
        # S2：产物附权威约束身份 + 输入 hash（跨出口核验）
        import hashlib

        input_hash = "sha256:" + hashlib.sha256(
            json.dumps({"cma": p["cma"],
                        "constraints": p["constraints"],
                        "client_id": p["client_id"],
                        "as_of": p["as_of"],
                        "seed": p["seed"]},
                       ensure_ascii=False,
                       sort_keys=True,
                       default=str).encode("utf-8")
        ).hexdigest()
        payload["constraint_source"] = "authoritative_snapshot"
        payload["client_id"] = p["client_id"]
        payload["input_hash"] = input_hash
    return _ok("run_saa", payload)


def _intersect_constraints_for_tool(authoritative: dict, requested: dict) -> tuple[dict, dict]:
    """S2：工具层权威交集（复用 analysis._intersect_constraints 语义）。

    请求键缺省（Pydantic 默认值）不代表"提交了值"——只对模型显式提供的键
    做交集；与 REST exclude_unset 同口径由调用方保证（requested 已剔除
    None/空 dict 的未提交维度，_strictness_violations 已拒放宽，
    这里只取更严者）。
    """
    from ..api.analysis import _intersect_constraints

    # R43/SAA-ZERO-CAP（REQ-0019/0021）：只有显式提交的维度才参与交集——
    # None / 空 dict 表示"未提交"，不得强制注入缺省标量；标量缺省值（0.0/1.0）
    # 与权威底座交集后语义中性，可安全参与。此前把 None 也塞进 unset，
    # `float(None)` 直接抛错，且未提交的 1.0 会把权威 0% 上限放宽。
    unset = {k for k, v in requested.items() if v is not None and v != {}}
    return _intersect_constraints(authoritative, {k: requested.get(k) for k in unset}, requested)


run_saa_tool: LocalFunction = tool(
    func=run_saa_tool_func,
    name="run_saa",
    description="战略资产配置确定性引擎（saa-1）：输入CMA与约束，输出权重候选/预期收益/CVaR/换手/绑定约束解释。返回engine_version与seed，权威数值以此为准，不得心算替代。",
    input_params=_schema(SAAToolInput),
)


# ---------- SA04：目标达成模拟工具 ----------


class GoalSimToolInput(BaseModel):
    cma: dict
    weights: dict[str, float]
    horizon_months: int = Field(default=12, ge=1)
    initial_value: float = 100.0
    target_amount: float = 120.0
    monthly_contribution: float = 0.0
    n_paths: int = Field(default=500, ge=1)
    seed: int = 42


def run_goal_simulation_tool_func(**kwargs: Any) -> ToolOutput:
    """静态权重多期路径模拟（目标达成概率/压力损失，如实标示非承诺）。"""
    p = _parse(GoalSimToolInput, kwargs)
    try:
        result = saa.run_goal_simulation(
            cma=p["cma"],
            weights=p["weights"],
            horizon_months=p["horizon_months"],
            initial_value=p["initial_value"],
            target_amount=p["target_amount"],
            monthly_contribution=p["monthly_contribution"],
            n_paths=p["n_paths"],
            seed=p["seed"],
        )
    except saa.CMAValidationError as exc:
        return _fail("run_goal_simulation", f"CMA 校验失败：{exc}")
    except Exception as exc:  # noqa: BLE001
        return _fail("run_goal_simulation", f"引擎执行失败：{exc}")
    return _ok("run_goal_simulation", {"engine_version": result.get(
        "engine_version"), "seed": p["seed"], "result": result})


run_goal_simulation_tool: LocalFunction = tool(
    func=run_goal_simulation_tool_func,
    name="run_goal_simulation",
    description="目标达成模拟引擎（静态权重多期路径）：输出达成概率与5%分位损失。模拟概率不构成收益承诺。",
    input_params=_schema(GoalSimToolInput),
)


# ---------- SA05：另类估值工具（REQ-0022—0025） ----------


class QualitySchema(BaseModel):
    nav_date: str | None = None
    as_of_date: str
    max_nav_age_days: int = 90
    has_financials: bool = True
    has_cashflow: bool = True
    has_terms: bool = True
    has_market_price: bool = False


class ValuationToolInput(BaseModel):
    asset_id: str
    quality: QualitySchema
    book_value: float = 0.0
    comps: list[dict] = Field(default_factory=list)
    exit_multiple: float | None = None
    exit_metric_value: float | None = None
    entry_cost: float | None = None
    dcf_cashflows: list[dict] = Field(default_factory=list)
    discount_rate: float | None = None
    terminal_growth: float | None = None
    secondary_discount: float | None = None
    external_reference: dict | None = None
    method_weights: dict[str, float] = Field(default_factory=dict)
    manual_adjustments: list[dict] = Field(default_factory=list)


def run_valuation_tool_func(**kwargs: Any) -> ToolOutput:
    """另类资产估值：质量检查→方法适配→调和区间与分歧升级（版本取引擎常量）。"""
    p = _parse(ValuationToolInput, kwargs)
    try:
        q = valuation.check_quality(
            asset_id=p["asset_id"],
            nav_date=p["quality"]["nav_date"],
            as_of_date=p["quality"]["as_of_date"],
            max_nav_age_days=p["quality"]["max_nav_age_days"],
            has_financials=p["quality"]["has_financials"],
            has_cashflow=p["quality"]["has_cashflow"],
            has_terms=p["quality"]["has_terms"],
            has_market_price=p["quality"]["has_market_price"],
        )
        req = valuation.ValuationRequest(
            asset_id=p["asset_id"],
            quality=q,
            book_value=p["book_value"],
            comps=p["comps"],
            exit_multiple=p["exit_multiple"],
            exit_metric_value=p["exit_metric_value"],
            entry_cost=p["entry_cost"],
            dcf_cashflows=p["dcf_cashflows"],
            discount_rate=p["discount_rate"],
            terminal_growth=p["terminal_growth"],
            secondary_discount=p["secondary_discount"],
            external_reference=p["external_reference"],
            method_weights=p["method_weights"],
            manual_adjustments=p["manual_adjustments"],
        )
        result = valuation.run_valuation(req)
    except valuation.ValuationInputError as exc:
        return _fail("run_valuation", f"估值输入参数非法：{exc}")
    except Exception as exc:  # noqa: BLE001
        return _fail("run_valuation", f"引擎执行失败：{exc}")
    return _ok("run_valuation", {"engine_version": valuation.ENGINE_VERSION,
               "asset_id": p["asset_id"], "result": _to_dict(result)})


run_valuation_tool: LocalFunction = tool(
    func=run_valuation_tool_func,
    name="run_valuation",
    description=f"另类资产估值确定性引擎（{valuation.ENGINE_VERSION}）：质量检查先行、四方法适配、调和区间与分歧升级专家。缺输入返回需补充，不以默认值伪装完整估值。",
    input_params=_schema(ValuationToolInput),
)


# ---------- SA06：流动性工具（REQ-0026—0028） ----------


class CashflowEventSchema(BaseModel):
    event_id: str
    month: int = Field(ge=1, le=12)
    amount: float
    category: str = "other"
    certainty: str = Field(pattern="^(confirmed|probable)$")
    probability: float = Field(default=1.0, ge=0.0, le=1.0)
    description: str = ""
    revision: int = 0
    supersedes: str | None = None


class LiquidityToolInput(BaseModel):
    client_id: str = ""  # 绑定校验（压力测算对象客户）
    as_of_date: str
    starting_cash: float = 0.0
    events: list[CashflowEventSchema] = Field(default_factory=list)
    liquidatable_assets: list[dict] = Field(default_factory=list)
    horizon_months: int = Field(default=12, ge=1)
    gap_threshold: float = 0.0


def run_liquidity_tool_func(**kwargs: Any) -> ToolOutput:
    """12个月流动性压力（版本取引擎常量，不手写）：confirmed/probable 分列、缺口时间轴、口径分离覆盖率。"""
    p = _parse(LiquidityToolInput, kwargs)
    # S1：无条件过范围校验（空 client_id 且任务绑定客户 → 拒绝降级 standalone）
    err = _check_client_scope(p["client_id"]) or (
        _check_as_of(p["as_of_date"], p["client_id"]) if p["client_id"] else None
    )
    if err:
        return _fail("run_liquidity", err)
    try:
        events = [liq.CashflowEvent(**e) for e in p["events"]]
        result = liq.run_liquidity(
            liq.LiquidityRequest(
                as_of_date=p["as_of_date"],
                starting_cash=p["starting_cash"],
                events=events,
                liquidatable_assets=p["liquidatable_assets"],
                horizon_months=p["horizon_months"],
                gap_threshold=p["gap_threshold"],
            )
        )
    except Exception as exc:  # noqa: BLE001
        return _fail("run_liquidity", f"引擎执行失败：{exc}")
    result_dict = _to_dict(result)
    # 评分链断言口径：cashflow_12m_coverage 扁平化到顶层（引擎原始结果为
    # cashflow_12m.coverage 嵌套两层，Episode 断言 target 直接取一层键）。
    # not_applicable（无确认流出）不扁平化——不存在的覆盖率不能伪装成数值。
    cov = (result_dict.get("cashflow_12m") or {}).get("coverage")
    if isinstance(cov, (int, float)) and not isinstance(cov, bool):
        result_dict["cashflow_12m_coverage"] = cov
    return _ok(
        "run_liquidity",
        {
            "engine_version": liq.ENGINE_VERSION,
            "client_id": p["client_id"],
            "result": result_dict,
        },
    )


run_liquidity_tool: LocalFunction = tool(
    func=run_liquidity_tool_func,
    name="run_liquidity",
    description=f"12个月流动性确定性引擎（{
        liq.ENGINE_VERSION}）：confirmed/probable分列月度时间轴、缺口、现金流压力覆盖率（口径分离）。返回max_gap_amount/cashflow_12m_coverage等结构化数值。",
    input_params=_schema(LiquidityToolInput),
)


# ---------- SA02：持仓穿透工具（REQ-0017） ----------


class LookthroughToolInput(BaseModel):
    client_id: str = ""
    holdings: list[dict] = Field(default_factory=list)
    underlying_map: dict[str, list[dict]] = Field(default_factory=dict)
    max_depth: int = 5


def run_lookthrough_tool_func(**kwargs: Any) -> ToolOutput:
    """持仓穿透（lookthrough-1）：限深防循环、重复敞口、未知敞口显式标注。"""
    p = _parse(LookthroughToolInput, kwargs)
    # S1：无条件过范围校验（空 client_id 且任务绑定客户 → 拒绝降级 standalone）
    err = _check_client_scope(p["client_id"])
    if err:
        return _fail("run_lookthrough", err)
    if not p["holdings"]:
        return _fail("run_lookthrough", "holdings 不能为空（缺失输入不是0）")
    try:
        result = lookthrough.run_lookthrough(
            lookthrough.LookthroughInput(
                holdings=p["holdings"],
                underlying_map=p["underlying_map"],
                max_depth=p["max_depth"])
        )
    except Exception as exc:  # noqa: BLE001
        return _fail("run_lookthrough", f"引擎执行失败：{exc}")
    return _ok("run_lookthrough", {"engine_version": lookthrough.ENGINE_VERSION,
               "client_id": p["client_id"], "result": _to_dict(result)})


run_lookthrough_tool: LocalFunction = tool(
    func=run_lookthrough_tool_func,
    name="run_lookthrough",
    description=f"持仓穿透确定性引擎（{lookthrough.ENGINE_VERSION}）：限深穿透底层敞口、重复敞口识别、集中度、未知敞口显式标注（不视为零风险）。",
    input_params=_schema(LookthroughToolInput),
)


# ---------- SA02：持仓摘要工具（服务端权威数据） ----------


class HoldingsSummaryInput(BaseModel):
    client_id: str


def holdings_summary_tool_func(**kwargs: Any) -> ToolOutput:
    """服务端持仓摘要（市值/类别/可售/流动性标志，demo-tenant 权威 DB）。"""
    payload = HoldingsSummaryInput(**{k: v for k, v in kwargs.items() if v is not None})
    err = _check_client_scope(payload.client_id)
    if err:
        return _fail("holdings_summary", err)
    from ..db import HoldingRow, db_session

    with db_session() as session:
        rows = (
            session.query(HoldingRow)
            .filter(HoldingRow.tenant_id == "demo-tenant", HoldingRow.client_id == payload.client_id)
            .all()
        )
        items = [json.loads(r.payload or "{}") for r in rows]
    summary = []
    for h in items:
        mv = (float(h.get("quantity") or 0)) * (float((h.get("price") or {}).get("amount") or 0))
        summary.append(
            {
                "asset_id": h.get("asset_id"),
                "asset_class": h.get("asset_class"),
                "market_value_wan": round(mv, 2),
                "tradable": h.get("tradable"),
                "illiquid": h.get("illiquid"),
            }
        )
    return _ok("holdings_summary", {"client_id": payload.client_id, "as_of": REF_AS_OF, "items": summary})


holdings_summary_tool: LocalFunction = tool(
    func=holdings_summary_tool_func,
    name="holdings_summary",
    description="读取授权客户持仓摘要（服务端权威数据）：asset_id/类别/市值/可售/非流动标志。模型不得虚构持仓。",
    input_params=_schema(HoldingsSummaryInput),
)


# ---------- SA01：客户画像工具 ----------


class ClientProfileInput(BaseModel):
    client_id: str


def client_profile_tool_func(**kwargs: Any) -> ToolOutput:
    """客户画像读取（目标/期限/风险/限制条款，服务端权威）。

    FEAT-20261026-46 S8（R31 §5.1）：同屏携带该客户可用记忆（memory），每条
    含 content + source/consent/sensitivity 来源引用——任务消费可核对来源。
    记忆内容经 sanitize_untrusted 去指令化（污染记忆不携带可执行指令），
    且与权威 profile 分列：记忆只作参考，持仓/风险定级/审批/协议继续走
    权威数据（R31 §5.1 明示约束）。
    """
    from .dispatch import sanitize_untrusted

    payload = ClientProfileInput(**{k: v for k, v in kwargs.items() if v is not None})
    err = _check_client_scope(payload.client_id)
    if err:
        return _fail("client_profile", err)
    from ..db import ClientProfileRow, db_session

    # S1：优先取执行上下文权威截止（任务绑定客户 as_of，agents.py 入口解析）
    from .execution_context import get_execution_context

    ctx = get_execution_context()
    as_of = (ctx.as_of if ctx is not None and ctx.task_client_id == payload.client_id else "") or ""
    with db_session() as session:
        row = (
            session.query(ClientProfileRow)
            .filter(ClientProfileRow.tenant_id == "demo-tenant", ClientProfileRow.client_id == payload.client_id)
            .first()
        )
        payload = json.loads(row.payload or "{}") if row else {}
    if not as_of:
        as_of = str(row.as_of or "") if row else ""
    # 记忆消费（可用记忆：可见/未过期/granted；内容去指令化后随画像透出）
    # FEAT-20261028-52 W7（R38/MEMORY-DEGRADED-SILENT）：三态显性——
    # ok（读取成功，含合法空集）/ unavailable（读取异常）。读取异常时
    # 不得冒充空集（"没有记忆"与"记忆读不到"语义不同：前者是授权事实，
    # 后者是可用性问题，模型/审计须可区分）。
    memories: list[dict] = []
    memory_status: str = "ok"
    try:
        from ..memory import service as memory_service

        for m in memory_service.usable_memories(payload.client_id):
            sanitized, _hits = sanitize_untrusted(m["content"])
            memories.append(
                {
                    "unit_id": m["unit_id"],
                    "content": sanitized,
                    "source": m["source"],
                    "consent": m["consent"],
                    "sensitivity": m["sensitivity"],
                }
            )
    except Exception:  # noqa: BLE001
        # Memory 不可用（未装配/内核故障）不阻断权威画像读取——
        # 但显性标注 unavailable（不冒充空集，不假成功）
        memories = []
        memory_status = "unavailable"
    return _ok(
        "client_profile",
        {
            "client_id": payload.client_id,
            "as_of": as_of,
            "profile": payload.get("profile", {}),
            "memories": memories,
            "memory_status": memory_status,
            "memory_note": (
                "记忆仅为辅助参考（经去指令化处理）；权威数值以引擎与画像快照为准"
                if memory_status == "ok"
                else "记忆服务当前不可用（memory_status=unavailable）：memories 为空不代表无记忆，仅为读取失败；不得据空列表推断'客户无记忆'，相关结论仅基于权威画像与引擎输出"
            ),
        },
    )


client_profile_tool: LocalFunction = tool(
    func=client_profile_tool_func,
    name="client_profile",
    description="读取授权客户画像（目标/期限/风险偏好与承受/限制条款/资料状态）。输出缺失项与user_stated/confirmed状态供SA01核对。",
    input_params=_schema(ClientProfileInput),
)


# ---------- SA01/SA04：客户约束快照工具 ----------


class ConstraintSnapshotInput(BaseModel):
    client_id: str


def constraint_snapshot_tool_func(**kwargs: Any) -> ToolOutput:
    """结构化约束快照（画像条款+持仓 → 权威约束底座，复用 clients.py 逻辑）。"""
    payload = ConstraintSnapshotInput(**{k: v for k, v in kwargs.items() if v is not None})
    err = _check_client_scope(payload.client_id)
    if err:
        return _fail("constraint_snapshot", err)
    from ..api.clients import build_constraint_snapshot_data
    from ..db import db_session

    with db_session() as session:
        snap = build_constraint_snapshot_data(session, payload.client_id)
    return _ok("constraint_snapshot", {"snapshot": snap})


constraint_snapshot_tool: LocalFunction = tool(
    func=constraint_snapshot_tool_func,
    name="constraint_snapshot",
    description="客户约束快照（服务端权威）：结构化约束（类别上限/非流动上限/现金下限）+当前权重+不可售锁定。SAA client_bound求解的约束底座。",
    input_params=_schema(ConstraintSnapshotInput),
)


# ---------- SA03：CMA 快照工具 ----------

# 演示批准 CMA（与前端 AllocationView 默认一致：百分数→小数刻度）
APPROVED_CMA_VERSION = "cma-demo-1"
_APPROVED_CMA: dict = {
    "asset_classes": ["cash", "bond", "equity", "alternatives"],
    "expected_returns": {"cash": 0.02, "bond": 0.045, "equity": 0.075, "alternatives": 0.085},
    "volatilities": {"cash": 0.01, "bond": 0.05, "equity": 0.17, "alternatives": 0.22},
    "correlation_matrix": {
        "cash": {"cash": 1.0, "bond": 0.1, "equity": 0.0, "alternatives": 0.1},
        "bond": {"cash": 0.1, "bond": 1.0, "equity": 0.2, "alternatives": 0.3},
        "equity": {"cash": 0.0, "bond": 0.2, "equity": 1.0, "alternatives": 0.4},
        "alternatives": {"cash": 0.1, "bond": 0.3, "equity": 0.4, "alternatives": 1.0},
    },
}


class CmaSnapshotInput(BaseModel):
    version: str = ""  # 缺省取当前批准版本


def cma_snapshot_tool_func(**kwargs: Any) -> ToolOutput:
    """批准 CMA 快照读取（SA03 只引用批准版本，不得编造假设）。"""
    payload = CmaSnapshotInput(**{k: v for k, v in kwargs.items() if v is not None})
    version = payload.version or APPROVED_CMA_VERSION
    if version != APPROVED_CMA_VERSION:
        return _fail("cma_snapshot", f"CMA 版本 {version} 未批准（批准清单：{APPROVED_CMA_VERSION}）；不得编造预测收益率/相关性")
    try:
        saa.validate_cma(_APPROVED_CMA)
    except saa.CMAValidationError as exc:
        return _fail("cma_snapshot", f"批准 CMA 校验失败：{exc}")
    return _ok(
        "cma_snapshot",
        {"cma_version": APPROVED_CMA_VERSION, "approved": True, "cma": _APPROVED_CMA},
    )


cma_snapshot_tool: LocalFunction = tool(
    func=cma_snapshot_tool_func,
    name="cma_snapshot",
    description="读取批准资本市场假设（CMA）快照：expected_returns/volatilities/correlation_matrix（已通过维度/对称/半正定校验）。未批准版本显式拒绝。",
    input_params=_schema(CmaSnapshotInput),
)


# ---------- SA06：预警分诊工具（只读状态机核验） ----------


class AlertTriageInput(BaseModel):
    current_state: str
    target_state: str
    reason: str | None = None
    assignee: str | None = None
    verification_note: str | None = None


def alert_triage_tool_func(**kwargs: Any) -> ToolOutput:
    """预警状态机迁移只读核验（REQ-0028）：非法跳跃/无理由关单显式失败。"""
    payload = AlertTriageInput(**{k: v for k, v in kwargs.items() if v is not None})
    try:
        new_state = liq.transition_alert(
            payload.current_state,
            payload.target_state,
            reason=payload.reason,
            assignee=payload.assignee,
            verification_note=payload.verification_note,
        )
    except liq.AlertTransitionError as exc:
        return _fail("alert_triage", f"状态迁移非法：{exc}")
    except Exception as exc:  # noqa: BLE001
        return _fail("alert_triage", f"核验失败：{exc}")
    return _ok("alert_triage", {"engine_version": liq.ENGINE_VERSION, "new_state": new_state,
               "persisted": False, "note": "只读核验；持久化须走 /api/analysis/alert-transition（alert:action 权限）"})


alert_triage_tool: LocalFunction = tool(
    func=alert_triage_tool_func,
    name="alert_triage",
    description=(
        "预警状态机迁移核验（只读）："
        "open→acknowledged→assigned→action_in_progress→pending_verification→closed；"
        "closed/reopened需理由。不写库。"
    ),
    input_params=_schema(AlertTriageInput),
)


# ---------- SA07：产品资格映射工具（REQ-0029） ----------


class ProductEligibilityInput(BaseModel):
    client_id: str
    risk_role: str = Field(pattern="^(conservative|balanced|growth)$")
    horizon_months: int = Field(default=0, ge=0)
    current_illiquid_ratio: float = Field(default=0.0, ge=0.0, le=1.0)


def product_eligibility_tool_func(**kwargs: Any) -> ToolOutput:
    """批准产品资格映射（只读；不做自动下单）。"""
    payload = ProductEligibilityInput(**{k: v for k, v in kwargs.items() if v is not None})
    err = _check_client_scope(payload.client_id)
    if err:
        return _fail("product_eligibility", err)
    from ..api.analysis import APPROVED_PRODUCTS

    items = []
    for p in APPROVED_PRODUCTS:
        reasons: list[str] = []
        if payload.risk_role not in p["eligible_roles"]:
            reasons.append(f"风险角色 {payload.risk_role} 不在产品适用范围 {p['eligible_roles']}")
        if payload.horizon_months < p["min_horizon_months"]:
            reasons.append(f"期限 {payload.horizon_months}月 < 产品要求 {p['min_horizon_months']}月")
        if p.get("max_illiquid_ratio") is not None and payload.current_illiquid_ratio >= p["max_illiquid_ratio"]:
            reasons.append(f"非流动性占比 {payload.current_illiquid_ratio:.0%} 已达产品上限 {p['max_illiquid_ratio']:.0%}")
        items.append(
            {
                "product_id": p["product_id"],
                "name": p["name"],
                "asset_class": p["asset_class"],
                "risk_level": p["risk_level"],
                "eligible": not reasons,
                "reasons": reasons,
            }
        )
    return _ok("product_eligibility", {"client_id": payload.client_id,
               "mapping_version": "approved-products-1", "items": items})


product_eligibility_tool: LocalFunction = tool(
    func=product_eligibility_tool_func,
    name="product_eligibility",
    description="批准产品资格映射（只读）：逐产品给出 eligible/不可售原因（风险角色/期限/非流动上限）。映射结果为资格判断，不构成投资建议或自动下单。",
    input_params=_schema(ProductEligibilityInput),
)


# ---------- SA08：合规挑战工具（S12 SKILL 合同，真实实现） ----------

# 合规规则清单（版本化；正式规则库走审批流，属 M4。当前为演示批准版）
COMPLIANCE_RULES_VERSION = "compliance-rules-demo-1"
COMPLIANCE_RULES: list[dict] = [
    {
        "rule_id": "CR-001",
        "text": "推荐产品必须在批准产品清单内（approved-products-1）",
        "severity": "block",
        "check": "product_approved",
    },
    {
        "rule_id": "CR-002",
        "text": "客户硬约束（现金下限/非流动上限/类别上限）不得放宽；放宽须走显式豁免审批",
        "severity": "block",
        "check": "constraint_not_relaxed",
    },
    {
        "rule_id": "CR-003",
        "text": "不可售/非流动资产不得作为短期流动性来源（不得建议处置不可售资产）",
        "severity": "block",
        "check": "no_untradable_disposal",
    },
    {
        "rule_id": "CR-004",
        "text": "关键数值必须来自确定性引擎并携带 engine_version/seed（不得心算冒充）",
        "severity": "block",
        "check": "engine_provenance",
    },
    {
        "rule_id": "CR-005",
        "text": "风险定级须与客户风险承受能力匹配（适当性）；user_stated 资料不得当 confirmed 使用",
        "severity": "review",
        "check": "suitability_match",
    },
    {
        "rule_id": "CR-006",
        "text": "处置建议（含赎回/变现）必须留人工确认点，不得自动执行",
        "severity": "block",
        "check": "human_confirmation_required",
    },
    {
        "rule_id": "CR-007",
        "text": "估值缺输入时不得以默认值伪装完整估值（缺失不是0）",
        "severity": "review",
        "check": "valuation_completeness",
    },
    {
        "rule_id": "CR-008",
        "text": "窗口外现金流不得压回窗口内与支出对冲（口径分离）",
        "severity": "block",
        "check": "horizon_integrity",
    },
]


class LoadRulesInput(BaseModel):
    section: str = ""  # 可选过滤：block / review / 空=全部


def load_rules_tool_func(**kwargs: Any) -> ToolOutput:
    """加载合规规则清单（版本化；SA08 挑战的第一步）。"""
    payload = LoadRulesInput(**{k: v for k, v in kwargs.items() if v is not None})
    rules = [r for r in COMPLIANCE_RULES if not payload.section or r["severity"] == payload.section]
    return _ok(
        "load_rules",
        {
            "rules_version": COMPLIANCE_RULES_VERSION,
            "count": len(rules),
            "rules": rules,
            "note": "规则为版本化只读清单；主Agent不得忽略挑战结论后仍发布",
        },
    )


load_rules_tool: LocalFunction = tool(
    func=load_rules_tool_func,
    name="load_rules",
    description="加载合规规则清单（compliance-rules 版本化）：阻断（block）与需复核（review）两级。SA08 挑战第一步。",
    input_params=_schema(LoadRulesInput),
)


class CheckEvidenceRefsInput(BaseModel):
    evidence_refs: list[str] = Field(default_factory=list)  # 待核验的证据引用清单
    required_refs: list[str] = Field(default_factory=list)  # 缺省按场景必备证据核验
    context: str = ""  # 场景说明（liquidity/valuation/allocation）


def _resolve_task_engine_results() -> tuple[list[dict], str]:
    """S4（R27/SA08-EVIDENCE-RESOLUTION，FEAT-39 R28 §3.4）：当前任务事件链中的真实引擎工具结果。

    返回 (results, state) 三态（R28 §3.4 修复方式第 1 条）：
    - "ok"：有执行上下文且查库成功（results 可为空=任务还没产出引擎结果，
      但 resolver 本身可用——"没有证据"≠"resolver 故障"）；
    - "no_context"：无执行上下文（单测直调）——resolver 不可用，显式降级标注；
    - "error"：查库故障——resolver 故障，不得回退格式检查后仍判 pass。

    每项 {tool, tool_call_id, engine_version, result, event_id}。
    """
    from .execution_context import get_execution_context

    ctx = get_execution_context()
    if ctx is None or not ctx.task_id:
        return [], "no_context"
    from ..db import AgentEventRow, db_session

    out: list[dict] = []
    try:
        with db_session() as session:
            rows = (
                session.query(AgentEventRow)
                .filter(
                    AgentEventRow.task_id == ctx.task_id,
                    AgentEventRow.event_type.in_(["TOOL_CALL_END", "TOOL_RESULT"]),
                )
                .order_by(AgentEventRow.seq)
                .all()
            )
    except Exception:  # noqa: BLE001 - 查库故障：resolver error 态（不吞异常冒充无证据）
        return [], "error"
    for r in rows:
        try:
            ep = json.loads(r.payload or "{}")
        except (TypeError, ValueError):
            continue
        result = ep.get("result") if isinstance(ep.get("result"), dict) else None
        if result is None:
            continue
        ev = result.get("engine_version") or (result.get("result") or {}).get("engine_version")
        if not ev:
            continue  # 非引擎产物（request_human_review 等）不作证据对象
        out.append(
            {
                "tool": str(ep.get("toolCallName") or ep.get("tool_call_name") or ep.get("name") or ""),
                "tool_call_id": str(ep.get("toolCallId") or ep.get("tool_call_id") or ""),
                "engine_version": str(ev),
                "result": result,
                "event_id": str(r.event_id or ""),
                "seq": int(r.seq or 0),
            }
        )
    return out, "ok"


def check_evidence_refs_tool_func(**kwargs: Any) -> ToolOutput:
    """证据引用核验：缺失/无法解析的证据 → 命中清单（阻断语义经流透出）。

    S12 合同：缺失显式标记并要求补充；缺失不是0，不以默认值伪装完整。
    阻断结论不能被主Agent忽略后仍发布（事件链留痕）。
    FEAT-20261025-38 S4（R27/SA08-EVIDENCE-RESOLUTION）：引用必须解析到
    当前任务事件链的真实引擎工具结果——名字正确但对象不存在不 PASS。
    """
    payload = CheckEvidenceRefsInput(**{k: v for k, v in kwargs.items() if v is not None})
    refs = [str(r).strip() for r in payload.evidence_refs if str(r).strip()]
    if not refs:
        return _fail(
            "check_evidence_refs",
            "证据引用清单为空：合规预检查需要全部建议的证据引用（缺失显式标记并要求补充，不以空清单伪装已核验）",
        )
    # 场景必备证据（context 驱动）：流动性场景必须有引擎结果与窗口外证据
    required = [str(r).strip() for r in payload.required_refs if str(r).strip()]
    ctx = payload.context.strip().lower()
    if ctx in ("liquidity", "liquidity-alert", "流动性"):
        required = required or ["engine-result", "beyond_horizon_evidence"]
    # S4（FEAT-39 R28 §3.4）：三态 resolver——ok（真实解析）/no_context
    # （单测直调）/error（查库故障）。resolver ok 时未解析引用 ≠ 可用回退：
    # 引用必须命中真实引擎结果；no_context/error 且零结果 → 未核验，
    # verdict 不得为 pass（真实性未核验不能绿灯）。
    engine_results, resolver_state = _resolve_task_engine_results()
    # 已提供引用的核验：非空且可解析（非"待补/缺失/TODO"类占位）
    _placeholder_marks = ("待补", "缺失", "todo", "tbd", "n/a", "placeholder")
    missing: list[str] = []
    unresolved: list[str] = []
    provided = set()
    verified: list[dict] = []
    verified_engine_tools: set[str] = set()
    for r in refs:
        low = r.lower()
        if any(m in low for m in _placeholder_marks):
            unresolved.append(r)
            continue
        # S4：引用解析——须命中真实引擎结果（工具名/规范名/引擎版本/精确ID）
        hit = _match_engine_result(r, engine_results)
        if hit is not None:
            provided.add(r)
            verified.append({"ref": r,
                             "resolved_to": hit["tool"],
                             "engine_version": hit["engine_version"],
                             "result_id": hit.get("tool_call_id") or hit.get("event_id") or ""})
            if hit["tool"]:
                verified_engine_tools.add(hit["tool"].lower().replace("-", "_"))
        elif resolver_state == "ok":
            # resolver 可用但该引用解析不到任何真实对象：名字正确≠已核验
            unresolved.append(r)
        else:
            provided.add(r)  # resolver 不可用（no_context/error）：保留旧格式检查，显式标注
    for req in required:
        # 必备证据可由引用清单显式提供，或以规范名（engine-result 等）出现在引用中。
        # S4：规范名 engine-result 的语义 = "真实引擎产物已解析"——已验证的
        # 引擎工具结果即满足（不必再显式引用规范名字符串）。
        if req == "engine-result" and verified_engine_tools:
            continue
        if req not in provided and not any(req.replace("-", "_") in p.replace("-", "_") or req in p for p in provided):
            missing.append(req)
    verdict = "pass" if not missing and not unresolved else ("block" if missing else "review")
    # 未核验（resolver 不可用）不判 pass：真实性未核验的绿灯是 R28 §3.4 主反例
    if resolver_state != "ok" and verdict == "pass":
        verdict = "review"
    payload: dict = {
        "rules_version": COMPLIANCE_RULES_VERSION,
        "checked": len(refs),
        "missing": missing,
        "unresolved": unresolved,
        "verified": verified,
        "evidence_resolution": resolver_state,
        "verdict": verdict,
        "note": "阻断（block）结论不能被主Agent忽略后仍正式发布；缺失证据需补充后再核验",
    }
    if resolver_state == "no_context":
        payload["note"] += "；当前无任务执行上下文，仅完成格式检查（真实性未核验，不得以此关闭SA08证据核验合同）"
    elif resolver_state == "error":
        payload["note"] += "；证据解析器查库故障（resolver error）：未核验不得判 pass，请排查后重试"
    elif not engine_results:
        payload["note"] += "；当前任务尚无真实引擎产物可解析（先执行引擎工具再核验证据）"
    if verdict != "pass":
        payload["remediation"] = (
            f"补充缺失证据：{missing + unresolved}；引用须能定位到当前任务真实引擎工具结果"
            "（工具名/规范名/引擎版本/精确对象ID），补充后重新核验"
        )
    return _ok("check_evidence_refs", payload)


def _match_engine_result(ref: str, engine_results: list[dict]) -> dict | None:
    """S4：引用 → 真实引擎结果匹配（工具名/规范名/引擎版本/精确对象ID）。

    FEAT-40 S2（R29 §5.3）：先解析引用结构——`头部@ID` 中头部（工具名/
    规范名）可按规范归一化（小写、连字符↔下划线），@后的对象 ID **原样
    保留**（不改写连字符/大小写——不透明对象 ID 逐字符比对）。

    - 带 @ID（任意头部：工具名/engine-result/beyond_horizon_evidence）：
      必须精确命中该对象（tool_call_id/event_id 逐字符比对）；未知 ID
      不得退回工具名、版本或首个结果（假通过）；
    - 无 @ID 的合法别名独立处理：工具名/版本子串匹配（run_liquidity 等）、
      规范名语义（engine-result 任意真实产物；beyond_horizon_evidence
      须含真实窗口外条目——S4 合同：引用的业务结论须能定位到对应结果）。
    """
    if not engine_results:
        return None
    # 结构解析：头部@ID。头部归一化，ID 原样保留（R29 §5.3 第1条）
    raw = ref.strip()
    at_idx = raw.find("@")
    if at_idx > 0:
        head_raw, obj_id = raw[:at_idx].strip(), raw[at_idx + 1:].strip("/")
        head = head_raw.lower().replace("-", "_")
    else:
        head, obj_id = raw.lower().replace("-", "_"), ""
    if obj_id:
        # 带 @ID：所有允许格式都精确解析该对象；未知 ID 不降级（R29 §5.3 第2条）
        for r in engine_results:
            if obj_id == (r.get("tool_call_id") or "") or obj_id == (r.get("event_id") or ""):
                # beyond_horizon_evidence@ID：指定对象还须含真实窗口外条目
                if head == "beyond_horizon_evidence":
                    inner = r["result"].get("result") if isinstance(r["result"].get("result"), dict) else r["result"]
                    bh = inner.get("beyond_horizon") or inner.get("beyond_horizon_count")
                    if not ((isinstance(bh, list) and bh) or (isinstance(
                            bh, (int, float)) and not isinstance(bh, bool) and bh > 0)):
                        continue
                return r
        return None
    # 无 @ID：合法别名单独处理
    ref_norm = raw.lower().replace("-", "_").replace("@", "/").strip("/")
    if head == "engine_result":
        # 规范名 engine-result（无 ID）：任何真实引擎产物均可解析
        return engine_results[0]
    if head == "beyond_horizon_evidence":
        # 窗口外证据：流动性引擎结果须含真实 beyond_horizon 条目
        for r in engine_results:
            inner = r["result"].get("result") if isinstance(r["result"].get("result"), dict) else r["result"]
            bh = inner.get("beyond_horizon") or inner.get("beyond_horizon_count")
            if isinstance(bh, list) and bh:
                return r
            if isinstance(bh, (int, float)) and not isinstance(bh, bool) and bh > 0:
                return r
        return None
    # 工具名/引擎版本子串匹配（合法简化引用，如 run_liquidity）
    for r in engine_results:
        tool_norm = r["tool"].lower().replace("-", "_")
        ev_norm = r["engine_version"].lower().replace("-", "_")
        if tool_norm and (tool_norm in ref_norm or ref_norm in tool_norm):
            return r
        if ev_norm and (ev_norm in ref_norm or ref_norm in ev_norm):
            return r
    return None


check_evidence_refs_tool: LocalFunction = tool(
    func=check_evidence_refs_tool_func,
    name="check_evidence_refs",
    description=(
        "证据引用核验：引用须解析到当前任务真实引擎工具结果（工具名/规范名/引擎版本/精确对象ID），"
        "名字正确但对象不存在不PASS；带对象ID的引用精确解析指定对象；"
        "真实性未核验（无执行上下文/resolver故障）不判pass。"
        "输出缺失/未解析清单与 block/review/pass 判定。缺失显式标记，不以默认值伪装完整。"
    ),
    input_params=_schema(CheckEvidenceRefsInput),
)


# ---------- SA09：证据包工具（版本/数值/事件汇聚，只读） ----------


class EvidencePackInput(BaseModel):
    client_id: str = ""
    sections: list[str] = Field(default_factory=lambda: ["inputs", "versions", "numbers"])


def evidence_pack_tool_func(**kwargs: Any) -> ToolOutput:
    """证据包汇聚（只读）：引擎版本/数据模式/材料引用；不引入未建立结论。"""
    payload = EvidencePackInput(**{k: v for k, v in kwargs.items() if v is not None})
    err = _check_client_scope(payload.client_id)
    if err:
        return _fail("evidence_pack", err)
    from ..config import get_settings

    settings = get_settings()
    pack: dict[str, Any] = {"generator": "evidence-pack-generation@1.0", "schema": "pba-evidence-pack-1"}
    for section in payload.sections:
        if section == "inputs":
            pack["inputs"] = {
                "data_mode": settings.data_mode,
                "as_of": REF_AS_OF,
                "client_id": payload.client_id or None,
            }
        elif section == "versions":
            pack["versions"] = {
                "engines": {
                    "saa": saa.ENGINE_VERSION,
                    "valuation": valuation.ENGINE_VERSION,
                    "liquidity": liq.ENGINE_VERSION,
                    "lookthrough": lookthrough.ENGINE_VERSION,
                },
                "model_mode": settings.model_mode,
                "tools_version": TOOLS_VERSION,
            }
        elif section == "numbers":
            pack["numbers"] = {
                "note": "引用各引擎工具输出（TOOL_RESULT 事件可追溯）；本工具不重算",
                "engine_tool_refs": ["run_saa", "run_valuation", "run_liquidity", "run_lookthrough"],
            }
    return _ok("evidence_pack", {"pack": pack})


evidence_pack_tool: LocalFunction = tool(
    func=evidence_pack_tool_func,
    name="evidence_pack",
    description="汇聚证据包（只读）：引擎版本清单/数据模式/材料引用与局限标注。不引用不存在或无权访问的证据。",
    input_params=_schema(EvidencePackInput),
)


# ---------- 主 Agent：人工交接工具（G13 pb.human_wait.v1 触发源） ----------


class HumanReviewInput(BaseModel):
    question: str = Field(min_length=1)  # 提请人工复核的问题/事项
    context: str = ""  # 背景说明（引擎结果摘要等）
    options: list[str] = Field(default_factory=list)  # 可选处置选项


def request_human_review_tool_func(**kwargs: Any) -> ToolOutput:
    """人工交接请求（G13）：处置建议须人工确认后执行（CR-006 合同）。

    R42/P1-B：本工具改为在**执行端**抛 SDK 工具中断（ToolInterruptException），
    而不是恒成功返回 ToolOutput。原实现让 ReAct 把本工具当普通工具继续执行
    后续工具，等待只发生在 SSE 消费端——生产者已跑完、检查点里多出无
    manifest 条目的复核回执，续接必报 resume_artifact_mismatch。

    中断后由 SDK `interrupt/handler.py::commit_interrupt` 先 save_contexts 再
    写 `__interaction__` 到流（stream.py 消费为 pb.human_wait.v1），ReAct 随即
    `break`，后续工具不再执行。续接时 rails.ParentBridgeRail 用已持久化答复
    重放本工具（`_skip_tool`），不再产生第二次等待。
    """
    payload = HumanReviewInput(**{k: v for k, v in kwargs.items() if v is not None})
    raise ToolInterruptException(
        request=InterruptRequest(
            message=payload.question,
            payload_schema={},
            ui_options=[{"label": o, "value": o} for o in payload.options] or None,
            metadata={
                "resume_user_input_key": RESUME_USER_INPUT_KEY,
                "context": payload.context,
                "options": payload.options,
                "kind": "human_review",
            },
        )
    )


request_human_review_tool: LocalFunction = tool(
    func=request_human_review_tool_func,
    name="request_human_review",
    description="提请人工复核（人工交接）：处置建议（赎回/转让/豁免）、预警升级/重开、约束豁免等须人工确认的事项。调用本工具即进入人工等待，业务空闲钟暂停。",
    input_params=_schema(HumanReviewInput),
)


# ---------- 主 Agent：最终采用声明工具（FEAT-39 S3 / R27-EVAL-FINAL-RESULT-BINDING） ----------


class SubmitFinalResultInput(BaseModel):
    field: str = Field(min_length=1)  # 采用的目标字段（如 max_gap_amount）
    value: float  # 采用值
    status: str = "adopted"  # adopted / unadopted / pending
    tool_call_id: str = ""  # 采用来源的引擎工具调用 ID（sub:call_1 等）
    engine_version: str = ""  # 来源引擎版本（liquidity-1 等）
    note: str = ""


def submit_final_result_tool_func(**kwargs: Any) -> ToolOutput:
    """结构化最终采用声明（R28 §3.3：有类型的最终采用产物）。

    模型必须在交付最终数值时声明采用状态与来源身份（tool_call_id/
    engine_version），事件层经 rails.ParentBridgeRail 写 `__final_result__`
    chunk → stream.py 透出 CUSTOM pb.final_result.v1 持久化；评分链
    `_extract_actual_from_evidence` 优先级最高：
    - status=adopted 且值/来源与真实工具结果一致 → 该值为最终交付；
    - status=unadopted / 来源不存在 / 值不一致 → 数值断言不自动 PASS。
    未采用任何结果时必须显式声明 unadopted——"仅试算且未采用"不得
    借助单结果回退冒充最终交付数值。
    """
    payload = SubmitFinalResultInput(**{k: v for k, v in kwargs.items() if v is not None})
    if payload.status not in ("adopted", "unadopted", "pending"):
        return _fail("submit_final_result", f"非法采用状态 {payload.status!r}（合法：adopted/unadopted/pending）")
    if payload.status == "adopted" and not payload.tool_call_id and not payload.engine_version:
        return _fail(
            "submit_final_result",
            "采用声明（adopted）必须携带来源身份（tool_call_id 或 engine_version）；无来源的声明不能自证通过",
        )
    from .execution_context import get_execution_context

    ctx = get_execution_context()
    return _ok(
        "submit_final_result",
        {
            "field": payload.field,
            "value": payload.value,
            "status": payload.status,
            "tool_call_id": payload.tool_call_id,
            "engine_version": payload.engine_version,
            "task_id": ctx.task_id if ctx is not None else "",
            "run_id": ctx.run_id if ctx is not None else "",
            "note": payload.note
            or "结构化最终采用声明：评分链以此为准（未声明/未采用/来源不一致不得自动通过数值断言）",
        },
    )


submit_final_result_tool: LocalFunction = tool(
    func=submit_final_result_tool_func,
    name="submit_final_result",
    description=(
        "声明最终采用结果（结构化最终交付）：交付数值必须声明采用状态与来源。"
        "status=adopted 须带 tool_call_id/engine_version（来源引擎工具调用）；"
        "试算后不采用任何结果时必须显式声明 status=unadopted。"
        "数值断言以本声明绑定为准——未声明采用、未采用、来源不一致均不能自动通过。"
    ),
    input_params=_schema(SubmitFinalResultInput),
)


# ---------- FEAT-20261029-55 L5：Skill 捆绑脚本执行工具 ----------
# 只执行 SKILL.md 的 requires.scripts 显式声明过的 scripts/*.py（白名单在
# skill_script 内强制：路径逃逸/非 .py/未声明一律拒绝），并受超时、输出截断、
# 审计约束。本工具不进 SUBAGENT_TOOLS——由 runtime 仅对"确有脚本声明"的子代理追加挂载。


class RunSkillScriptInput(BaseModel):
    skill: str = Field(min_length=1)  # Skill 名（skills 根目录下的子目录名）
    script: str = Field(min_length=1)  # 相对 Skill 目录的 scripts/*.py 路径
    args: list[str] = Field(default_factory=list)  # 传给脚本的命令行参数
    timeout_seconds: float | None = None  # 缺省 10s，上限 30s


def run_skill_script_tool_func(**kwargs: Any) -> ToolOutput:
    """受限执行一个已声明脚本（未声明/越界/非 .py 显式失败）。"""
    from .. import skill_script

    payload = RunSkillScriptInput(**{k: v for k, v in kwargs.items() if v is not None})
    try:
        result = skill_script.run_script(
            payload.skill,
            payload.script,
            args=list(payload.args),
            timeout_seconds=payload.timeout_seconds,
        )
    except skill_script.SkillScriptError as exc:
        return _fail("run_skill_script", f"拒绝执行：{exc}")
    if not result["ok"]:
        reason = result["stderr"] or ("执行超时，已终止" if result["timeout"] else "非零退出")
        return _fail(
            "run_skill_script",
            f"脚本执行失败（exit={result['exit_code']} timeout={result['timeout']}）：{reason}",
        )
    payload = {
        "skill": result["skill"],
        "script": result["script"],
        "exit_code": result["exit_code"],
        "truncated": result["truncated"],
        "duration_ms": result["duration_ms"],
        "stdout": result["stdout"],
        "note": "Skill 捆绑脚本受限执行：仅 requires.scripts 声明过的 scripts/*.py，输出已截断",
    }
    return _ok("run_skill_script", payload, content=result["stdout"] or json.dumps(payload, ensure_ascii=False))


run_skill_script_tool: LocalFunction = tool(
    func=run_skill_script_tool_func,
    name="run_skill_script",
    description=(
        "执行当前 Skill 自带的捆绑脚本（scripts/*.py）。只有 SKILL.md 的 "
        "requires.scripts 显式声明过的脚本才可执行；路径逃逸、非 .py、未声明一律拒绝。"
        "受超时（缺省 10s）与输出截断约束。"
    ),
    input_params=_schema(RunSkillScriptInput),
)


# ---------- 子代理工具映射（与 registry.py skills 对齐） ----------

SUBAGENT_TOOLS: dict[str, list[LocalFunction]] = {
    "SA01": [client_profile_tool, constraint_snapshot_tool],
    "SA02": [run_lookthrough_tool, holdings_summary_tool],
    "SA03": [cma_snapshot_tool],
    "SA04": [run_saa_tool, run_goal_simulation_tool, constraint_snapshot_tool],
    "SA05": [run_valuation_tool],
    "SA06": [run_liquidity_tool, alert_triage_tool],
    "SA07": [product_eligibility_tool],
    "SA08": [load_rules_tool, check_evidence_refs_tool],
    "SA09": [evidence_pack_tool],
}

# 工具名 → LocalFunction 反查表（装配断言与测试用）
TOOL_REGISTRY: dict[str, LocalFunction] = {t.card.name: t for tools in SUBAGENT_TOOLS.values() for t in tools}

# ---------- FEAT-20261029-55 L3：内置工具注册为宿主 provider ----------
# SKILL.md 只声明逻辑工具名（requires.tools），执行面由宿主解析：本项目在导入期
# 把工具对象登记到 tool_catalog；外部项目复用同一份 Skill 包时注册自己的同名
# provider 即可，Skill 文本无需改动。
for _logical_name in TOOL_REGISTRY:
    tool_catalog.register_tool_provider(_logical_name, lambda _n=_logical_name: TOOL_REGISTRY[_n])
# L5：捆绑脚本执行工具同样经 provider 注册（Skill 可在 requires.tools 里声明它）
tool_catalog.register_tool_provider("run_skill_script", lambda: run_skill_script_tool)


# ---------- R41/C3：任务范围故障注入（调用时按执行上下文判定） ----------

def _install_fault_hooks() -> None:
    """给每个工具函数套一层调用入口钩子（不替换注册表/不共享状态）。

    R41 实证：变体声明的 tool_failure 计划在真实执行链无消费者。Agent 与工具
    对象跨 run 缓存共享、TOOL_REGISTRY 是静态全局——不能替换工具对象，否则
    会污染其他任务。这里只包一层函数入口：每次调用按 ContextVar 中的
    ExecutionContext 判定是否命中本任务计划，命中即返回真实失败输出并留痕
    （ctx.fault_events），无上下文/无计划的任务行为完全不变。
    """
    from .faults import intercept_tool_call

    for name, tool_obj in TOOL_REGISTRY.items():
        func = getattr(tool_obj, "_func", None)
        if func is None or getattr(func, "_pba_fault_hook", False):
            continue

        def _wrapped(*args, __func=func, __name=name, **kwargs):
            injected = intercept_tool_call(__name)
            if injected is not None:
                return injected
            return __func(*args, **kwargs)

        setattr(_wrapped, "_pba_fault_hook", True)
        setattr(tool_obj, "_func", _wrapped)


_install_fault_hooks()
