"""抵质押物风险管理：押品准入、估值、抵押率、登记核验与贷后监控。

本模块实现对公授信中抵质押物（押品）风险缓释的确定性量化逻辑，与
tools.py / risk_model.py / pricing.py 同属「领域确定性计算层」，不依赖大模型，
可复现、可审计：

    1. appraise_item     —— 单笔押品准入校验、估值（haircut）与抵押率测算
    2. assess_collateral —— 押品组合对贷款的缓释能力综合评估（覆盖率/抵押率/等级）

评估口径：

    - 准入：命中禁入清单、权属未核验、登记未完成的押品不作为合格缓释；
    - 估值：申报价值 × 类型折扣（haircut）得到可采信估值；
    - 抵押率 LTV = 贷款金额 / 合格押品估值，逐笔对照类型上限；
    - 覆盖率 = 合格押品估值合计 / 贷款金额，用于判定缓释是否充足；
    - 处置回收 = 合格押品估值 × 处置回收率，作为违约后变现的兜底测算。
"""

import logging

from . import config

logger = logging.getLogger(__name__)

# 违约处置回收率（按押品类型，处置变现后预计可回收比例）
DISPOSAL_RECOVERY = {
    "房产": 0.75,
    "土地使用权": 0.70,
    "机器设备": 0.50,
    "存货": 0.40,
    "应收账款": 0.55,
    "股权": 0.40,
    "存单": 0.95,
    "保证金": 1.00,
}


# ---------------------------------------------------------------------------
# Step 1: 单笔押品准入校验与估值
# ---------------------------------------------------------------------------
def appraise_item(item):
    """对单笔押品执行准入校验与估值，返回评估明细。

    Args:
        item: 押品明细 dict，含 ``type`` / ``declared_value`` /
            ``registration_status`` / ``ownership_verified`` 等字段。

    Returns:
        dict：准入结论、可采信估值、抵押率上限与触发提示。
    """
    itype = item.get("type") or "其他"
    declared = float(item.get("declared_value") or 0.0)
    registration = item.get("registration_status") or "未登记"
    ownership_verified = bool(item.get("ownership_verified", False))
    encumbrance = item.get("encumbrance") or ""

    flags = []
    prohibited = itype in config.COLLATERAL_PROHIBITED

    if prohibited:
        flags.append(f"押品类型「{itype}」命中禁入清单，不可作为合格缓释")
        eligible = False
    elif not ownership_verified:
        flags.append("权属未核验，暂不作为合格缓释")
        eligible = False
    elif registration != "已登记":
        flags.append(f"登记状态为「{registration}」，未完成登记核验")
        eligible = False
    else:
        eligible = True

    haircut = config.COLLATERAL_HAIRCUT.get(itype, 0.50)
    ltv_cap = config.COLLATERAL_LTV_CAP.get(itype, 0.50)
    appraised = declared * haircut if eligible else 0.0

    return {
        "type": itype,
        "description": item.get("description") or "",
        "declared_value": declared,
        "registration_status": registration,
        "ownership_verified": ownership_verified,
        "encumbrance": encumbrance,
        "eligible": eligible,
        "prohibited": prohibited,
        "haircut": haircut,
        "ltv_cap": ltv_cap,
        "appraised_value": round(appraised, 2),
        "flags": flags,
    }


# ---------------------------------------------------------------------------
# Step 2: 押品组合综合评估
# ---------------------------------------------------------------------------
def assess_collateral(company, loan_amount):
    """评估借款企业提供的抵质押物组合对贷款的缓释能力。

    Args:
        company: 模拟企业 dict，其 ``collateral.items`` 为押品明细列表。
        loan_amount: 贷款金额（万元）。

    Returns:
        dict：押品明细、合格估值、覆盖率、抵押率、等级、预警与结论。
    """
    collateral = company.get("collateral", {}) or {}
    items = collateral.get("items", []) or []
    loan_amount = float(loan_amount or 0.0)

    evaluated = []
    eligible_value = 0.0
    prohibited_hits = []
    unregistered = 0
    flags = []

    for item in items:
        detail = appraise_item(item)
        evaluated.append(detail)
        if detail["prohibited"]:
            prohibited_hits.append(detail["type"])
        if detail["eligible"]:
            eligible_value += detail["appraised_value"]
        else:
            if detail["registration_status"] != "已登记":
                unregistered += 1
            flags.extend(detail["flags"])

    coverage = (eligible_value / loan_amount) if loan_amount > 0 else 0.0
    ltv = (loan_amount / eligible_value) if eligible_value > 0 else 0.0

    # 综合预警
    if coverage < config.COLLATERAL_COVERAGE_MIN:
        flags.append(f"抵质押覆盖率 {coverage:.1%} 低于 {config.COLLATERAL_COVERAGE_MIN:.0%}，缓释能力不足")
    if ltv >= config.COLLATERAL_LTV_ALERT:
        flags.append(f"综合抵押率 {ltv:.1%} 超出 {config.COLLATERAL_LTV_ALERT:.0%} 警示线")
    elif ltv >= config.COLLATERAL_LTV_WARN:
        flags.append(f"综合抵押率 {ltv:.1%} 超出 {config.COLLATERAL_LTV_WARN:.0%} 预警线")

    # 处置变现测算
    recovery_value = 0.0
    for detail in evaluated:
        if detail["eligible"]:
            recovery_value += detail["appraised_value"] * DISPOSAL_RECOVERY.get(
                detail["type"], 0.50
            )

    # 等级判定
    if prohibited_hits:
        level = "禁入"
        conclusion = "存在禁入押品，需剔除后重新评估缓释能力。"
    elif coverage >= config.COLLATERAL_COVERAGE_MIN and ltv <= config.COLLATERAL_LTV_WARN:
        level = "充足"
        conclusion = "抵质押物估值充分、抵押率可控，缓释能力良好。"
    elif coverage >= 1.0:
        level = "一般"
        conclusion = "抵质押物基本覆盖贷款，但安全边际偏薄，建议补充押品或下调额度。"
    else:
        level = "不足"
        conclusion = "抵质押物估值不足以覆盖贷款，缓释能力不足，需强化担保或拒贷。"

    logger.info(
        "押品评估：level=%s 合格估值=%.1f 覆盖率=%.1f%% 抵押率=%.1f%% 禁入=%d",
        level, eligible_value, coverage * 100, ltv * 100, len(prohibited_hits),
    )

    return {
        "items": evaluated,
        "total_count": len(evaluated),
        "registered_count": len(evaluated) - unregistered,
        "eligible_value": round(eligible_value, 2),
        "coverage_ratio": round(coverage, 4),
        "ltv": round(ltv, 4),
        "estimated_recovery": round(recovery_value, 2),
        "prohibited_hits": prohibited_hits,
        "level": level,
        "flags": flags,
        "conclusion": conclusion,
        "loan_amount": loan_amount,
    }
