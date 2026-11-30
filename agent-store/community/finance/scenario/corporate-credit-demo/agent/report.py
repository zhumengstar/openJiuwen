"""全链路可审计报告：尽调报告、审批意见书、放款凭证与溯源事件。

生成自包含 HTML（内联 CSS），供 dryrun 前端内嵌展示；同时提供纯文本审批
意见书与溯源 JSON，满足金融级审计「依据什么数据 → 得出什么结论 → 为何该额度」
的可解释要求。
"""

import html as html_module
import json
import re


def _esc(s):
    """HTML 转义。"""
    if s is None:
        return ""
    return html_module.escape(str(s), quote=False)


def markdown_to_html(text):
    """极简 Markdown → HTML（标题 / 加粗 / 换行）。"""
    if not text:
        return ""
    lines = []
    for line in text.split("\n"):
        if line.startswith("### "):
            lines.append(f"<h3>{_esc(line[4:])}</h3>")
        elif line.startswith("## "):
            lines.append(f"<h2>{_esc(line[3:])}</h2>")
        elif line.startswith("# "):
            lines.append(f"<h1>{_esc(line[2:])}</h1>")
        elif line.strip().startswith("- "):
            lines.append(f"<li>{_esc(line.strip()[2:])}</li>")
        else:
            # 加粗
            out = re.sub(r"\*\*(.+?)\*\*", r"<strong>\1</strong>", _esc(line))
            lines.append(out)
    return "<br>".join(lines)


def _risk_badge(risk_level):
    """风险等级 → 中文徽标。"""
    mapping = {
        "low": ("低风险", "#1b5e20", "#e8f5e9"),
        "medium": ("中风险", "#b26a00", "#fff3e0"),
        "high": ("高风险", "#b71c1c", "#fdecea"),
    }
    text, color, bg = mapping.get(risk_level, ("未知", "#555", "#eee"))
    return f'<span style="color:{color};background:{bg};padding:2px 10px;border-radius:12px;">{text}</span>'


def _suggested_amount_text(score_obj):
    """建议额度展示口径：命中一票否决/红线时为不适用，其余标注为模型测算值。"""
    if score_obj.get("suggested_amount_applicable") is False:
        model_value = score_obj.get("suggested_amount_model")
        suffix = f"（模型测算参考 {model_value:,.1f} 万元）" if model_value is not None else ""
        return f"不适用（命中一票否决/合规红线）{suffix}"
    value = score_obj.get("suggested_amount")
    if value is None:
        return "—"
    return f"{value:,.1f} 万元（模型测算，最终以审批意见为准）"


def _decision_badge(decision):
    mapping = {
        "approved": ("审批通过", "#1b5e20"),
        "approved_with_condition": ("附条件通过", "#b26a00"),
        "rejected": ("审批拒绝", "#b71c1c"),
        "manual": ("待人工决策", "#555"),
    }
    text, color = mapping.get(decision, ("未知", "#555"))
    return f'<span style="color:{color};font-weight:700;">{text}</span>'


