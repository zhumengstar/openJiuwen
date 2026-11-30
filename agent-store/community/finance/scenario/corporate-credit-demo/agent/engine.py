"""对公信贷多智能体编排引擎（主入口）。

以「元调度 + 8 类专业智能体」协同，替代传统 BPM 固定流程：

    进件核验 → 贷前尽调 → 风控评审 → 财务审核 → 财务工作台（转移定价/流动性风险）
              → 押品管理（准入/估值/抵押率）→ 决策分流 → 放款核准

其中决策分流由元调度智能体根据信用评分与合规红线动态决定：
  - 低风险（评分 >= 80 且无红线）→ 自动审批放款
  - 中风险（50 <= 评分 < 80）→ 人工复核后放款
  - 高风险（评分 < 50 或命中红线）→ 强制人工终审

``run_credit_application`` 执行到需要人工时暂停（返回待复核状态），
由 ``finalize_application`` 应用人工决策后继续完成放款 / 拒绝。
"""

import logging

from . import config, report, swarm, tools
from .state import CreditState

logger = logging.getLogger(__name__)

# 风控审批岗 / 财务放款岗的可选人工决策枚举
VALID_DECISIONS = ("approved", "approved_with_condition", "rejected")


def _validate_decision(decision):
    """校验人工决策取值，不合法抛 ``ValueError``（保证决策枚举安全可控）。"""
    if not isinstance(decision, str) or decision not in VALID_DECISIONS:
        raise ValueError(
            f"决策取值非法：{decision!r}，须为 {', '.join(VALID_DECISIONS)} 之一"
        )


def load_company(name):
    """按名称加载模拟企业，找不到抛 ``ValueError``。"""
    companies = tools.load_companies()
    company = tools.find_company(companies, name)
    if company is None:
        raise ValueError(f"未在模拟数据集中找到企业：{name}")
    return company


def validate_application(company_name, loan_amount, loan_purpose, loan_term_months):
    """校验授信申请入参，不合法抛 ``ValueError``（保证入参安全可控）。"""
    if not isinstance(company_name, str) or not company_name.strip():
        raise ValueError("company_name 必须为非空字符串")
    if not isinstance(loan_purpose, str) or not loan_purpose.strip():
        raise ValueError("loan_purpose 必须为非空字符串")
    try:
        amount = float(loan_amount)
    except (TypeError, ValueError) as exc:
        raise ValueError("loan_amount 必须为数字（单位：万元）") from exc
    if amount < config.MIN_LOAN or amount > config.MAX_LOAN:
        raise ValueError(
            f"loan_amount 超出授信范围：须在 {config.MIN_LOAN}~{config.MAX_LOAN} 万元之间，"
            f"收到 {amount:g}"
        )
    try:
        term = int(loan_term_months)
    except (TypeError, ValueError) as exc:
        raise ValueError("loan_term_months 必须为整数（单位：月）") from exc
    if term <= 0:
        raise ValueError("loan_term_months 必须为正整数（单位：月）")


def run_credit_application(
    company_name, loan_amount, loan_purpose, progress_cb=None,
    loan_term_months=config.DEFAULT_LOAN_TERM,
):
    """执行单户企业授信全链路，返回 ``CreditState``。

    Args:
        company_name: 企业名称（需命中 dataset/companies.json）。
        loan_amount: 申请金额（万元），须在 ``MIN_LOAN``~``MAX_LOAN`` 之间。
        loan_purpose: 贷款用途。
        progress_cb: 可选 ``callback(percent, stage, message)``。
        loan_term_months: 贷款期限（月），用于转移定价与流动性风险评估。

    Returns:
        CreditState —— 可能处于 ``done``（自动完成）或 ``pending_review``（待人工）。
    """
    validate_application(company_name, loan_amount, loan_purpose, loan_term_months)
    company = load_company(company_name)
    state = CreditState(company_name, loan_amount, loan_purpose, int(loan_term_months))
    swarm.run_review(state, company, loan_amount, loan_purpose, progress_cb)
    return state


def finalize_application(state, human_decision):
    """风控审批岗人工决策，返回更新后的 ``CreditState``。

    Args:
        state: 处于 ``pending_risk_review`` 的授信状态对象。
        human_decision: 风控决策，``approved`` / ``approved_with_condition`` / ``rejected``。

    Returns:
        - rejected → ``done``（风控拒绝，不入下一岗）；
        - approved / approved_with_condition → ``pending_finance_review``（流转财务放款岗）。
    """
    _validate_decision(human_decision)
    company = load_company(state.company_name)
    swarm.finalize_risk_review(state, company, human_decision)
    return state


def finalize_finance(state, finance_decision):
    """财务放款岗核验决策，完成放款 / 拒放，返回 ``done`` 的 ``CreditState``。

    Args:
        state: 处于 ``pending_finance_review`` 的授信状态对象。
        finance_decision: 财务决策，``approved`` / ``approved_with_condition`` / ``rejected``。
    """
    _validate_decision(finance_decision)
    company = load_company(state.company_name)
    swarm.finalize_finance_review(state, company, finance_decision)
    return state


def build_report(state):
    """为已完成授信生成完整报告（HTML + 审批意见书）。"""
    company = load_company(state.company_name)
    return {
        "html": report.build_report_html(state, company),
        "letter": report.build_approval_letter(state, company),
        "state": state.to_dict(),
    }


if __name__ == "__main__":
    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )
    demo_name = "示例精密制造有限公司"

    def _on_progress(percent, stage, message):
        logger.info("[%3d%%] %s - %s", percent, stage, message)

    final = run_credit_application(demo_name, 1000, "流动资金贷款", progress_cb=_on_progress)
    demo_company = load_company(demo_name)
    if final.status == "pending_risk_review":
        logger.warning("该申请触发风控人工审批，演示自动以「审批通过」完成。")
        final = finalize_application(final, "approved")
    if final.status == "pending_finance_review":
        logger.warning("该申请流转至财务放款核验，演示自动以「放款通过」完成。")
        final = finalize_finance(final, "approved")

    logger.info("%s", report.build_approval_letter(final, demo_company))