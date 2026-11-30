"""
智能调仓建议模块
基于个股CAPM分析 + 组合整体评估，输出差异化、可落地的调仓建议。
区分保守、稳健、进取三种优化策略。
"""

import logging
from dataclasses import dataclass, field

logger = logging.getLogger(__name__)


@dataclass
class RebalanceAdvice:
    """调仓建议"""

    diagnosis: str
    scenarios: list[dict]
    stock_analysis: list[dict]  # 个股分析详情
    stock_recommendations: list[dict]  # 个股级别的调仓建议
    strategy_conservative: list[str]
    strategy_moderate: list[str]
    strategy_aggressive: list[str]
    warnings: list[str] = field(default_factory=list)

    def to_dict(self) -> dict:
        return {
            "diagnosis": self.diagnosis,
            "scenarios": self.scenarios,
            "stock_analysis": self.stock_analysis,
            "stock_recommendations": self.stock_recommendations,
            "strategies": {
                "conservative": self.strategy_conservative,
                "moderate": self.strategy_moderate,
                "aggressive": self.strategy_aggressive,
            },
            "warnings": self.warnings,
        }


def generate_rebalance_advice(
    alpha_annual: float,
    beta: float,
    idiosyncratic_ratio: float,
    total_score: float = 50,
    stock_analysis: list[dict] | None = None,
) -> RebalanceAdvice:
    """
    三步分析法生成调仓建议：
      1. 个股逐一诊断（Alpha/Beta/风险贡献/波动）
      2. 组合层面诊断（评分/敞口/分散度）
      3. 综合输出个股操作建议 + 组合策略

    参数:
        alpha_annual: 组合年化 Alpha
        beta: 组合 Beta
        idiosyncratic_ratio: 非系统性风险占比
        total_score: 组合总分
        stock_analysis: 个股CAPM分析列表 [{"symbol","weight","alpha","beta",...}, ...]

    返回:
        RebalanceAdvice: 完整调仓建议
    """
    scenarios = []
    warnings = []
    cons = []
    mod = []
    aggr = []
    stock_diagnostics = []
    stock_recs = []

    stocks = stock_analysis or []

    # ================================================================
    # 第一步：个股逐一诊断
    # ================================================================
    if stocks:
        # 计算参考基准
        alphas_list = [s["alpha"] for s in stocks if "alpha" in s]
        betas_list = [s["beta"] for s in stocks if "beta" in s]
        avg_alpha = sum(alphas_list) / len(alphas_list) if alphas_list else 0
        avg_beta = sum(betas_list) / len(betas_list) if betas_list else 1.0
        total_risk_contrib = sum(s.get("risk_contribution", 0) for s in stocks if "risk_contribution" in s)

        for s in stocks:
            sym = s.get("symbol", "?")
            s_name = s.get("name", "")
            w = s.get("weight", 0)
            sa = s.get("alpha", 0)
            sb = s.get("beta", 1)
            sr2 = s.get("r_squared", 0)
            s_idio = s.get("idio_vol", 0)
            s_total = s.get("total_vol", 0)
            s_risk = s.get("risk_contribution", 0)
            has_err = "error" in s

            if has_err:
                stock_diagnostics.append(
                    {
                        "symbol": sym,
                        "weight": w,
                        "diagnosis": "数据不足",
                        "detail": f"无法获取{sym}的有效收益率数据，建议检查数据源或替换标的。",
                    }
                )
                stock_recs.append(
                    {
                        "symbol": sym,
                        "weight": w,
                        "action": "检查数据",
                        "reason": "数据缺失",
                        "suggestion": "确认数据源可用或替换为流动性更好的同类标的",
                    }
                )
                continue

            # 风险贡献占比
            risk_pct = (s_risk / total_risk_contrib * 100) if total_risk_contrib > 0 else 0

            # --- 诊断逻辑 ---
            issues = []
            score_flag = "normal"

            # Alpha 诊断
            if sa > 0.03:
                alpha_diag = "优秀"
            elif sa > 0:
                alpha_diag = "一般"
            elif sa > -0.03:
                alpha_diag = "偏弱"
            else:
                alpha_diag = "差"
                issues.append("Alpha显著为负，持续拖累组合收益")
                score_flag = "warn"

            # Beta 诊断
            if sb > 1.5:
                beta_diag = "极高"
                issues.append(f"Beta={sb:.2f}偏高，放大市场波动")
                score_flag = "warn"
            elif sb > 1.2:
                beta_diag = "偏高"
            elif sb >= 0.8:
                beta_diag = "适中"
            elif sb >= 0.5:
                beta_diag = "偏低"
                if sa <= 0:
                    issues.append("Beta偏低且无正向Alpha，弹性与收益双弱")
                    score_flag = "warn"
            else:
                beta_diag = "极低"
                issues.append("Beta极低，几乎不跟随市场，可能选错基准")

            # 特质风险诊断
            if s_idio > 0.50:
                issues.append(f"年化特质波动 {s_idio:.1%}，个股风险极高")
                score_flag = "warn"
            elif s_idio > 0.35:
                issues.append(f"年化特质波动 {s_idio:.1%} 偏高")

            # R² 诊断
            if sr2 < 0.2:
                issues.append(f"R²仅{sr2:.1%}，与基准严重脱节")

            # 权重诊断
            if w > 0.25:
                issues.append(f"权重 {w:.0%} 过度集中")
                score_flag = "warn"
            elif w > 0.15:
                issues.append(f"权重 {w:.0%} 偏高")

            # 风险贡献 vs 权重
            if risk_pct > w * 100 * 1.5:
                issues.append(f"风险贡献 {risk_pct:.1f}% 远超权重 {w:.1%}，性价比低")
                score_flag = "warn"

            stock_diagnostics.append(
                {
                    "symbol": sym,
                    "weight": round(w, 4),
                    "alpha": round(sa, 4),
                    "beta": round(sb, 4),
                    "r_squared": round(sr2, 4),
                    "idio_vol": round(s_idio, 4),
                    "total_vol": round(s_total, 4),
                    "risk_contribution_pct": round(risk_pct, 1),
                    "alpha_level": alpha_diag,
                    "beta_level": beta_diag,
                    "issues": issues,
                    "flag": score_flag,
                }
            )

            # --- 个股操作建议 ---
            if score_flag == "warn":
                if sa < -0.01 and sb > 1.2:
                    stock_recs.append(
                        {
                            "symbol": sym,
                            "weight": round(w, 4),
                            "action": "建议减仓或替换",
                            "reason": f"Alpha={sa:.2%}且Beta={sb:.2f}，高风险低回报",
                            "suggestion": (
                                f"将该股权重从 {w:.0%} 降至 {max(0, w - 0.05):.0%} 以下，"
                                f"替换为同行业低Beta（<1.0）且Alpha为正的标的"
                            ),
                        }
                    )
                elif sa < -0.01:
                    stock_recs.append(
                        {
                            "symbol": sym,
                            "weight": round(w, 4),
                            "action": "建议减仓",
                            "reason": f"Alpha={sa:.2%}持续为负",
                            "suggestion": (f"降低权重或替换为Alpha正向的同行业标的，如无合适替代可转配行业ETF"),
                        }
                    )
                elif sb > 1.5:
                    stock_recs.append(
                        {
                            "symbol": sym,
                            "weight": round(w, 4),
                            "action": "控制风险敞口",
                            "reason": f"Beta={sb:.2f}过高",
                            "suggestion": (f"如继续持有，建议以期权对冲尾部风险，或换仓至Beta 1.0-1.2的同类标的"),
                        }
                    )
                elif risk_pct > w * 100 * 1.5:
                    stock_recs.append(
                        {
                            "symbol": sym,
                            "weight": round(w, 4),
                            "action": "风险收益比优化",
                            "reason": f"风险贡献({risk_pct:.1f}%)远超权重({w:.0%})",
                            "suggestion": (f"该股风险调整后收益不佳，建议降低配置比例"),
                        }
                    )
                else:
                    stock_recs.append(
                        {
                            "symbol": sym,
                            "weight": round(w, 4),
                            "action": "关注",
                            "reason": f"存在{len(issues)}个风险信号",
                            "suggestion": "持续监控上述问题指标，设定止损/止盈条件",
                        }
                    )
            else:
                risk_note = ""
                if sb > 1.2:
                    risk_note = "（注意Beta偏高，市场下跌时回撤会放大）"
                elif s_idio > 0.35:
                    risk_note = "（注意特质波动偏高，个股风险较大）"
                stock_recs.append(
                    {
                        "symbol": sym,
                        "name": s_name,
                        "weight": round(w, 4),
                        "action": "持有",
                        "reason": (f"Alpha={sa:.2%}, Beta={sb:.2f}{'，指标正常' if sa > 0 else '，Beta合理'}"),
                        "suggestion": (
                            f"风险收益特征在可接受范围内{risk_note}。"
                            f"此为基于60日历史K线的CAPM评估，"
                            f"与你个人持仓成本无关——若Beta偏高，"
                            f"即使持仓盈利也需关注回撤风险。"
                        ),
                    }
                )

    # ================================================================
    # 第二步：组合层面诊断
    # ================================================================
    # 场景1: Alpha为负、Beta偏高
    if alpha_annual < -0.005 and beta > 1.2:
        scenarios.append(
            {
                "type": "high_risk_low_return",
                "title": "组合层面：高风险低收益",
                "description": (f"组合Beta={beta:.2f}偏高但Alpha={alpha_annual:.2%}为负，高波动未带来对应超额收益。"),
                "score_impact": "严重",
            }
        )
        cons.append("优先处理上述标记为「建议减仓或替换」的个股，降低组合整体风险敞口")
        cons.append(f"将组合目标Beta从 {beta:.2f} 压缩至1.0以下")
        mod.append("保留30%-40%高确信度仓位，其余切换至低波动正Alpha标的")
        aggr.append("保留高Beta核心仓位，以期权或反向ETF对冲系统性风险")

    # 场景2: Alpha为正、Beta偏低
    elif alpha_annual > 0.005 and beta < 0.8:
        scenarios.append(
            {
                "type": "low_beta_positive_alpha",
                "title": "组合层面：防御过强，弹性不足",
                "description": (f"组合Beta={beta:.2f}偏低，虽然Alpha为正但市场上涨时收益捕捉不足。"),
                "score_impact": "中等",
            }
        )
        cons.append("增持Beta 0.8-1.2区间的优质标的，在保持正Alpha的同时提升市场参与度")
        mod.append("增持20%-30%高质量成长股（Beta 1.0-1.3），提升收益弹性")
        aggr.append("以当前正Alpha能力为锚，适当运用杠杆工具撬动更高收益")

    # 场景3: 非系统性风险过高
    if idiosyncratic_ratio > 0.5:
        scenarios.append(
            {
                "type": "high_idiosyncratic_risk",
                "title": "组合层面：个股集中度风险突出",
                "description": (f"非系统性风险占比{idiosyncratic_ratio:.1%}，组合过度依赖少数个股，缺乏有效分散。"),
                "score_impact": "严重",
            }
        )
        cons.append("降低单只权重超10%的标的，增持至15-20只覆盖5+行业板块")
        mod.append("按行业中性原则重建组合，引入宽基指数ETF作为底仓（30%-40%）")
        aggr.append("保留2-3只高确信核心标的（单只<15%），其余分散化")

    # 场景4: R²过低（从个股R²均值推断）
    avg_r2 = None
    if stocks:
        r2_vals = [s.get("r_squared", 0) for s in stocks if "r_squared" in s]
        avg_r2 = sum(r2_vals) / len(r2_vals) if r2_vals else None
    if avg_r2 is not None and avg_r2 < 0.3:
        scenarios.append(
            {
                "type": "low_r_squared",
                "title": "组合层面：风格偏离严重",
                "description": f"个股R²均值仅{avg_r2:.1%}，组合收益几乎不能被基准解释。",
                "score_impact": "中等",
            }
        )
        warnings.append("组合走势与基准严重脱节，请确认是否为有意的风格偏离")
        cons.append("校准持仓风格，确保与投资目标一致")
        mod.append("明确风格定位（价值/成长/均衡），按匹配的风格基准重新评估")

    # 场景5: 综合评分过低
    if total_score < 60 and not scenarios:
        scenarios.append(
            {
                "type": "overall_poor",
                "title": "组合层面：整体表现不佳",
                "description": f"综合评分{total_score}/100，风险收益特征不理想。",
                "score_impact": "严重",
            }
        )
        cons.append("建议以宽基指数ETF替代当前组合，获取市场平均收益后逐步优化")
        mod.append("保留30%现有仓位，70%指数化，验证选股能力后再调整")

    # 场景6: 优质组合微调
    if total_score >= 80:
        scenarios.append(
            {
                "type": "fine_tuning",
                "title": "组合层面：优质组合微调",
                "description": "组合整体质量优秀，可针对上述个股级别的风险信号进行局部优化。",
                "score_impact": "轻微",
            }
        )

    # --- 通用组合警告 ---
    if 0 < alpha_annual < 0.01:
        warnings.append("组合Alpha虽正但数值较小，超额收益的可持续性需更多数据验证")
    if abs(beta - 1.0) > 0.5 and not scenarios:
        warnings.append(f"组合Beta={beta:.2f}偏离1.0较远，请确认是否符合风险定位")

    # ================================================================
    # 第三步：综合诊断结论
    # ================================================================
    warn_stocks = [r for r in stock_recs if r["action"] not in ("持有",)]
    if not scenarios and not warn_stocks:
        diagnosis = "组合整体健康，个股均无显著风险信号。建议定期跟踪Alpha、Beta变化趋势。"
    elif warn_stocks and not scenarios:
        diagnosis = f"组合整体评分正常，但{len(warn_stocks)}只个股存在风险信号，建议参考下方个股操作建议进行局部优化。"
    elif scenarios:
        parts = [s["description"] for s in scenarios if s["score_impact"] == "严重"]
        if warn_stocks:
            parts.insert(0, f"{len(warn_stocks)}只个股存在风险信号。")
        diagnosis = "；".join(parts) if parts else "组合需关注上述指标变化。"

    # ================================================================
    # 保证三类策略始终有内容
    # ================================================================
    if not cons:
        if warn_stocks:
            cons.append("优先处理标记为「建议减仓或替换」的个股，降低风险敞口")
        cons.append("控制单只个股仓位不超过10%，维持组合整体Beta在0.8-1.2区间")
        cons.append("以宽基指数ETF为底仓（建议占比≥40%），降低主动选股风险")
    if not mod:
        if warn_stocks:
            mod.append("对风险信号个股设定止损线（如-15%），到期自动执行")
        mod.append("保留核心持仓，适度增配低波动正Alpha标的以优化风险收益比")
        mod.append("结合行业轮动，每季度审视并微调一次行业配置比例")
    if not aggr:
        aggr.append("对高确信度个股可适度加仓（单只≤15%），以正Alpha撬动超额收益")
        aggr.append("运用股指期货或期权工具对冲尾部风险，在市场下行时保护组合")
        aggr.append("关注市场风格切换信号，在价值/成长风格间灵活调整敞口")

    logger.info(f"调仓建议生成: {len(scenarios)}个组合场景, {len(warn_stocks)}只个股需调整, {len(warnings)}条警告")

    return RebalanceAdvice(
        diagnosis=diagnosis,
        scenarios=scenarios,
        stock_analysis=stock_diagnostics,
        stock_recommendations=stock_recs,
        strategy_conservative=cons,
        strategy_moderate=mod,
        strategy_aggressive=aggr,
        warnings=warnings,
    )
