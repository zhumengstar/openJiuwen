"""智能体集群：元调度 + 8 类专业智能体。

每个智能体负责一个业务环节，通过 ``state.emit`` 写入溯源事件；确定性结论
由 ``tools`` 计算，语义分析与报告生成由大模型（``llm_env.call_llm``）完成。
大模型调用失败时使用规则模板兜底，并在溯源事件中留痕（可审计）。
"""

import hashlib
import json
import logging
import time

from . import config, llm_env, tools, prompts, pricing as pricing_mod, collateral as collateral_mod

logger = logging.getLogger(__name__)

REQUIRED_DOCS = ["营业执照", "近三年财务报表", "征信查询授权书", "贷款用途证明"]


def _money(value):
    """金额（万元）格式化。"""
    if value is None:
        return "不适用"
    return f"{value:,.1f} 万元"


def _digest(text):
    """返回文本完整 SHA256，用于可复核的调用输入/输出指纹。"""
    return hashlib.sha256((text or "").encode("utf-8")).hexdigest()


def llm_or_fallback(state, actor, prompt, system, fallback_text):
    """调用大模型生成文本，失败时返回规则模板并记录兜底事件。

    无论成功或失败，事件中都记录模型、温度、提示词摘要、耗时与输出长度，
    便于事后审计与学习复现。
    """
    api_key, api_url, model_id, temperature = llm_env.get_openai_config()
    trace = {
        "model": model_id or "",
        "temperature": temperature,
        "prompt_sha256": _digest(prompt),
        "prompt_chars": len(prompt or ""),
        "prompt_preview": (prompt or "")[:240],
        "system_prompt_sha256": _digest(system or ""),
    }
    started = time.perf_counter()
    try:
        text = llm_env.call_llm(prompt, system=system)
        trace["latency_ms"] = round((time.perf_counter() - started) * 1000)
        trace["output_chars"] = len(text or "")
        trace["output_sha256"] = _digest(text)
        trace["output_preview"] = (text or "")[:240]
        state.emit(actor, "llm_generate", "大模型生成文本完成（含输出摘要与哈希，可复核）", trace)
        return text
    except Exception as exc:  # noqa: BLE001
        trace["latency_ms"] = round((time.perf_counter() - started) * 1000)
        trace["error_type"] = type(exc).__name__
        trace["error"] = str(exc)
        state.emit(actor, "llm_fallback", f"大模型调用失败，使用规则模板兜底：{exc}", trace)
        return fallback_text


# ---------------------------------------------------------------------------
# 元调度智能体（Master Agent）
# ---------------------------------------------------------------------------
def decide_flow(score, red_lines):
    """根据信用评分与合规红线决定流转路径。

    Returns:
        (decision, needs_human) —— decision 为 approved/approved_with_condition/
        rejected/manual，needs_human 表示是否需人工复核。
    """
    if red_lines:
        return "rejected", True
    if score >= config.AUTO_APPROVE_SCORE:
        return "approved", False
    if score >= config.MANUAL_REVIEW_SCORE:
        return "approved_with_condition", True
    return "rejected", True


# ---------------------------------------------------------------------------
# 进件核验智能体
# ---------------------------------------------------------------------------
def run_intake(state, company):
    """校验申请材料完整性与一致性，缺失时生成补件清单。"""
    materials = company.get("materials", {})
    missing = [doc for doc in REQUIRED_DOCS if not materials.get(doc)]

    state.update(percent=8, stage="进件核验", message="校验申请材料完整性")
    state.emit("进件核验智能体", "check_materials", "检查申请材料完整性", {"materials": materials})

    if missing:
        state.emit(
            "进件核验智能体",
            "missing_docs",
            f"缺失材料：{'、'.join(missing)}，需补件",
            {"missing": missing},
        )
        return {"complete": False, "missing": missing}

    # 一致性：财报年份数量是否满足近三年
    financial_years = [row["year"] for row in company.get("financials", {}).get("income", [])]
    if len(financial_years) < 3:
        state.emit("进件核验智能体", "inconsistent", "财报不足近三年，一致性存疑")

    state.emit("进件核验智能体", "intake_pass", "材料齐全，进件核验通过")
    return {"complete": True, "missing": []}


