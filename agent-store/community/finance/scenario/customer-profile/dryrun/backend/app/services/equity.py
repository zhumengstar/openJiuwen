"""间接股权穿透。

评审裁决：
- 原 M1 明列"直接/间接股权""路径、证据和环路/深度限制"——间接/多路径/
  控制权益计算未完成是真实缺口，不自动免首发；
- 按小型合成链验证路径计算、证据、环路/多路径/限深、当前授权裁剪与
  变更传播；法定股权/经济权益/控制分别定义，不用一个乘法结果混称三种意义。

实现口径（BFS，复用 graph_view 逐层扩展框架）：
- 遍历谓词：owns_equity_of（持股）——只走 ACTIVE 且窗口内的主张
  （claim_readiness 同口径，撤回/到期自然退出）；
- 环路检测：visited 集（同一主体不重复入队），遇环记录 cycle_detected=True
  并停止该分支（不无限循环）；
- 深度限制：max_depth（默认 4，与图谱一致），超出记 truncated_paths；
- 多路径去重：同一目标实体的多条路径分别记录（不合并成一个乘积直接
  相加——直接与间接不简单重复相加），但对同一路径节点序列去重；
- 三口径分别计算：
  * legal（法定股权）：逐路径链乘 ratio（半开窗口内有效），多路径
    不求和去重后按路径列出，并给出聚合值但标注"含多路径重复计量"；
  * economic（经济权益）：同链乘，但聚合口径为路径去重后的最大链值
    （保守口径，不重复相加）；
  * control（有效控制）：链上存在 control_type=effective_control 的
    直接持股时，控制可达（布尔语义，不乘 ratio 混称比例）；
- 证据：逐路径列出 claim id/evidence_id（可反查原文）；
- 授权：入口统一 check_customer_access（与 graph_view 同门卫）。
"""

from __future__ import annotations

from fractions import Fraction

from sqlalchemy import select
from sqlalchemy.orm import Session

from app.core.clock import to_utc
from app.core.errors import ForbiddenError, UnprocessableEntityError
from app.db import models as m
from app.security.authz import check_customer_access
from app.security.principal import PrincipalContext

EQUITY_PREDICATE = "owns_equity_of"
DEFAULT_MAX_DEPTH = 4


def _ratio_of(claim: m.RelationshipClaim) -> Fraction:
    """法定持股比例（qualifiers.ratio，0~1；缺失=0 不捏造）。"""
    raw = (claim.qualifiers or {}).get("ratio")
    if raw is None:
        return Fraction(0)
    try:
        f = Fraction(str(raw))
    except (ValueError, ZeroDivisionError):
        return Fraction(0)
    if f < 0:
        return Fraction(0)
    if f > 1:
        return Fraction(1)
    return f


def _is_effective_control(claim: m.RelationshipClaim) -> bool:
    """有效控制标记（qualifiers.control_type == effective_control）。"""
    return str((claim.qualifiers or {}).get("control_type", "")) == "effective_control"


def _has_control_evidence(claim: m.RelationshipClaim) -> bool:
    """控制类型证据存在性——qualifiers 带 control_type 键才算
    有控制口径证据；缺失=未知（不新增法律结论，不默认无控制）。"""
    return "control_type" in (claim.qualifiers or {})


def _claim_privacy_allowed(session: Session, principal: PrincipalContext, claim: m.RelationshipClaim) -> bool:
    """股权穿透边级隐私裁决。

    评审反例（local_boundaries ）：lead_demo 的
    indirect_equity 仍返回 owner=rm_else、share_with=[rm_else]、
    sensitivity=high 的私有主张比例 1/5 与 claim/evidence——根因是
    lead 按缺失 tenant 字段的默认值（getattr(claim, "tenant", "default")
    恒 "default"）无条件放行。节点可读 ≠ 关系主张可读。

    修复：与 graph_view 共享同一裁决合同（relations.claim_privacy
    _allowed）——admin 全量/owner_scope（含团队范围）/显式共享可读，
    owner 范围外且未共享一律拒绝（lead 与 RM 同口径，不再按角色标签或
    租户默认值扩权）。
    """
    from app.services.relations import claim_privacy_allowed

    return claim_privacy_allowed(principal, claim)


