# -*- coding: utf-8 -*-
"""主Agent/九子Agent/14 Skills 稳定注册表（REQ-0007/0011，规格§4）。"""

MAIN_AGENT = {
    "id": "main",
    "name": "pba-main-agent",
    "role": "入口、计划、预算、合并、冲突升级、交付",
}

SUBAGENTS = [
    {"id": "SA01", "name": "client-profile-agent", "title": "客户画像与适当性",
        "skills": ["client-information-completeness", "private-bank-suitability-check"]},
    {"id": "SA02", "name": "holdings-data-agent", "title": "持仓穿透与数据质量", "skills": ["portfolio-holdings-lookthrough"]},
    {"id": "SA03", "name": "cma-agent", "title": "资本市场假设", "skills": ["capital-market-assumption-selection"]},
    {"id": "SA04", "name": "saa-agent", "title": "战略配置",
        "skills": ["strategic-asset-allocation", "goal-attainment-simulation"]},
    {"id": "SA05", "name": "alternative-valuation-agent", "title": "另类估值",
        "skills": ["alternative-asset-data-quality", "alternative-asset-valuation"]},
    {"id": "SA06", "name": "liquidity-agent", "title": "流动性",
        "skills": ["liquidity-cashflow-stress", "liquidity-alert-triage"]},
    {"id": "SA07", "name": "product-mapping-agent", "title": "产品资格映射", "skills": ["product-eligibility-mapping"]},
    {"id": "SA08", "name": "compliance-challenger-agent", "title": "合规挑战",
        "skills": ["private-bank-suitability-check", "compliance-precheck"]},
    {"id": "SA09", "name": "evidence-report-agent", "title": "证据与投委会报告",
        "skills": ["evidence-pack-generation", "investment-committee-memo"]},
]

SKILLS = [
    {"name": "client-information-completeness", "s01": True, "agent": "SA01", "desc": "资料清单、缺失/冲突及补充问题"},
    {"name": "private-bank-suitability-check", "agent": "SA01/SA08", "desc": "风险匹配、资格、期限与集中度校验"},
    {"name": "portfolio-holdings-lookthrough", "agent": "SA02", "desc": "可追溯底层敞口、重复/集中度"},
    {"name": "capital-market-assumption-selection", "agent": "SA03", "desc": "选取批准CMA/情景及依据"},
    {"name": "strategic-asset-allocation", "agent": "SA04", "desc": "约束优化并解释可行域/成本"},
    {"name": "goal-attainment-simulation", "agent": "SA04", "desc": "多期路径模拟、概率和敏感性"},
    {"name": "alternative-asset-data-quality", "agent": "SA05", "desc": "陈旧NAV、缺现金流、条款不完整识别"},
    {"name": "alternative-asset-valuation", "agent": "SA05", "desc": "方法适配、调和/区间与分歧"},
    {"name": "liquidity-cashflow-stress", "agent": "SA06", "desc": "时间轴现金流、压力、缺口"},
    {"name": "liquidity-alert-triage", "agent": "SA06", "desc": "分级、根因、负责人、处置建议"},
    {"name": "product-eligibility-mapping", "agent": "SA07", "desc": "批准产品映射与不可售原因"},
    {"name": "compliance-precheck", "agent": "SA08", "desc": "规则与证据预检查、阻断/升级"},
    {"name": "evidence-pack-generation", "agent": "SA09", "desc": "输入/版本/数值/事件/审核/局限汇总"},
    {"name": "investment-committee-memo", "agent": "SA09", "desc": "投委会备忘录、选项和待决项"},
]

AGENTS = {"main": MAIN_AGENT, "subagents": SUBAGENTS}

if len(SUBAGENTS) != 9:
    raise RuntimeError(f"SUBAGENTS 数量应为 9，当前 {len(SUBAGENTS)}")
if len(SKILLS) != 14:
    raise RuntimeError(f"SKILLS 数量应为 14，当前 {len(SKILLS)}")

# FEAT-20261029-55 L6：Skill 物理归属（按子代理分组）。
# 每个 Skill 目录放在 ``skills/<归属>/<skill-name>/``；被多个子代理共用的
# Skill 放 ``skills/shared/``（如 private-bank-suitability-check 由 SA01/SA08 共用）。
# 归属只影响磁盘布局与子代理可见范围，不改变 Skill 名称本身。
_SHARED_SKILLS: tuple[str, ...] = tuple(
    sorted(
        {
            name
            for name in {sk for sa in SUBAGENTS for sk in sa["skills"]}
            if sum(name in sa["skills"] for sa in SUBAGENTS) > 1
        }
    )
)
_SKILL_HOME: dict[str, str] = {
    name: ("shared" if name in _SHARED_SKILLS else next(sa["id"] for sa in SUBAGENTS if name in sa["skills"]))
    for name in {sk for sa in SUBAGENTS for sk in sa["skills"]}
}


def shared_skill_names() -> list[str]:
    """被多个子代理共用的 Skill 名（物理位于 ``skills/shared/``）。"""
    return list(_SHARED_SKILLS)


def skill_home(name: str) -> str:
    """Skill 的物理归属目录名：共用 Skill → ``shared``，否则其唯一子代理 ID。"""
    try:
        return _SKILL_HOME[name]
    except KeyError as exc:  # pragma: no cover - 注册表内部一致性
        raise KeyError(f"Skill 未登记在任何子代理下：{name}") from exc


def subagent_skill_homes(sa_id: str) -> list[str]:
    """子代理加载所需的物理目录（自己的 + 需要时 shared），按加载顺序去重。"""
    homes = [sa_id]
    if any(skill_home(name) == "shared" for name in next(sa["skills"] for sa in SUBAGENTS if sa["id"] == sa_id)):
        homes.append("shared")
    return homes


if set(_SKILL_HOME) != {s["name"] for s in SKILLS}:
    raise RuntimeError("SKILLS 与 SUBAGENTS.skills 不一致")
if _SHARED_SKILLS != ("private-bank-suitability-check",):
    raise RuntimeError(f"共享 Skill 清单异常：{_SHARED_SKILLS}")