def build_report_html(state, company):
    """生成单笔授信的全链路溯源 HTML 报告。"""
    result = state.result
    decision = result.get("decision", {}).get("decision", "manual")
    final_decision = state.human_decision or decision

    risk = result.get("risk", {})
    score_obj = risk.get("score_obj", {})
    score = score_obj.get("score", 0)
    model = score_obj.get("model", {})
    compliance = risk.get("compliance", {})
    dd = result.get("due_diligence", {})
    finance = result.get("finance", {})
    treasury = result.get("treasury", {})
    collateral = result.get("collateral", {})
    disbursement = result.get("disbursement", {})
    audit = result.get("audit", {})

    # 分维度评分表（五维口径，满分与《风险分级具体阈值规则》一致）
    breakdown_rows = ""
    for key, label, full in (
        ("qualification", "主体资质", 20),
        ("financial", "财务健康", 30),
        ("credit_judicial", "信用司法", 25),
        ("anti_fraud", "反欺诈", 15),
        ("compliance", "合规投向", 10),
    ):
        val = score_obj.get("breakdown", {}).get(key, 0)
        breakdown_rows += f"<tr><td>{label}（满分 {full}）</td><td>{val}</td></tr>"

    # 溯源事件表
    event_rows = ""
    for ev in state.events:
        data_text = _esc(json.dumps(ev.get("data"), ensure_ascii=False)) if ev.get("data") else ""
        event_rows += (
            f"<tr><td>{ev['seq']}</td><td>{_esc(ev['actor'])}</td>"
            f"<td>{_esc(ev['action'])}</td><td>{_esc(ev['detail'])}</td>"
            f"<td class='mono'>{data_text}</td></tr>"
        )

    voucher_html = ""
    if disbursement.get("disbursed"):
        v = disbursement["voucher"]
        liqu = v.get("liquidity", {})
        liqu_line = (
            f"<br>流动性风险：{_esc(liqu.get('level', ''))}（评分 {liqu.get('score', '')}）"
            if liqu else ""
        )
        warn_line = (
            f"<br><span style='color:#b71c1c;'>{_esc(v['liquidity_warning'])}</span>"
            if v.get("liquidity_warning") else ""
        )
        voucher_html = (
            f"<div class='voucher'><strong>放款凭证</strong><br>"
            f"企业：{_esc(v['company'])}<br>金额：{v['loan_amount']:,.1f} 万元"
            f"<br>状态：{_esc(v['status'])}{liqu_line}{warn_line}</div>"
        )

    audit_html = ""
    if audit.get("opinion"):
        consistency_note = (audit.get("consistency") or {}).get("note", "")
        audit_html = (
            f'<div class="card"><h2>合规审计意见</h2>'
            + (f'<div class="meta">一致性比对：{_esc(consistency_note)}</div>' if consistency_note else "")
            + f"{markdown_to_html(audit['opinion'])}</div>"
        )

    veto_html = ""
    veto_items = compliance.get("veto", []) or []
    if veto_items:
        rows = "".join(
            f"<li><strong>{_esc(item['rule'])}</strong>：{_esc(item['detail'])}</li>"
            for item in veto_items
        )
        veto_html = (
            '<div class="card veto"><h2>一票否决项</h2>'
            f"<ul class='veto-list'>{rows}</ul></div>"
        )

    treasury_html = ""
    pricing = treasury.get("pricing", {})
    liquidity = treasury.get("liquidity", {})
    if pricing or liquidity:
        term = pricing.get("loan_term_months", state.loan_term_months)
        cost_rows = ""
        for comp_key, comp_label in (
            ("funding", "资金成本"),
            ("operating", "运营成本"),
            ("capital", "资本成本"),
            ("expected_loss", "期望损失（PD×LGD）"),
            ("risk_spread", "非预期损失溢价"),
            ("liquidity", "期限流动性溢价"),
        ):
            val = pricing.get("cost_components", {}).get(comp_key, 0)
            cost_rows += f"<tr><td>{comp_label}</td><td>{val:.4%}</td></tr>"
        flags_html = "".join(f"<li>{_esc(f)}</li>" for f in (liquidity.get("flags", []) or []))
        treasury_html = (
            f'<div class="card"><h2>财务工作台：转移定价与流动性风险</h2>'
            f'<div class="meta">贷款期限：<strong>{term}</strong> 个月'
            f" &nbsp;|&nbsp; 评分卡等级：{_esc(pricing.get('risk_level', ''))}"
            f" &nbsp;|&nbsp; 违约概率：{pricing.get('pd', 0):.2%}</div>"
            f'<table><thead><tr><th>成本分项（年化）</th><th>利率</th></tr></thead><tbody>{cost_rows}</tbody></table>'
            f'<div class="meta" style="margin-top:8px;">转移定价（保本）：'
            f'<strong>{pricing.get("transfer_price", 0):.2%}</strong>'
            f" &nbsp;|&nbsp; 目标净利差：{pricing.get('target_spread', 0):.2%}"
            f" &nbsp;|&nbsp; 建议客户利率：<strong>{pricing.get('recommended_rate', 0):.2%}</strong>"
            f"（年利息 {pricing.get('annual_interest', 0):,.1f} 万元）</div>"
            f'<div class="meta" style="margin-top:10px;">放款流动性评估：<strong>{_esc(liquidity.get("level", ""))}</strong>'
            f"（评分 {liquidity.get('score', '')}） &nbsp;|&nbsp; 占流动性缓冲："
            f"{liquidity.get('concentration_ratio', 0):.1%}</div>"
            f"<div class='meta'>{_esc(liquidity.get('conclusion', ''))}</div>"
            + (f"<ul class='veto-list'>{flags_html}</ul>" if flags_html else "")
            + "</div>"
        )

    collateral_html = ""
    collateral_assessment = collateral.get("assessment", {})
    if collateral_assessment:
        item_rows = ""
        for it in collateral_assessment.get("items", []) or []:
            if it.get("prohibited"):
                mark = "禁入"
            elif it.get("eligible"):
                mark = "合格"
            else:
                mark = "未合格"
            item_rows += (
                f"<tr><td>{_esc(it.get('type', ''))}</td><td>{_esc(it.get('description', ''))}</td>"
                f"<td>{it.get('declared_value', 0):,.0f}</td><td>{it.get('haircut', 0):.0%}</td>"
                f"<td>{it.get('appraised_value', 0):,.0f}</td>"
                f"<td>{_esc(it.get('registration_status', ''))}</td><td>{_esc(mark)}</td></tr>"
            )
        coll_flags_html = "".join(
            f"<li>{_esc(f)}</li>" for f in (collateral_assessment.get("flags", []) or [])
        )
        opinion_html = ""
        if collateral.get("opinion"):
            opinion_html = (
                f"<div class='meta' style='margin-top:8px;'>"
                f"{markdown_to_html(collateral.get('opinion', ''))}</div>"
            )
        collateral_html = (
            f'<div class="card"><h2>抵质押物风险管理</h2>'
            f'<div class="meta">押品等级：<strong>{_esc(collateral_assessment.get("level", ""))}</strong>'
            f" &nbsp;|&nbsp; 合格押品估值：{collateral_assessment.get('eligible_value', 0):,.1f} 万元"
            f" &nbsp;|&nbsp; 覆盖率（估值/贷款）：{collateral_assessment.get('coverage_ratio', 0):.1%}"
            f" &nbsp;|&nbsp; 综合抵押率（贷款/估值）：{collateral_assessment.get('ltv', 0):.1%}"
            f" &nbsp;|&nbsp; 预计处置回收：{collateral_assessment.get('estimated_recovery', 0):,.1f} 万元</div>"
            f'<table><thead><tr><th>类型</th><th>描述</th><th>申报价值（万元）</th><th>折扣</th>'
            f'<th>可采信估值（万元）</th><th>登记状态</th><th>结论</th></tr></thead><tbody>{item_rows}</tbody></table>'
            f'<div class="meta" style="margin-top:8px;">{_esc(collateral_assessment.get("conclusion", ""))}</div>'
            + (f"<ul class='veto-list'>{coll_flags_html}</ul>" if coll_flags_html else "")
            + opinion_html
            + "</div>"
        )

    return f"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<title>对公信贷审批报告 - {_esc(state.company_name)}</title>