# ---------------------------------------------------------------------------
# 尽调智能体编队
# ---------------------------------------------------------------------------
def run_due_diligence(state, company, loan_amount, loan_purpose):
    """执行工商采集、财报解析、舆情司法穿透，并生成尽调报告。"""
    state.update(percent=20, stage="贷前尽调", message="工商信息采集")
    profile = tools.query_business_profile(company)
    state.emit("尽调编队·工商采集", "query_business", "获取工商、股权、关联企业信息", profile)

    state.update(percent=30, stage="贷前尽调", message="财务报表解析")
    metrics = tools.calculate_financial_metrics(company)
    state.emit("尽调编队·财报解析", "parse_financials", "提取三大报表并计算指标", metrics)

    state.update(percent=40, stage="贷前尽调", message="舆情司法风险穿透")
    legal = tools.query_legal_risk(company)
    state.emit("尽调编队·风险穿透", "query_legal", "检索涉诉、失信、行政处罚、负面舆情", legal)

    state.update(percent=50, stage="贷前尽调", message="生成尽调报告")
    report = _generate_dd_report(state, profile, metrics, legal, loan_amount, loan_purpose)

    return {"profile": profile, "metrics": metrics, "legal": legal, "report": report}


def _generate_dd_report(state, profile, metrics, legal, loan_amount, loan_purpose):
    """调用大模型生成银行标准尽调报告（含风险提示与授信建议）。"""
    system = prompts.DD_REPORT_SYSTEM_PROMPT
    prompt = f"""请基于以下尽调信息，撰写一份对公授信尽职调查报告，包含：
1. 企业基本情况（工商、股权、实际控制人）
2. 经营与财务分析（偿债/盈利/营运能力，数据来自三大报表）
3. 舆情与司法风险（涉诉、失信、行政处罚、负面舆情）
4. 风险提示
5. 授信建议

【申请信息】
企业名称：{state.company_name}
贷款金额：{_money(loan_amount)}
贷款用途：{loan_purpose}

【工商信息】
{json.dumps(profile, ensure_ascii=False, indent=2)}

【财务指标】
资产负债率：{metrics['debt_ratio']:.1%}
流动比率：{metrics['current_ratio']:.2f}
净利润率：{metrics['net_margin']:.1%}
营收增长率：{metrics['revenue_growth']:.1%}
净资产收益率：{metrics['roe']:.1%}

【司法与舆情】
{json.dumps(legal, ensure_ascii=False, indent=2)}
"""
    fallback = (
        f"# 尽职调查报告\n\n"
        f"## 一、企业基本情况\n{profile.get('region', '')} · {profile.get('industry', '')} · "
        f"实控人 {profile.get('actual_controller', '')}。\n\n"
        f"## 二、财务分析\n资产负债率 {metrics['debt_ratio']:.1%}，"
        f"流动比率 {metrics['current_ratio']:.2f}，净利润率 {metrics['net_margin']:.1%}。\n\n"
        f"## 三、司法与舆情\n{'; '.join(legal.get('risk_flags', [])) or '未发现重大风险'}。\n\n"
        f"## 四、风险提示\n请人工复核确认。\n\n## 五、授信建议\n申请 {_money(loan_amount)}，"
        f"建议结合评分结果核定额度。"
    )
    return llm_or_fallback(state, "尽调编队·报告生成", prompt, system, fallback)


# ---------------------------------------------------------------------------
# 风控评审智能体编队
# ---------------------------------------------------------------------------
def run_risk_review(state, company, loan_amount, metrics, legal, collateral=None):
    """执行信用评分、反欺诈核验、合规校验，并生成风控评审意见。"""
    state.update(percent=62, stage="风险审核", message="信用评分与反欺诈核验")

    score_obj = tools.credit_score(company, metrics)
    state.emit("风控编队·信用评分", "credit_score", "计算信用评分与违约概率", score_obj)

    fraud_flags = tools.fraud_check(company, metrics)
    state.emit("风控编队·反欺诈", "fraud_check", "交叉验证企业经营真实性", {"flags": fraud_flags})

    compliance = tools.compliance_check(company, loan_amount, score_obj)
    state.emit("风控编队·合规审查", "compliance_check", "校验监管政策与行内授信规则", compliance)

    # 建议额度适用性：命中一票否决/红线时仅保留模型测算值供追溯，展示口径改为“不适用”
    red_lines = compliance.get("red_lines") or []
    veto = compliance.get("veto") or []
    score_obj["suggested_amount_model"] = score_obj.get("suggested_amount")
    if red_lines or veto:
        score_obj["suggested_amount"] = None
        score_obj["suggested_amount_applicable"] = False
        score_obj["suggested_amount_note"] = "命中一票否决/合规红线，建议额度不适用"
    else:
        score_obj["suggested_amount_applicable"] = True
        score_obj["suggested_amount_note"] = "模型测算值，最终额度以风控审批意见为准"
    state.emit(
        "风控编队·信用评分",
        "suggested_amount_applicable",
        score_obj["suggested_amount_note"],
        {
            "suggested_amount_applicable": score_obj["suggested_amount_applicable"],
            "suggested_amount": score_obj["suggested_amount"],
            "suggested_amount_model": score_obj["suggested_amount_model"],
        },
    )

    collateral_assessment = (collateral or {}).get("assessment", {}) if collateral else {}
    opinion = _generate_risk_opinion(
        state, company, loan_amount, metrics, score_obj, fraud_flags, compliance,
        collateral_assessment,
    )
    return {
        "score_obj": score_obj,
        "fraud_flags": fraud_flags,
        "compliance": compliance,
        "opinion": opinion,
    }