def indirect_equity(
    session: Session,
    *,
    principal: PrincipalContext,
    subject_id: str,
    max_depth: int = DEFAULT_MAX_DEPTH,
    at=None,
) -> dict:
    """间接股权穿透（BFS 带环路检测/深度限制/多路径列示）。

    返回（可审阅结构）：
    - paths：逐路径 {chain, legal_ratio, control, claims, evidence_ids}；
    - targets：按目标实体聚合 {legal_ratios（多路径列表+聚合提示）,
      economic_conservative, control_reachable}；
    - limits：{max_depth, truncated_paths, cycle_detected}；
    - 授权失败 → 403（不换出口扩权）。
    """
    max_depth = max(1, min(int(max_depth), 6))
    at = to_utc(at) if at else None
    subj = session.execute(select(m.Subject).where(m.Subject.id == subject_id)).scalar_one_or_none()
    if subj is None:
        raise UnprocessableEntityError("subject not found")
    decision = check_customer_access(
        principal,
        customer_owner=subj.owner,
        customer_org=subj.org,
        view="enterprise",
        purpose=principal.purpose,
    )
    if not decision.allow:
        raise ForbiddenError("indirect equity access denied")
    from app.services.relations import claim_readiness

    predicates = {
        p.predicate: p
        for p in session.execute(select(m.Predicate).where(m.Predicate.predicate == EQUITY_PREDICATE)).scalars().all()
    }
    pred = predicates.get(EQUITY_PREDICATE)
    if pred is None:
        return {
            "subject_id": subject_id,
            "paths": [],
            "targets": {},
            "limits": {"max_depth": max_depth, "truncated_paths": 0, "cycle_detected": False},
            "note": "持股谓词未注册",
        }

    def _claim_effective(claim: m.RelationshipClaim) -> bool:
        """ACTIVE + 窗口内（当前授权/撤回裁决，与图谱同口径）。"""
        if claim.status != "ACTIVE":
            return False
        when = at
        if when is None:
            from datetime import UTC, datetime

            when = datetime.now(UTC)
        readiness = claim_readiness(claim, pred, at=when, purpose=principal.purpose)
        return bool(readiness["ready"])

    # 逐跳授权裁剪缓存——后代节点每跳都按当前
    # 调用者 book/org/enterprise 视图实时裁决；范围外节点不再扩展（不因
    # 根主体已放行而让穿透后代扩权）。owner 为空的系统行按拒绝处理
    # （缺上下文默认拒绝，与门卫口径一致）。
    _hop_cache: dict[str, bool] = {subject_id: True}

    def _hop_allowed(target_id: str) -> bool:
        if target_id in _hop_cache:
            return _hop_cache[target_id]
        node = session.execute(select(m.Subject).where(m.Subject.id == target_id)).scalar_one_or_none()
        if node is None:
            _hop_cache[target_id] = False
            return False
        decision = check_customer_access(
            principal,
            customer_owner=node.owner,
            customer_org=node.org,
            view="enterprise",
            purpose=principal.purpose,
        )
        _hop_cache[target_id] = bool(decision.allow)
        return _hop_cache[target_id]

    # BFS 逐层扩展：frontier=[(当前主体, 路径链, 链乘比例, 控制标记, claim 路径)]
    # 多路径 ≠ 环——visited 只防"同一节点在同一路径上
    # 重复出现"（真环），不阻止同一目标经不同前驱形成菱形多路径。路径内
    # 去重用 chain 集合（on_path），跨路径重复目标合法（分别列路径）。
    paths: list[dict] = []
    truncated_paths = 0
    cycle_detected = False
    on_path_root: set[str] = {subject_id}
    # frontier 携带 control/known 均为全链 AND 语义——
    # control=True 表示"到当前节点为止的每一跳都是 effective_control"
    # （控制关系成立证据要覆盖路径，不用任意边 OR 向下传递）；
    # known=True 表示"到当前节点为止每一跳都有 control_type 证据"
    # （任一跳缺键 = 控制状态未知，不默认无控制也不新增法律结论）。
    # 根节点本身无持股边：初始均为 True（AND 单位元）。
    frontier: list[tuple[str, list[str], Fraction, bool, list[m.RelationshipClaim], frozenset[str], bool]] = [
        (subject_id, [subject_id], Fraction(1), True, [], frozenset(on_path_root), True)
    ]
    for _depth in range(max_depth):
        if not frontier:
            break
        next_frontier: list[tuple[str, list[str], Fraction, bool, list[m.RelationshipClaim], frozenset[str], bool]] = []
        for node, chain, acc_ratio, control, claim_path, on_path, control_known in frontier:
            claims = (
                session.execute(
                    select(m.RelationshipClaim).where(
                        m.RelationshipClaim.subject_id == node, m.RelationshipClaim.predicate == EQUITY_PREDICATE
                    )
                )
                .scalars()
                .all()
            )
            for claim in claims:
                if not _claim_effective(claim):
                    continue
                # 边级隐私裁决——节点可读
                # ≠ 关系主张可读。owner 范围外/未共享/高敏的私有主张
                # 不入路径不扩展（私有主张存在性也不计入可见路径）。
                if not _claim_privacy_allowed(session, principal, claim):
                    continue
                target = claim.object_id
                # 逐跳授权裁剪——后代节点范围外不入路径不扩展
                if not _hop_allowed(target):
                    continue
                ratio = _ratio_of(claim)
                new_ratio = acc_ratio * ratio
                # 控制标记全链 AND——本跳也是 effective_control 才
                # 保持控制成立；任一普通持股跳即中断控制传递（局部控制边
                # 不能推出终点控制）。
                new_control = control and _is_effective_control(claim)
                # 控制证据状态全链 AND——本跳也带 control_type 键
                # 才可判；任一跳缺键 = unknown（不默认无控制）。
                new_control_known = control_known and _has_control_evidence(claim)
                new_chain = [*chain, target]
                new_claims = [*claim_path, claim]
                if target in on_path:
                    # 真环：同一节点已在当前路径上——记录一次 cycle 事件，
                    # 不再扩展该分支：不再把跨路径菱形误判为环）
                    cycle_detected = True
                    paths.append(
                        {
                            "chain": new_chain,
                            "legal_ratio": str(new_ratio),
                            "control": new_control,
                            "control_known": new_control_known,
                            "claims": [c.id for c in new_claims],
                            "evidence_ids": [c.evidence_id for c in new_claims if c.evidence_id],
                            "cycle": True,
                        }
                    )
                    continue
                paths.append(
                    {
                        "chain": new_chain,
                        "legal_ratio": str(new_ratio),
                        "control": new_control,
                        "control_known": new_control_known,
                        "claims": [c.id for c in new_claims],
                        "evidence_ids": [c.evidence_id for c in new_claims if c.evidence_id],
                    }
                )
                if _depth + 1 >= max_depth:
                    truncated_paths += 1
                else:
                    next_frontier.append(
                        (target, new_chain, new_ratio, new_control, new_claims, on_path | {target}, new_control_known)
                    )
        frontier = next_frontier

    # 按目标实体聚合（直接与间接分开列示；多路径不求和混称）
    # 直间并存——同一目标既有直接持股又有间接路径时，两条口径
    # 都保留（直接列 direct，间接路径列 indirect_paths），不再因"先见过
    # 直接"而丢弃后续间接路径（原实现 indirect_targets 循环里
    # target in direct_targets 时 continue 丢了直间并存的间接路径）。
    direct_ratios: dict[str, list[dict]] = {}
    indirect_targets: dict[str, list[dict]] = {}
    for p in paths:
        target = p["chain"][-1]
        if len(p["chain"]) == 2:
            direct_ratios.setdefault(target, []).append(p)
        else:
            indirect_targets.setdefault(target, []).append(p)
    targets: dict[str, dict] = {}
    # 直接持股（chain 长度 2；多条直接 claim 合并保留全部证据）
    for target, plist in direct_ratios.items():
        non_cycle = [p for p in plist if not p.get("cycle")]
        entry = targets.setdefault(
            target,
            {
                "direct": None,
                "indirect_paths": [],
                "economic_conservative": None,
                "control_reachable": False,
                "control_unknown": True,
                "note": "直接持股；间接路径另列",
            },
        )
        if non_cycle:
            entry["direct"] = {
                "legal_ratio": non_cycle[0]["legal_ratio"],
                "control": any(p["control"] for p in non_cycle),
                "claims": [cid for p in non_cycle for cid in p["claims"]],
                "path_count": len(non_cycle),
            }
            entry["control_reachable"] = entry["control_reachable"] or any(p["control"] for p in non_cycle)
            # 任一直接路径证据链完整（本跳带 control_type 键）即已知；
            # 否则 unknown
            entry["control_unknown"] = not any(p.get("control_known") for p in non_cycle)
    # 间接路径（chain 长度 >2）
    for target, plist in indirect_targets.items():
        entry = targets.setdefault(
            target,
            {
                "direct": None,
                "indirect_paths": [],
                "economic_conservative": None,
                "control_reachable": False,
                "control_unknown": True,
                "note": "直接持股；间接路径另列" if target in direct_ratios else "间接穿透",
            },
        )
        entry["indirect_paths"] = plist
        # 经济权益保守口径：路径去重后取最大链值（不重复相加）
        try:
            non_cycle = [p for p in plist if not p.get("cycle")]
            ratios = [Fraction(p["legal_ratio"]) for p in non_cycle]
            if ratios:
                entry["economic_conservative"] = str(max(ratios))
            entry["control_reachable"] = entry["control_reachable"] or any(p["control"] for p in plist)
            # 控制证据全链 AND——任一跳缺 control_type 键即 unknown
            entry["control_unknown"] = not any(p.get("control_known") for p in non_cycle)
        except (ValueError, ZeroDivisionError):
            entry["economic_conservative"] = None
    # 法定聚合（多路径重复计量提示，不混称单一结果）
    for target, entry in targets.items():
        all_legal = [
            Fraction(p["legal_ratio"]) for p in targets[target].get("indirect_paths", []) if not p.get("cycle")
        ]
        if entry.get("direct") and all_legal:
            direct_frac = Fraction(entry["direct"]["legal_ratio"])
            entry["legal_aggregate"] = {
                "direct": str(direct_frac),
                "indirect_sum_all_paths": str(sum(all_legal)),
                "note": "多路径合计含重复计量口径，直接+间接不简单相加；逐路径值见 indirect_paths",
            }
        elif all_legal:
            entry["legal_aggregate"] = {
                "direct": None,
                "indirect_sum_all_paths": str(sum(all_legal)),
                "note": "多路径合计含重复计量口径；逐路径值见 indirect_paths",
            }

    return {
        "subject_id": subject_id,
        "as_of": at.isoformat() if at else None,
        "predicate": EQUITY_PREDICATE,
        "paths": paths,
        "targets": targets,
        "counts": {"paths": len(paths), "targets": len(targets)},
        "limits": {
            "max_depth": max_depth,
            "truncated_paths": truncated_paths,
            "cycle_detected": cycle_detected,
        },
        "definitions": {
            "legal": "法定股权：逐路径链乘 ratio；多路径聚合含重复计量（分别列示，不混称单一意义）",
            "economic": "经济权益：路径去重后最大链值（保守口径）",
            "control": (
                "有效控制（全链 AND）：到目标的整条路径每一跳持股都是 "
                "control_type=effective_control 才控制可达（布尔语义）；任一普通持股跳中断控制传递"
                "（局部控制边不推出终点控制）；链上任一跳缺 control_type 证据时 "
                "control_unknown=True（缺证据明确未知，不新增法律结论）"
            ),
        },
        "note": "路径/证据可反查（claim id / evidence_id）；撤回/到期主张自然退出（readiness 同口径）",
    }