<style>
  body {{
    font-family: 'Segoe UI','Microsoft YaHei',sans-serif;
    background:#eef1f4; color:#222; margin:0; padding:20px;
  }}
  .wrap {{ max-width:1100px; margin:0 auto; }}
  .card {{
    background:#fff; border-radius:10px; padding:20px 24px;
    margin-bottom:16px; box-shadow:0 1px 3px rgba(0,0,0,.08);
  }}
  h1 {{ margin:0 0 8px; font-size:22px; }}
  h2 {{ font-size:16px; border-left:4px solid #1565c0; padding-left:10px; margin:0 0 12px; }}
  .meta {{ color:#666; font-size:13px; margin-bottom:6px; }}
  table {{ border-collapse:collapse; width:100%; font-size:13px; }}
  th, td {{ border:1px solid #dde3ea; padding:6px 10px; text-align:left; }}
  th {{ background:#e3f2fd; }}
  .mono {{ font-family:Consolas,monospace; font-size:11px; word-break:break-all; }}
  .voucher {{ background:#e8f5e9; border:1px solid #a5d6a7; border-radius:8px; padding:12px 16px; }}
  .veto {{ border-left:4px solid #c62828; }}
  .veto-list {{ margin:0; padding-left:20px; color:#b71c1c; }}
  .event-list {{ max-height:420px; overflow:auto; }}
</style>
</head>
<body>
<div class="wrap">
  <div class="card">
    <h1>{_esc(state.company_name)} · 授信审批报告</h1>
    <div class="meta">申请金额：{state.loan_amount:,.1f} 万元 &nbsp;|&nbsp; 用途：{_esc(state.loan_purpose)}</div>
    <div class="meta">业务风险等级：{_risk_badge(state.risk_level)} &nbsp;|&nbsp; 信用评分：<strong>{score}</strong> 分</div>
    <div class="meta">审批结论：{_decision_badge(final_decision)}</div>
  </div>

  <div class="card">
    <h2>信用评分明细</h2>
    <table><thead><tr><th>维度</th><th>得分</th></tr></thead>
    <tbody>{breakdown_rows}</tbody></table>
    <div class="meta" style="margin-top:8px;">
      综合评分：{score} 分 &nbsp;|&nbsp; 模型测算建议额度：{_suggested_amount_text(score_obj)}
    </div>
  </div>

  <div class="card">
    <h2>数据驱动违约模型（Logistic 评分卡）</h2>
    <div class="meta">
      违约概率：<strong>{model.get('pd', 0):.2%}</strong>
      &nbsp;|&nbsp; 风险评分：<strong>{model.get('score', 0):,.1f}</strong>（300~900）
      &nbsp;|&nbsp; 评分卡等级：<strong>{_esc(model.get('risk_level', ''))}</strong>
    </div>
    <div class="meta">评分卡刻度：基准分 600 · 基准好坏比 50:1 · PDO 50（评分越高违约概率越低）</div>
  </div>

  {veto_html}

  <div class="card">
    <h2>尽职调查报告</h2>
    {markdown_to_html(dd.get('report', ''))}
  </div>

  <div class="card">
    <h2>风控评审意见</h2>
    {markdown_to_html(risk.get('opinion', ''))}
  </div>

  <div class="card">
    <h2>财务审核意见</h2>
    <p>{_esc(finance.get('conclusion', ''))}</p>
  </div>

  {treasury_html}

  {collateral_html}

  {audit_html}

  {voucher_html}

  <div class="card">
    <h2>全链路溯源</h2>
    <div class="event-list">
      <table><thead><tr><th>#</th><th>智能体</th><th>动作</th><th>说明</th><th>数据</th></tr></thead>
      <tbody>{event_rows}</tbody></table>
    </div>
  </div>
</div>
</body>
</html>"""


def build_approval_letter(state, company):
    """生成审批意见书（纯文本，供人工审阅与归档）。"""
    result = state.result
    score_obj = result.get("risk", {}).get("score_obj", {})
    model = score_obj.get("model", {})
    compliance = result.get("risk", {}).get("compliance", {})
    treasury = result.get("treasury", {})
    pricing = treasury.get("pricing", {})
    liquidity = treasury.get("liquidity", {})
    collateral_assessment = result.get("collateral", {}).get("assessment", {})
    decision = state.human_decision or result.get("decision", {}).get("decision", "manual")
    risk_text = {"low": "低风险", "medium": "中风险", "high": "高风险"}.get(state.risk_level, "未知")

    lines = [
        "=" * 46,
        f"对公授信审批意见书",
        "=" * 46,
        f"企业名称：{state.company_name}",
        f"申请金额：{state.loan_amount:,.1f} 万元",
        f"贷款期限：{state.loan_term_months} 个月",
        f"贷款用途：{state.loan_purpose}",
        f"信用评分：{score_obj.get('score', 0)} 分",
        f"业务风险等级：{risk_text}",
        f"违约概率：{model.get('pd', 0):.2%}（评分卡 {model.get('score', 0):,.1f} · {model.get('risk_level', '')}）",
        f"模型测算建议额度：{_suggested_amount_text(score_obj)}",
        f"合规红线：{'；'.join(compliance.get('red_lines', [])) or '无'}",
    ]
    if pricing:
        lines.append(
            f"转移定价：保本利率 {pricing.get('transfer_price', 0):.2%}，"
            f"建议客户利率 {pricing.get('recommended_rate', 0):.2%}"
        )
    if liquidity:
        lines.append(
            f"流动性风险：{liquidity.get('level', '')}（评分 {liquidity.get('score', '')}）"
        )
    if collateral_assessment:
        lines.append(
            f"抵质押物：{collateral_assessment.get('level', '')}，"
            f"覆盖率 {collateral_assessment.get('coverage_ratio', 0):.1%}，"
            f"综合抵押率 {collateral_assessment.get('ltv', 0):.1%}"
        )
    lines += [
        f"审批结论：{decision}",
        "=" * 46,
    ]
    return "\n".join(lines)