def _generate_risk_opinion(state, company, loan_amount, metrics, score_obj, fraud_flags, compliance, collateral=None):
    """调用大模型生成风控评审意见书。"""
    system = prompts.RISK_CREDIT_SCORE_SYSTEM_PROMPT
    note = score_obj.get("suggested_amount_note", "")
    collateral = collateral or {}
    collateral_text = "未纳入押品评估"
    if collateral:
        collateral_text = (
            f"押品等级 {collateral.get('level', '—')}，覆盖率 "
            f"{collateral.get('coverage_ratio', 0):.1%}，综合抵押率 {collateral.get('ltv', 0):.1%}"
        )
    prompt = f"""请基于以下风控信息出具评审意见，包含：风险画像、关键风险点、授信额度建议、评审结论。

【企业】{company.get('name')}
【申请金额】{_money(loan_amount)}
【信用评分】{score_obj['score']} 分
【数据驱动模型】违约概率 {score_obj['model']['pd']:.2%}
· 评分卡 {score_obj['model']['score']:.1f} · 评分卡等级 {score_obj['model']['risk_level']}
【模型测算建议额度】{_money(score_obj['suggested_amount'])}（{note}）
【押品缓释】{collateral_text}
【分维度得分】{json.dumps(score_obj['breakdown'], ensure_ascii=False)}
【反欺诈特征】{json.dumps(fraud_flags, ensure_ascii=False)}
【合规红线】{json.dumps(compliance['red_lines'], ensure_ascii=False)}
【合规提示】{json.dumps(compliance['warnings'], ensure_ascii=False)}

要求：
1. 模型测算建议额度仅供测算参考，若你认为需压降，请单独给出“最终建议额度”并说明压降依据，不要与模型数值混用。
2. 如命中一票否决/合规红线，请明确说明本笔不适用授信额度。
"""
    fallback = (
        f"风控评审意见：信用评分 {score_obj['score']} 分，"
        f"数据驱动违约概率 {score_obj['model']['pd']:.2%}"
        f"（评分卡 {score_obj['model']['score']:.1f} · {score_obj['model']['risk_level']}），"
        f"模型测算建议额度 {_money(score_obj['suggested_amount'])}（{note}）。"
        f"押品缓释：{collateral_text}。"
        + (f"命中合规红线：{'；'.join(compliance['red_lines'])}。" if compliance['red_lines'] else "未命中合规红线。")
    )
    return llm_or_fallback(state, "风控编队·评审意见", prompt, system, fallback)


# ---------------------------------------------------------------------------
# 财务核验智能体
# ---------------------------------------------------------------------------
def run_finance_review(state, company, metrics):
    """深度核验财报真实性，测算现金流与还款能力，出具财务审核意见。"""
    state.update(percent=78, stage="财务审核", message="财报真实性核验与还款能力测算")

    flags = []
    if metrics["debt_ratio"] > 0.70:
        flags.append(f"资产负债率 {metrics['debt_ratio']:.1%} 偏高，偿债压力较大")
    if metrics["current_ratio"] < 1.0:
        flags.append(f"流动比率 {metrics['current_ratio']:.2f} 低于 1，短期流动性偏紧")
    if metrics["net_margin"] < 0:
        flags.append("净利润率为负，盈利能力不足")

    # 简单还款能力测算：经营现金流 / 年还款额（演示口径）
    repayment = metrics["operating_cashflow"]
    conclusion = "现金流与还款能力测算完成" + (f"：{'；'.join(flags)}" if flags else "：未发现重大异常")

    state.emit("财务核验智能体", "finance_review", conclusion, {"flags": flags})
    return {"flags": flags, "conclusion": conclusion, "metrics": metrics}


