# -*- coding: utf-8 -*-
"""战略资产配置引擎（REQ-0018—0021）。

CVaR 场景辅助变量形式：min η + Σ p_s·u_s/(1−α)，u_s ≥ L_s(w)−η，u_s ≥ 0。
不引入 scipy 依赖的重量级求解器，使用投影梯度 + 约束裁剪的确定性算法：
- 权重归一与上下界
- 资产类别集中度上限
- 现金下限 / 非流动性上限
- 参考组合距离（换手）惩罚与交易成本
- 硬约束违反 → infeasible + 冲突/绑定约束解释（不悄悄放宽，E02）
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np

ENGINE_VERSION = "saa-1"


class CMAValidationError(ValueError):
    """CMA 校验失败（REQ-0018）：错维度/非对称/非半正定。"""


def validate_cma(cma: dict) -> None:
    """校验 CMA：维度、对称、半正定。失败抛异常而非输出伪结果。"""
    classes = cma.get("asset_classes", [])
    n = len(classes)
    if n == 0:
        raise CMAValidationError("CMA 资产类别为空")
    er = cma.get("expected_returns", {})
    vol = cma.get("volatilities", {})
    if set(er.keys()) != set(classes) or set(vol.keys()) != set(classes):
        raise CMAValidationError(f"CMA 维度不匹配：classes={classes} vs returns={sorted(er)}")
    corr = cma.get("correlation_matrix", {})
    if set(corr.keys()) != set(classes):
        raise CMAValidationError("CMA 相关矩阵行维度不匹配")
    for a in classes:
        if a not in corr or set(corr[a].keys()) != set(classes):
            raise CMAValidationError(f"CMA 相关矩阵行 {a} 列维度不匹配")
        if corr[a][a] != 1.0:
            raise CMAValidationError(f"CMA 对角线必须为1：corr[{a}][{a}]={corr[a][a]}")
        for b in classes:
            if abs(corr[a][b] - corr[b][a]) > 1e-12:
                raise CMAValidationError(f"CMA 非对称：corr[{a}][{b}]!={corr[b][a]}")
            if not (-1.0 - 1e-12 <= corr[a][b] <= 1.0 + 1e-12):
                raise CMAValidationError(f"CMA 相关系数越界：corr[{a}][{b}]={corr[a][b]}")
    # 半正定：协方差 = D·Corr·D
    cov = _cov_matrix(cma)
    eigvals = np.linalg.eigvalsh(cov)
    if eigvals.min() < -1e-10:
        raise CMAValidationError(f"CMA 协方差矩阵非半正定：最小特征值 {eigvals.min():.3e}")


def _cov_matrix(cma: dict) -> np.ndarray:
    classes = cma["asset_classes"]
    vols = np.array([cma["volatilities"][c] for c in classes])
    corr = np.array([[cma["correlation_matrix"][a][b] for b in classes] for a in classes])
    return np.outer(vols, vols) * corr


@dataclass
class SAAConstraints:
    min_weights: dict[str, float] = field(default_factory=dict)
    max_weights: dict[str, float] = field(default_factory=dict)
    asset_class_limits: dict[str, float] = field(default_factory=dict)  # asset_class -> max 占比
    cash_floor: float = 0.0  # 现金类最低占比
    illiquid_cap: float = 1.0  # 非流动性上限占比
    current_weights: dict[str, float] = field(default_factory=dict)
    reference_weights: dict[str, float] = field(default_factory=dict)
    turnover_penalty: float = 0.0  # |w-w0| 距离惩罚系数
    transaction_cost_bps: dict[str, float] = field(default_factory=dict)  # 交易成本
    fixed_illiquid_weights: dict[str, float] = field(default_factory=dict)  # 不可售另类（E02：锁定量）
    # FEAT-20261028-52 C1（R38/REQ-0019 补齐）：发行人/底层集中与可售限制。
    # - issuer_limits: 发行人 → 组合占比上限（穿透口径，非资产名）
    # - underlying_limits: 底层资产 → 穿透后敞口占比上限
    # - tradable_only: True 时全部权重只可分配到 tradable 资产
    #   （不可售资产不得为候选新增配置，锁定量照旧走 fixed_illiquid_weights）
    issuer_limits: dict[str, float] = field(default_factory=dict)
    underlying_limits: dict[str, float] = field(default_factory=dict)
    tradable_only: bool = False
    # 资产 → 发行人映射（集中度计算输入；缺省视为每资产独立发行人）
    asset_issuers: dict[str, str] = field(default_factory=dict)
    # 资产 → 底层引用映射（asset_id -> [underlying_id]；穿透口径敞口上限计算）
    asset_underlyings: dict[str, list[str]] = field(default_factory=dict)
    # 资产可售标志（tradable_only 的判定输入；缺省视为可售）
    asset_tradable: dict[str, bool] = field(default_factory=dict)
    # FEAT-20261029-54（R40/C1-WEIGHTED-EXPOSURE）：产品→底层加权敞口矩阵。
    # - underlying_exposure: 求解轴资产（类别名）→ {底层: 该类内占比}，按产品市值
    #   加权（同底层跨产品合并）；存在时优先于 asset_underlyings 的均分回退。
    # - locked_underlying_exposure: 底层 → 锁定最低组合敞口（不可售持仓市值/
    #   组合市值；绝对量，不随类别权重缩放，是"锁定最低暴露守恒"的权威下界）。
    # - unknown_underlying_classes: 未核验类别全集（未知构成、缺失、显式
    #   verified=false，以及 assumed_equal_split）；有底层上限时 fail-closed，
    #   不按等分假设判通过。
    # - assumed_equal_split_classes: 其中因产品无显式权重而按等分假定折算的
    #   类别（仅用于报告区分"假定均分"与"未知构成"，同样不可核验）。
    underlying_exposure: dict[str, dict[str, float]] = field(default_factory=dict)
    locked_underlying_exposure: dict[str, float] = field(default_factory=dict)
    unknown_underlying_classes: list[str] = field(default_factory=list)
    assumed_equal_split_classes: list[str] = field(default_factory=list)


@dataclass
class SAARequest:
    cma: dict
    constraints: SAAConstraints
    asset_classes_map: dict[str, str] = field(default_factory=dict)  # asset -> class
    alpha: float = 0.95  # CVaR 置信
    scenarios: np.ndarray | None = None  # 场景收益矩阵 (S, N)；None 则由 CMA 生成
    n_scenarios: int = 200
    seed: int = 42
    iterations: int = 400


@dataclass
class SAACandidate:
    weights: dict[str, float]
    expected_return: float
    volatility: float
    cvar: float
    turnover: float
    transaction_cost: float
    binding_constraints: list[str] = field(default_factory=list)
    # FEAT-20261028-52 C1：候选级 constraint_check——最终消费者可逐项核对
    # 每条约束的实际占比与限额（不只是"无违规"结论）。
    constraint_check: list[dict] = field(default_factory=list)


@dataclass
class SAAResult:
    engine_version: str = ENGINE_VERSION
    solver_status: str = "not_run"  # optimal / infeasible / suboptimal
    candidates: list[SAACandidate] = field(default_factory=list)
    infeasibility_reasons: list[str] = field(default_factory=list)
    relaxation_options: list[str] = field(default_factory=list)
    seed: int = 42
    alpha: float = 0.95


def _class_of(asset: str, asset_classes_map: dict[str, str]) -> str:
    return asset_classes_map.get(asset, asset)


# ---------- C1（R38/REQ-0019）：发行人/底层集中与可售限制辅助 ----------


def _issuer_of(asset: str, cons: SAAConstraints) -> str:
    """资产的发行人：无映射时视为独立发行人（asset 本身）——不猜不合并。"""
    return cons.asset_issuers.get(asset, asset)


def _issuer_weights(w: dict[str, float], assets: list[str], cons: SAAConstraints) -> dict[str, float]:
    """按发行人聚合权重（穿透口径：直投+穿透底层同发行人合并）。"""
    out: dict[str, float] = {}
    for a in assets:
        out[_issuer_of(a, cons)] = out.get(_issuer_of(a, cons), 0.0) + w.get(a, 0.0)
    return out


def _underlying_weights(w: dict[str, float], assets: list[str], cons: SAAConstraints) -> dict[str, float]:
    """按底层资产聚合穿透敞口：直投资产的权重 + 映射到底层的持有权重。

    R40/C1-WEIGHTED-EXPOSURE：优先使用 underlying_exposure（类别→底层市值加权
    占比，同底层跨产品合并）；无矩阵时回退 asset_underlyings 的产品内等权，
    再无映射则按资产自身计（不视为零敞口，也不猜倍数）。
    """
    out: dict[str, float] = {}
    for a in assets:
        wa = w.get(a, 0.0)
        exposure = cons.underlying_exposure.get(a)
        if exposure:
            for u, frac in exposure.items():
                out[u] = out.get(u, 0.0) + wa * float(frac)
            continue
        refs = cons.asset_underlyings.get(a)
        if refs:
            # 等权穿透（无可变权重信息时的显式假设，输出标注 assumed_weighting）
            share = wa / len(refs)
            for u in refs:
                out[u] = out.get(u, 0.0) + share
        else:
            out[a] = out.get(a, 0.0) + wa
    return out


def _is_tradable(asset: str, cons: SAAConstraints) -> bool:
    """可售判定：显式不可售/锁定资产返回 False；缺省视为可售。"""
    if asset in cons.fixed_illiquid_weights:
        return False
    return cons.asset_tradable.get(asset, True)


def _check_feasible(assets: list[str], cons: SAAConstraints, asset_classes_map: dict[str, str]) -> list[str]:
    """硬约束可满足性预检：返回冲突原因（E02 不可行解释）。"""
    reasons = []
    # 固定不可售 + 现金下限 + 非流动性上限
    fixed_illiquid = sum(cons.fixed_illiquid_weights.values())
    if fixed_illiquid + cons.cash_floor > 1.0 + 1e-9:
        reasons.append(
            f"不可售非流动资产 {fixed_illiquid:.2%} + 现金下限 {cons.cash_floor:.2%} > 100%，无可行解"
        )
    if fixed_illiquid > cons.illiquid_cap + 1e-9:
        reasons.append(
            f"现有不可售非流动性资产 {fixed_illiquid:.2%} 已超非流动性上限 {cons.illiquid_cap:.2%}；"
            f"当前持仓不可交易，不能'调成上限'且不产生交易（需人工决策：放宽上限/部分处置/调整目标）"
        )
    # 单资产上下界冲突
    for a in assets:
        lo = cons.min_weights.get(a, 0.0)
        hi = cons.max_weights.get(a, 1.0)
        if lo > hi + 1e-12:
            reasons.append(f"{a} 最低 {lo:.2%} > 最高 {hi:.2%}")
    # 现金类下限/上限交集冲突（G05：现金≥80% 且 ≤20% 之类必须预检拒绝）
    if cons.cash_floor > 0:
        cash_assets = [a for a in assets if _class_of(a, asset_classes_map) == "cash"]
        if cash_assets:
            cash_hi = sum(cons.max_weights.get(a, 1.0) for a in cash_assets)
            if cons.cash_floor > cash_hi + 1e-9:
                reasons.append(
                    f"现金下限 {cons.cash_floor:.2%} > 现金类资产上限合计 {cash_hi:.2%}，无可行解"
                )
    # 类别上限合计过低的不可行
    if cons.asset_class_limits:
        # 覆盖全部资产的类别上限合计不得 < 100%（每个资产必须属于某类）
        total_cap = sum(cons.asset_class_limits.values())
        all_classed = all(_class_of(a, asset_classes_map) in cons.asset_class_limits for a in assets)
        if all_classed and total_cap < 1.0 - 1e-9:
            reasons.append(f"资产类别上限合计 {total_cap:.2%} < 100%，无可行解")
    # 上下界总和
    lo_sum = sum(cons.min_weights.get(a, 0.0) for a in assets) + fixed_illiquid + cons.cash_floor
    hi_sum = sum(cons.max_weights.get(a, 1.0) for a in assets)
    if lo_sum > 1.0 + 1e-9:
        reasons.append(f"最低权重合计 {lo_sum:.2%} > 100%")
    if hi_sum < 1.0 - 1e-9:
        reasons.append(f"最高权重合计 {hi_sum:.2%} < 100%")
    # C1：发行人集中上限合计过低（覆盖全部资产时不可行）
    if cons.issuer_limits:
        mapped = {_issuer_of(a, cons) for a in assets}
        covered = mapped.issubset(set(cons.issuer_limits.keys()))
        if covered and sum(cons.issuer_limits.values()) < 1.0 - 1e-9:
            reasons.append(f"发行人上限合计 {sum(cons.issuer_limits.values()):.2%} < 100%，无可行解")
    # C1：单一发行人上限 < 锁定在该发行人的不可售量 → 不可行
    if cons.issuer_limits and cons.fixed_illiquid_weights:
        locked_by_issuer: dict[str, float] = {}
        for a, lw in cons.fixed_illiquid_weights.items():
            locked_by_issuer[_issuer_of(a, cons)] = locked_by_issuer.get(_issuer_of(a, cons), 0.0) + lw
        for iss, cap in cons.issuer_limits.items():
            if locked_by_issuer.get(iss, 0.0) > cap + 1e-9:
                reasons.append(
                    f"发行人 {iss} 锁定不可售 {locked_by_issuer[iss]:.2%} 已超该发行人上限 {cap:.2%}，无可行解"
                )
    # C1：底层集中上限合计过低（覆盖全部底层敞口时不可行）
    if cons.underlying_limits:
        underlying_ids = set(_underlying_weights({a: 1.0 for a in assets}, assets, cons).keys())
        covered = underlying_ids.issubset(set(cons.underlying_limits.keys()))
        if covered and sum(cons.underlying_limits.values()) < 1.0 - 1e-9:
            reasons.append(f"底层上限合计 {sum(cons.underlying_limits.values()):.2%} < 100%，无可行解")
    # FEAT-20261029-54（R40/C1-WEIGHTED-EXPOSURE）：锁定最低敞口守恒——
    # 不可售持仓的底层穿透量按实际市值折算组合占比（locked_underlying_exposure），
    # 不随类别权重缩放，也不能被同类新增产品的底层并集摊薄。缺该矩阵时回退
    # 旧口径（锁定类别权重按产品底层等权穿透）。
    if cons.underlying_limits and cons.locked_underlying_exposure:
        locked_by_underlying = dict(cons.locked_underlying_exposure)
    elif cons.underlying_limits and cons.fixed_illiquid_weights:
        locked_by_underlying: dict[str, float] = {}
        for a, lw in cons.fixed_illiquid_weights.items():
            exposure = cons.underlying_exposure.get(a)
            if exposure:
                for u, frac in exposure.items():
                    locked_by_underlying[u] = locked_by_underlying.get(u, 0.0) + lw * float(frac)
                continue
            refs = cons.asset_underlyings.get(a)
            if refs:
                share = lw / len(refs)
                for u in refs:
                    locked_by_underlying[u] = locked_by_underlying.get(u, 0.0) + share
            else:
                locked_by_underlying[a] = locked_by_underlying.get(a, 0.0) + lw
    else:
        locked_by_underlying = {}
    for u, cap in cons.underlying_limits.items():
        if locked_by_underlying.get(u, 0.0) > cap + 1e-9:
            reasons.append(
                f"底层 {u} 锁定不可售穿透量 {locked_by_underlying.get(u, 0.0):.2%} 已超该底层上限 {cap:.2%}，无可行解"
            )
    # R40/R41：底层构成未核验（未知构成、假定均分、缺失、显式 false）→
    # 不可核验，不能按等分假设放行。两类原因分开报告，便于补齐指定资料。
    if cons.underlying_limits:
        unverified = set(cons.unknown_underlying_classes) | set(cons.assumed_equal_split_classes)
        unverified_on_axis = [a for a in assets if a in unverified]
        if unverified_on_axis:
            unknown_only = sorted(a for a in unverified_on_axis if a not in set(cons.assumed_equal_split_classes))
            assumed_only = sorted(a for a in unverified_on_axis if a in set(cons.assumed_equal_split_classes))
            detail = []
            if unknown_only:
                detail.append(f"{', '.join(unknown_only)} 存在未知底层持仓")
            if assumed_only:
                detail.append(f"{', '.join(assumed_only)} 缺产品底层权重（按假定均分）")
            reasons.append(
                f"底层敞口映射不完整（{'；'.join(detail)}）："
                "底层集中度上限不可核验，须补齐底层/权重资料后重试（不按等分假设判定）"
            )
    # C1：tradable_only 下可售资产上界不足以容纳 100% − 不可售锁定量
    if cons.tradable_only:
        non_tradable = [a for a in assets if not _is_tradable(a, cons)]
        if non_tradable:
            tradable = [a for a in assets if _is_tradable(a, cons)]
            tradable_hi = sum(cons.max_weights.get(a, 1.0) for a in tradable)
            need = 1.0 - fixed_illiquid
            if tradable_hi < need - 1e-9:
                reasons.append(
                    f"可售限制：可售资产上限合计 {tradable_hi:.2%} 低于需配置量 {need:.2%}"
                    f"（不可售：{', '.join(non_tradable)}），无可行解"
                )
    return reasons


def _validate_candidate_constraints(w: dict[str, float], assets: list[str],
                                    cons: SAAConstraints, asset_classes_map: dict[str, str]) -> list[str]:
    """G05：独立后验约束验证器——任何算法生成的候选必须逐项核验。

    与预检/投影独立：即使投影裁剪有缺陷，违规候选在这里被拦截。
    返回违规清单；非空则该候选不得作为可用方案返回。
    """
    violations: list[str] = []
    total = sum(w.get(a, 0.0) for a in assets)
    if abs(total - 1.0) > 1e-6:
        violations.append(f"权重合计 {total:.6f} ≠ 1")
    for a in assets:
        wi = w.get(a, 0.0)
        lo = cons.min_weights.get(a, 0.0)
        hi = cons.max_weights.get(a, 1.0)
        if a in cons.fixed_illiquid_weights:
            lo = hi = cons.fixed_illiquid_weights[a]
        if wi < lo - 1e-6:
            violations.append(f"{a} 权重 {wi:.2%} < 下限 {lo:.2%}")
        if wi > hi + 1e-6:
            violations.append(f"{a} 权重 {wi:.2%} > 上限 {hi:.2%}")
        if wi < -1e-9:
            violations.append(f"{a} 权重为负 {wi:.6f}")
    for cls, cap in cons.asset_class_limits.items():
        cls_w = sum(w.get(a, 0.0) for a in assets if _class_of(a, asset_classes_map) == cls)
        if cls_w > cap + 1e-6:
            violations.append(f"类别 {cls} 占比 {cls_w:.2%} > 上限 {cap:.2%}")
    if cons.cash_floor > 0:
        cash_w = sum(w.get(a, 0.0) for a in assets if _class_of(a, asset_classes_map) == "cash")
        if cash_w < cons.cash_floor - 1e-6:
            violations.append(f"现金占比 {cash_w:.2%} < 下限 {cons.cash_floor:.2%}")
    if cons.illiquid_cap < 1.0:
        illiquid_w = 0.0
        for a in assets:
            if _class_of(a, asset_classes_map) in ("alternatives", "illiquid"):
                illiquid_w += w.get(a, 0.0)
        if illiquid_w > cons.illiquid_cap + 1e-6:
            violations.append(f"非流动占比 {illiquid_w:.2%} > 上限 {cons.illiquid_cap:.2%}")
    # C1：发行人集中
    for iss, cap in cons.issuer_limits.items():
        iss_w = _issuer_weights(w, assets, cons).get(iss, 0.0)
        if iss_w > cap + 1e-6:
            violations.append(f"发行人 {iss} 占比 {iss_w:.2%} > 上限 {cap:.2%}")
    # C1：底层集中（穿透口径；R40：加权矩阵 + 锁定最低敞口取较大者）
    if cons.underlying_limits:
        # R41：未核验类别（未知/假定均分/缺失/显式 false）不得以假定口径
        # 通过后验校验——即便上游预检被绕过，这里也 fail-closed。
        unverified = set(cons.unknown_underlying_classes) | set(cons.assumed_equal_split_classes)
        unverified_on_axis = [a for a in assets if a in unverified]
        if unverified_on_axis:
            violations.append(
                f"底层集中度不可核验（{', '.join(sorted(unverified_on_axis))} 底层构成未核验："
                "未知/假定均分/缺少权重），不得作为已核验候选采纳"
            )
        uws = _underlying_weights(w, assets, cons)
        for u, cap in cons.underlying_limits.items():
            uw = uws.get(u, 0.0)
            if cons.locked_underlying_exposure:
                uw = max(uw, cons.locked_underlying_exposure.get(u, 0.0))
            if uw > cap + 1e-6:
                violations.append(f"底层 {u} 敞口 {uw:.2%} > 上限 {cap:.2%}")
    # C1：可售限制——不可售资产不得新增权重（锁定量除外）
    if cons.tradable_only:
        for a in assets:
            wa = w.get(a, 0.0)
            if not _is_tradable(a, cons) and wa > 1e-6:
                fixed = cons.fixed_illiquid_weights.get(a, 0.0)
                if abs(wa - fixed) > 1e-6:
                    violations.append(
                        f"不可售资产 {a} 权重 {wa:.2%} 超出锁定量 {fixed:.2%}（可售限制下不得新增配置）"
                    )
    return violations


def _project_weights(w: np.ndarray, assets: list[str], cons: SAAConstraints,
                     asset_classes_map: dict[str, str]) -> np.ndarray:
    """投影到可行域：上下界 + 类别集中度 + 现金下限 + 非流动性上限（简单迭代裁剪）。"""
    lo = np.array([cons.min_weights.get(a, 0.0) for a in assets])
    hi = np.array([cons.max_weights.get(a, 1.0) for a in assets])
    # 固定不可售资产锁定
    for i, a in enumerate(assets):
        if a in cons.fixed_illiquid_weights:
            lo[i] = hi[i] = cons.fixed_illiquid_weights[a]
    # C1：可售限制——不可售资产上界压到锁定量（新增配置不可行）
    if cons.tradable_only:
        for i, a in enumerate(assets):
            if not _is_tradable(a, cons):
                hi[i] = min(hi[i], cons.fixed_illiquid_weights.get(a, 0.0))
    # C1：发行人集中——同发行人资产上界合并受 cap 约束（逐资产上界
    # 不变，投影迭代中按发行人聚合超限即等比缩回）
    issuer_idx: dict[str, list[int]] = {}
    if cons.issuer_limits:
        for i, a in enumerate(assets):
            issuer_idx.setdefault(_issuer_of(a, cons), []).append(i)
    for _ in range(60):
        w = np.clip(w, lo, hi)
        s = w.sum()
        if abs(s - 1.0) < 1e-10:
            break
        # 归一化调整可自由变动的资产
        free = (w > lo + 1e-12) & (w < hi - 1e-12)
        if s > 1.0:
            excess = s - 1.0
            room = (w[free] - lo[free]).sum()
            if room <= 1e-12:
                break
            w[free] -= (w[free] - lo[free]) * min(1.0, excess / room)
        else:
            deficit = 1.0 - s
            room = (hi[free] - w[free]).sum()
            if room <= 1e-12:
                break
            w[free] += (hi[free] - w[free]) * min(1.0, deficit / room)
        # 类别集中度上限裁剪
        for cls, cap in cons.asset_class_limits.items():
            idx = [i for i, a in enumerate(assets) if _class_of(a, asset_classes_map) == cls]
            if not idx:
                continue
            cls_w = w[idx].sum()
            if cls_w > cap + 1e-12:
                scale = cap / cls_w if cls_w > 0 else 0.0
                for i in idx:
                    if assets[i] not in cons.fixed_illiquid_weights:
                        w[i] = lo[i] + (w[i] - lo[i]) * scale
        # C1：发行人集中上限裁剪（等比缩回，锁定资产不动）
        for iss, idx in issuer_idx.items():
            cap = cons.issuer_limits.get(iss)
            if cap is None:
                continue
            iss_w = w[idx].sum()
            if iss_w > cap + 1e-12:
                scale = cap / iss_w if iss_w > 0 else 0.0
                for i in idx:
                    if assets[i] not in cons.fixed_illiquid_weights:
                        w[i] = lo[i] + (w[i] - lo[i]) * scale
        # 现金下限抬升
        if cons.cash_floor > 0:
            cash_idx = [i for i, a in enumerate(assets) if _class_of(a, asset_classes_map) == "cash"]
            cash_w = w[cash_idx].sum() if cash_idx else 0.0
            if cash_w < cons.cash_floor - 1e-12 and cash_idx:
                w[cash_idx] += (cons.cash_floor - cash_w)
                s2 = w.sum()
                w = w / s2
    return w


def _compute_metrics(w: np.ndarray, assets: list[str], rets: np.ndarray, cma: dict,
                     cons: SAAConstraints, asset_classes_map: dict[str, str], alpha: float) -> SAACandidate:
    mu = np.array([cma["expected_returns"][a] for a in assets])
    expected_return = float(w @ mu)
    cov = _cov_matrix_named(cma, assets)
    volatility = float(np.sqrt(w @ cov @ w))
    # 场景损失 CVaR
    losses = -(rets @ w)  # 正损失
    var_cut = np.quantile(losses, alpha)
    tail = losses[losses >= var_cut - 1e-12]
    cvar = float(tail.mean()) if len(tail) else float(var_cut)
    w0 = np.array([cons.current_weights.get(a, 0.0) for a in assets])
    turnover = float(np.abs(w - w0).sum() / 2)
    cost = sum(abs(w[i] - w0[i]) * (cons.transaction_cost_bps.get(assets[i], 0.0) / 10000.0)
               for i in range(len(assets)))
    binding = []
    for i, a in enumerate(assets):
        if abs(w[i] - cons.max_weights.get(a, 1.0)) < 1e-6 and cons.max_weights.get(a, 1.0) < 1.0:
            binding.append(f"{a} 达上限 {cons.max_weights[a]:.2%}")
        if abs(w[i] - cons.min_weights.get(a, 0.0)) < 1e-6 and cons.min_weights.get(a, 0.0) > 0:
            binding.append(f"{a} 触下限 {cons.min_weights[a]:.2%}")
    for cls, cap in cons.asset_class_limits.items():
        idx = [i for i, a in enumerate(assets) if _class_of(a, asset_classes_map) == cls]
        if idx and abs(w[idx].sum() - cap) < 1e-6:
            binding.append(f"类别 {cls} 达上限 {cap:.2%}")
    if cons.cash_floor > 0:
        cash_idx = [i for i, a in enumerate(assets) if _class_of(a, asset_classes_map) == "cash"]
        if cash_idx and abs(w[cash_idx].sum() - cons.cash_floor) < 1e-6:
            binding.append(f"现金达下限 {cons.cash_floor:.2%}")
    # C1：发行人/底层集中绑定 + 候选级 constraint_check（逐项占比对照）
    w_dict = {a: float(w[i]) for i, a in enumerate(assets)}
    issuer_w = _issuer_weights(w_dict, assets, cons) if cons.issuer_limits else {}
    for iss, cap in cons.issuer_limits.items():
        if iss in issuer_w and abs(issuer_w[iss] - cap) < 1e-6:
            binding.append(f"发行人 {iss} 达上限 {cap:.2%}")
    underlying_w = _underlying_weights(w_dict, assets, cons) if cons.underlying_limits else {}
    for u, cap in cons.underlying_limits.items():
        if u in underlying_w and abs(underlying_w[u] - cap) < 1e-6:
            binding.append(f"底层 {u} 达上限 {cap:.2%}")
    constraint_check: list[dict] = []
    for iss, cap in cons.issuer_limits.items():
        constraint_check.append(
            {"type": "issuer_concentration", "issuer": iss, "limit": float(
                cap), "actual": float(issuer_w.get(iss, 0.0))}
        )
    for u, cap in cons.underlying_limits.items():
        fee: dict = {
            "type": "underlying_concentration",
            "underlying": u,
            "limit": float(cap),
            "actual": float(underlying_w.get(u, 0.0)),
        }
        if cons.underlying_exposure:
            # R40/R41：市值加权矩阵——核验状态按类别构成完整性；假定均分
            # 与其他未核验原因分开标注，绝不升级为 verified。
            unverified = sorted(set(cons.unknown_underlying_classes) | set(cons.assumed_equal_split_classes))
            assumed = sorted(set(cons.assumed_equal_split_classes))
            fee["basis"] = "market_value_weighted_assumed_split" if assumed else "market_value_weighted"
            fee["verified"] = not unverified
            if unverified:
                fee["unverified_classes"] = unverified
            if assumed:
                fee["assumed_equal_split_classes"] = assumed
            fee["locked_minimum"] = float(cons.locked_underlying_exposure.get(u, 0.0))
            if cons.locked_underlying_exposure:
                fee["actual"] = float(
                    max(underlying_w.get(u, 0.0), cons.locked_underlying_exposure.get(u, 0.0))
                )
        else:
            # 无矩阵：产品内等权为显式假定，不标已核验
            fee["assumed_weighting"] = "equal_split" if any(cons.asset_underlyings.get(a) for a in assets) else None
            fee["verified"] = False
        constraint_check.append(fee)
    if cons.tradable_only:
        non_tradable_exposure = sum(
            w_dict.get(a, 0.0) for a in assets if not _is_tradable(a, cons)
        )
        constraint_check.append(
            {"type": "tradability",
             "non_tradable_actual": float(non_tradable_exposure),
             "allowed_locked": float(sum(cons.fixed_illiquid_weights.values()))}
        )
    return SAACandidate(
        weights=w_dict,
        expected_return=expected_return,
        volatility=volatility,
        cvar=cvar,
        turnover=turnover,
        transaction_cost=float(cost),
        binding_constraints=binding,
        constraint_check=constraint_check,
    )


def _cov_matrix_named(cma: dict, assets: list[str]) -> np.ndarray:
    vols = np.array([cma["volatilities"][a] for a in assets])
    corr = np.array([[cma["correlation_matrix"][a][b] for b in assets] for a in assets])
    return np.outer(vols, vols) * corr


def run_saa(req: SAARequest) -> SAAResult:
    validate_cma(req.cma)  # 失败抛 CMAValidationError，不输出伪结果
    assets = list(req.cma["asset_classes"])
    cons = req.constraints
    result = SAAResult(seed=req.seed, alpha=req.alpha)

    reasons = _check_feasible(assets, cons, req.asset_classes_map)
    if reasons:
        result.solver_status = "infeasible"
        result.infeasibility_reasons = reasons
        result.relaxation_options = [
            "放宽非流动性上限（需人工批准并记录理由）",
            "分阶段处置部分不可售资产（交易执行需人工确认）",
            "调整现金下限目标（需客户确认）",
        ]
        return result

    rng = np.random.default_rng(req.seed)
    if req.scenarios is None:
        mu = np.array([req.cma["expected_returns"][a] for a in assets])
        cov = _cov_matrix_named(req.cma, assets)
        rets = rng.multivariate_normal(mu, cov, size=req.n_scenarios)
    else:
        rets = req.scenarios

    lo = np.array([cons.min_weights.get(a, 0.0) for a in assets])
    hi = np.array([cons.max_weights.get(a, 1.0) for a in assets])
    for i, a in enumerate(assets):
        if a in cons.fixed_illiquid_weights:
            lo[i] = hi[i] = cons.fixed_illiquid_weights[a]

    # 目标：max w@mu - λ·CVaR - 惩罚·距离；用固定网格 + 投影梯度（确定性，同种子可重放）
    def objective(w: np.ndarray, lam: float) -> float:
        losses = -(rets @ w)
        var_cut = np.quantile(losses, req.alpha)
        tail = losses[losses >= var_cut - 1e-12]
        cvar = tail.mean() if len(tail) else var_cut
        dist = 0.0
        if cons.reference_weights:
            wr = np.array([cons.reference_weights.get(a, 0.0) for a in assets])
            dist = float(np.abs(w - wr).sum() / 2)
        return float(w @ np.array([req.cma["expected_returns"][a] for a in assets])) - \
            lam * float(cvar) - cons.turnover_penalty * dist

    candidates: list[SAACandidate] = []
    for lam in (0.5, 2.0, 5.0):  # 三个风险厌恶档位 → 差异化候选
        w = np.full(len(assets), 1.0 / len(assets))
        if cons.reference_weights:
            w = np.array([cons.reference_weights.get(a, 0.0) for a in assets])
            if w.sum() > 0:
                w = w / w.sum()
        step = 0.05
        # C1：初始点先投影进可行域——固定锁定量（fixed_illiquid）等硬约束
        # 下，未投影的等权/参考初始点本身违规，且可能因目标值"更好"成为
        # best_w 从未被替换（历史 E02 场景靠后验拒绝兜底，此处从源头修）。
        w = _project_weights(w, assets, cons, req.asset_classes_map)
        best_w, best_obj = w.copy(), objective(w, lam)
        for _ in range(req.iterations):
            # 数值梯度
            grad = np.zeros_like(w)
            for i in range(len(assets)):
                eps = 1e-5
                wp = w.copy()
                wp[i] += eps
                wm = w.copy()
                wm[i] -= eps
                grad[i] = (objective(wp, lam) - objective(wm, lam)) / (2 * eps)
            w_new = _project_weights(w + step * grad, assets, cons, req.asset_classes_map)
            obj_new = objective(w_new, lam)
            if obj_new > best_obj + 1e-12:  # 最大化：接受改进解
                best_obj = obj_new
                best_w = w_new.copy()
                step = min(step * 1.1, 0.2)
            else:
                step *= 0.5
                if step < 1e-6:
                    break
            w = w_new
        candidates.append(_compute_metrics(best_w, assets, rets, req.cma, cons, req.asset_classes_map, req.alpha))

    # 过滤数值噪声：权重归一
    for c in candidates:
        s = sum(c.weights.values())
        if s > 0:
            c.weights = {k: v / s for k, v in c.weights.items()}

    # G05：独立后验约束验证——违规候选不得返回成可用方案
    validated: list[SAACandidate] = []
    all_violations: list[str] = []
    for c in candidates:
        violations = _validate_candidate_constraints(c.weights, assets, cons, req.asset_classes_map)
        if violations:
            all_violations.extend(violations)
        else:
            validated.append(c)
    if not validated:
        # 真不可行：给冲突解释与人工放宽选项，不返回伪结果（G05）
        result.solver_status = "infeasible"
        result.infeasibility_reasons = all_violations or ["求解器未能生成满足全部硬约束的候选"]
        result.relaxation_options = [
            "放宽非流动性上限（需人工批准并记录理由）",
            "分阶段处置部分不可售资产（交易执行需人工确认）",
            "调整现金下限目标（需客户确认）",
        ]
        return result
    # 候选去重（G05：几乎完全重复的候选只保留一个，解释不足两个不同方案）
    deduped: list[SAACandidate] = []
    for c in validated:
        is_dup = any(
            max(abs(c.weights.get(a, 0.0) - d.weights.get(a, 0.0)) for a in assets) < 1e-4
            for d in deduped
        )
        if not is_dup:
            deduped.append(c)

    result.candidates = deduped
    result.solver_status = "suboptimal"  # 启发式求解器：如实标注，不称全局最优
    if len(deduped) < 2:
        result.infeasibility_reasons = [
            f"约束收紧后仅得到 {len(deduped)} 个不同候选（三个风险档位收敛到同一方案）；"
            "可放宽差异化目标或减少约束以获得对比方案"
        ]
    return result


# ---------- 多期路径模拟（REQ-0020） ----------

MULTIPERIOD_VERSION = "saa-multiperiod-1"


def run_goal_simulation(
    cma: dict,
    weights: dict[str, float],
    horizon_months: int,
    initial_value: float,
    target_amount: float,
    monthly_contribution: float = 0.0,
    n_paths: int = 500,
    seed: int = 42,
) -> dict:
    """静态战略权重下多期路径（如实标示，不称动态多阶段优化）。"""
    validate_cma(cma)
    assets = list(cma["asset_classes"])
    w = np.array([weights.get(a, 0.0) for a in assets])
    mu_m = np.array([cma["expected_returns"][a] for a in assets]) / 12
    cov_m = _cov_matrix_named(cma, assets) / 12
    rng = np.random.default_rng(seed)
    finals = np.empty(n_paths)
    for p in range(n_paths):
        v = initial_value
        for _ in range(horizon_months):
            r = float(rng.multivariate_normal(mu_m, cov_m) @ w)
            v = v * (1 + r) + monthly_contribution
        finals[p] = v
    achieved = float((finals >= target_amount).mean())
    stress_loss = float(np.quantile(finals, 0.05) - initial_value)  # 5% 分位损失
    return {
        "engine_version": MULTIPERIOD_VERSION,
        "mode": "static_weights_multiperiod",  # 如实标示
        "horizon_months": horizon_months,
        "n_paths": n_paths,
        "seed": seed,
        "goal_attainment_probability": achieved,  # 估计值，不承诺
        "p5_final_value": float(np.quantile(finals, 0.05)),
        "median_final_value": float(np.median(finals)),
        "stress_loss_vs_initial": stress_loss,
        "note": "概率为模型估计，非承诺；静态权重假设，非动态多阶段优化",
    }