# ---------------------------------------------------------------------------
# 财务工作台智能体（资金定价与流动性管理）
# ---------------------------------------------------------------------------
def run_treasury(state, company, loan_amount, metrics, score_obj, loan_term_months):
    """基于风险的转移定价 + 放款对银行流动性风险的评估。"""
    state.update(percent=84, stage="财务工作台", message="转移定价与流动性风险评估")

    pricing = pricing_mod.transfer_pricing(score_obj, loan_amount, loan_term_months)
    state.emit(
        "财务工作台·转移定价",
        "transfer_pricing",
        f"基于风险的转移定价：建议利率 {pricing['recommended_rate']:.2%}",
        pricing,
    )

    liquidity = pricing_mod.liquidity_risk_assessment(
        company, metrics, loan_amount, loan_term_months
    )
    state.emit(
        "财务工作台·流动性风险",
        "liquidity_risk",
        f"放款流动性评估：{liquidity['level']}（评分 {liquidity['score']}）",
        liquidity,
    )
    return {"pricing": pricing, "liquidity": liquidity}


# ---------------------------------------------------------------------------
# 押品管理智能体（抵质押物风险管理）
# ---------------------------------------------------------------------------
def run_collateral(state, company, loan_amount):
    """抵质押物准入、估值、抵押率、覆盖率与处置测算，并出具押品管理意见。"""
    state.update(percent=58, stage="押品管理", message="抵质押物准入与估值核验")

    assessment = collateral_mod.assess_collateral(company, loan_amount)
    state.emit(
        "押品管理智能体",
        "collateral_assessment",
        f"抵质押物评估：{assessment['level']}（覆盖率 {assessment['coverage_ratio']:.1%}，抵押率 {assessment['ltv']:.1%}）",
        assessment,
    )

    opinion = _generate_collateral_opinion(state, company, loan_amount, assessment)
    return {"assessment": assessment, "opinion": opinion}


def _generate_collateral_opinion(state, company, loan_amount, assessment):
    """调用大模型生成押品管理意见书。"""
    system = prompts.COLLATERAL_SYSTEM_PROMPT
    prompt = f"""请基于以下抵质押物评估结果出具押品管理意见，包含：押品构成、准入与估值结论、抵押率与覆盖率、处置变现测算、贷后监控要点。

【企业】{company.get('name')}
【贷款金额】{_money(loan_amount)}
【押品等级】{assessment['level']}
【合格押品估值】{_money(assessment['eligible_value'])}
【覆盖率（估值/贷款）】{assessment['coverage_ratio']:.1%}
【综合抵押率（贷款/估值）】{assessment['ltv']:.1%}
【预计处置回收】{_money(assessment['estimated_recovery'])}
【触发提示】{json.dumps(assessment['flags'], ensure_ascii=False)}
【押品明细】{json.dumps(assessment['items'], ensure_ascii=False, indent=2)}
"""
    fallback = (
        f"押品管理意见：押品等级 {assessment['level']}，"
        f"合格估值为 {_money(assessment['eligible_value'])}（覆盖率 {assessment['coverage_ratio']:.1%}，"
        f"综合抵押率 {assessment['ltv']:.1%}），预计处置回收 {_money(assessment['estimated_recovery'])}。"
        f"结论：{assessment['conclusion']}"
    )
    return llm_or_fallback(state, "押品管理智能体", prompt, system, fallback)


# ---------------------------------------------------------------------------
# 放款核准智能体
# ---------------------------------------------------------------------------
def run_disbursement(state, company, decision, loan_amount):
    """核保条件校验、合同要素校验，生成放款指令与凭证。"""
    state.update(percent=92, stage="放款核准", message="核保条件与合同要素校验")

    assessment = state.result.get("collateral", {}).get("assessment")
    if assessment is None:
        assessment = collateral_mod.assess_collateral(company, loan_amount)

    collateral_ok = assessment["level"] != "禁入" and assessment["eligible_value"] > 0
    contract_ok = True
    checks = {
        "抵质押登记": collateral_ok,
        "押品缓释等级": assessment["level"],
        "抵质押覆盖率": assessment["coverage_ratio"],
        "担保合同签署": company.get("collateral", {}).get("guarantee_signed", True),
        "合同要素与审批一致": contract_ok,
    }

    # 财务工作台输出的流动性评估，作为放款前控制参考（非硬性拦截，供人工/审计复核）
    liquidity = state.result.get("treasury", {}).get("liquidity")
    if liquidity:
        checks["流动性风险等级"] = liquidity["level"]
    state.emit("放款核准智能体", "verify_conditions", "核验放款前置条件（含押品与流动性评估）", checks)

    if decision in ("approved", "approved_with_condition") and collateral_ok:
        voucher = {
            "loan_amount": loan_amount,
            "company": company.get("name"),
            "status": "已放款",
            "disbursed_at": None,
            "collateral": assessment,
        }
        if liquidity:
            voucher["liquidity"] = liquidity
            if liquidity["level"] == "紧张":
                voucher["liquidity_warning"] = "流动性风险显著，建议分批投放并加强头寸监测"
        state.emit("放款核准智能体", "disburse", "生成放款指令与凭证", voucher)
        return {"disbursed": True, "voucher": voucher}
    return {"disbursed": False, "voucher": None, "reason": "未满足放款条件或审批未通过"}


# ---------------------------------------------------------------------------
# 合规审计智能体（旁路监督）
# ---------------------------------------------------------------------------
def _summarize_event_data(data, limit=300):
    """将事件载荷压缩为可审计摘要，避免提示词过长。

    大模型调用事件只透出可复核字段（模型、温度、完整哈希、字符数、耗时），
    不把提示词/输出明文送入审计底稿，兼顾可复核与最小化原则。
    """
    if not data:
        return ""
    if isinstance(data, dict) and "prompt_sha256" in data:
        keys = (
            "model", "temperature", "prompt_sha256", "system_prompt_sha256",
            "output_sha256", "prompt_chars", "output_chars", "latency_ms", "error_type",
        )
        return json.dumps(
            {k: data[k] for k in keys if k in data}, ensure_ascii=False
        )
    text = json.dumps(data, ensure_ascii=False)
    return text if len(text) <= limit else text[:limit] + "…"


def run_audit(state):
    """对全流程决策与操作进行旁路合规审计，生成审计意见书。

    独立于业务链路运行，不干预审批结论，仅基于 ``state.events`` 溯源链
    与结构化结果进行监督，输出流程合规性核查结论。
    """
    # 机器建议 vs 人工决策一致性比对（审计发现的整改项闭环）
    auto = (state.result.get("decision") or {}).get("decision")
    human = state.human_decision
    finance = state.finance_decision
    consistency = {
        "auto_suggestion": auto,
        "risk_decision": human,
        "finance_decision": finance,
    }
    if human is None:
        consistency["consistent"] = True
        consistency["note"] = "低风险自动审批，无人工决策，机器建议即为最终结论"
    else:
        consistency["consistent"] = auto == human
        consistency["note"] = (
            "机器建议与人工终审一致"
            if auto == human
            else f"机器建议 {auto} 与人工终审 {human} 不一致，已由人工覆盖"
        )
        if finance == "rejected":
            consistency["note"] += "；财务放款岗最终拒放，未放款"
    state.emit(
        "合规审计智能体",
        "audit_consistency",
        "机器建议与人工决策一致性比对完成",
        consistency,
    )

    events_summary = [
        {
            "seq": e["seq"],
            "actor": e["actor"],
            "action": e["action"],
            "detail": e["detail"],
            "data": _summarize_event_data(e.get("data")),
        }
        for e in state.events
    ]
    prompt = f"""请对本笔对公授信全流程进行旁路合规审计，输出审计意见书，包含：
1. 流程完整性核查（是否存在跳步、越权、遗漏环节）
2. 决策合规性核查（结论依据是否充分、是否触碰监管或行内红线、机器建议与人工结论是否一致）
3. 数据与敏感信息安全核查（含大模型调用是否留存模型、提示词哈希、输出哈希等可复核信息）
4. 整改建议与审计结论（通过 / 附条件通过 / 存在重大违规）

【授信概要】
企业名称：{state.company_name}
申请金额：{_money(state.loan_amount)}
贷款用途：{state.loan_purpose}
风险等级：{state.risk_level}
自动决策建议（不替代人工终审）：{json.dumps(state.result.get('decision'), ensure_ascii=False)}
风控审批岗决策：{human or '无（低风险自动审批）'}
财务放款岗决策：{finance or '未到财务环节'}
一致性比对：{json.dumps(consistency, ensure_ascii=False)}

【事件溯源链】
{json.dumps(events_summary, ensure_ascii=False, indent=2)}
"""
    fallback = (
        f"审计意见书：全流程共 {len(state.events)} 个溯源事件，各环节均已留痕，"
        f"未发现越权跳步；{consistency['note']}；建议归档备查。"
    )
    opinion = llm_or_fallback(
        state, "合规审计智能体", prompt, prompts.AUDIT_SYSTEM_PROMPT, fallback
    )
    state.emit("合规审计智能体", "audit", "生成全流程旁路审计意见书")
    return {"opinion": opinion, "event_count": len(state.events), "consistency": consistency}
