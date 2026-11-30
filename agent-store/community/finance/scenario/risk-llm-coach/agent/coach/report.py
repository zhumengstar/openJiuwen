"""
智能分析报告生成模块 (Smart Analysis Report)
===========================================

对一次引擎计量结果生成**结构化 Markdown 分析报告**。优先级：
大模型（engine / coach）→ 规则模板。规则模板并非指标罗列，而是基于
数值做**交叉洞察**（判别力一致性、风险等级集中度、达标裕度、方法间
差异等）后生成分析师式文案，保证离线演示也有实质内容。

报告四节固定为：
    一、总体结论
    二、关键指标解读
    三、计量过程与口径说明
    四、风险提示与改进建议
"""

import logging
import re
from dataclasses import dataclass

from .llm import LLMConfig, _chat_once

logger = logging.getLogger(__name__)


@dataclass
class Report:
    """智能分析报告"""

    title: str
    markdown: str
    source: str  # llm / fallback
    model: str | None

    def to_dict(self) -> dict:
        return {"title": self.title, "markdown": self.markdown, "source": self.source, "model": self.model}


# ---------------------------------------------------------------------------
# 指标解析工具
# ---------------------------------------------------------------------------
_NUM_RE = re.compile(r"-?\d+(?:\.\d+)?%?")


def _num(text) -> float | None:
    """从文本取第一个数值；带 % 时按百分比折算为小数。"""
    if text is None:
        return None
    m = _NUM_RE.search(str(text))
    if not m:
        return None
    token = m.group(0)
    pct = token.endswith("%")
    try:
        val = float(token.rstrip("%"))
    except ValueError:
        return None
    return val / 100.0 if pct and val > 1 else val


def _metrics_map(result: dict) -> dict:
    """summary_rows → {name: 原始value}。"""
    return {r.get("name", ""): r.get("value") for r in result.get("summary_rows", [])}


def _parse_level_distribution(raw) -> list[tuple[str, float]]:
    """解析「风险等级分布」文本如 L1 21.1%；L2 16.4% → [(L1,0.211),...]。"""
    out = []
    if raw is None:
        return out
    for seg in str(raw).split("；"):
        seg = seg.strip()
        m = re.match(r"(L[1-5])\s*([\d.]+)%", seg)
        if m:
            out.append((m.group(1), float(m.group(2)) / 100.0))
    return out


def _fmt(v) -> str:
    """把指标值格式化为可读文本（dict/列表/嵌套结构也会收敛）。"""
    if v is None:
        return "—"
    if isinstance(v, bool):
        return "是" if v else "否"
    if isinstance(v, dict):
        items = []
        for k, val in sorted(v.items(), key=lambda kv: str(kv[0])):
            if isinstance(val, dict):
                ratio = val.get("ratio")
                count = val.get("count")
                if ratio is not None:
                    items.append(f"{k} {float(ratio) * 100:.1f}%（{count} 户/笔）")
                else:
                    items.append(f"{k} {_fmt(val)}")
            else:
                items.append(f"{k} {val}")
        return "；".join(items)
    if isinstance(v, (list, tuple)):
        return "、".join(str(x) for x in v[:8])
    return str(v)


def _metric_rows(result: dict) -> list[tuple[str, str, str]]:
    """[(name, value文本, 静态解读)]，value 已清洗。"""
    out = []
    for r in result.get("summary_rows", [])[:16]:
        name = r.get("name", "")
        out.append((name, _fmt(r.get("value")), _interpret(name)))
    return out


# ---------------------------------------------------------------------------
# 解读词库
# ---------------------------------------------------------------------------
def _interpret(name: str) -> str:
    table = [
        ("覆盖率", "≥100% 为达标口径（教学示意），数值越高说明 30 天压力下高流动性储备越充足。"),
        ("NSFR", "≥100% 表示长期稳定资金来源足以覆盖长期资金运用；越低越依赖短期融资。"),
        ("流动性比例", "监管示意阈值 25%；衡量短期限资产负债匹配。"),
        ("充足率", "反映高流动性资产对短期流出的覆盖程度（≥100% 教学口径）。"),
        ("匹配率", "反映加权资金来源对资金运用的覆盖，低于 100% 需关注期限错配。"),
        ("VaR", "VaR 为给定置信水平与持有期下的预期最大损失；数值越大尾部风险越高。"),
        ("sVaR", "压力风险价值通常高于正常 VaR，若明显偏高说明对压力情景更敏感。"),
        ("资本", "监管资本为损失吸收缓冲；应结合对应办法口径解读。"),
        ("AUC", "AUC 度量模型排序能力：0.5 无区分、0.7~0.75 可接受、>0.75 较好。"),
        ("KS", "KS 为好/坏样本累计分布的最大差距：>0.4 强、0.3~0.4 中、0.2~0.3 弱。"),
        ("违约率", "为模拟标签比例；违约率越高，对正负样本平衡与阈值选择越敏感。"),
        ("评分", "评分卡刻度 300~900（示意），分数越低风险越高；需结合等级分布解读。"),
        ("阈值", "为模型输出到二分类的判定阈值；阈值高低会显著改变命中率与误报率。"),
        ("损失", "损失金额为随机模拟；可关注量级与集中度，不适合与真实银行比较。"),
        ("盈利", "客户 EVA/利差为正为创造价值客户；负值需结合风险成本复核。"),
        ("告警", "指标低于监管阈值会触发告警，需定位是数据口径还是结构性原因。"),
    ]
    for key, hint in table:
        if key in name:
            return hint
    return ""


# ---------------------------------------------------------------------------
# 交叉洞察（基于数值生成结论句）
# ---------------------------------------------------------------------------
def _insights(engine_label: str, mm: dict, rows: list[tuple[str, str, str]]) -> list[str]:
    """按引擎/指标生成 2~5 条交叉洞察（离线可复现的分析结论）。"""
    out: list[str] = []
    auc = _num(mm.get("AUC"))
    ks = _num(mm.get("KS"))
    acc = _num(mm.get("准确率"))
    pv = _num(mm.get("实际违约率"))
    lvl = _parse_level_distribution(mm.get("风险等级分布"))

    # 信用类
    if auc is not None or ks is not None:
        if auc is not None:
            grade = "较好（>0.75）" if auc > 0.75 else ("可接受（0.7~0.75）" if auc >= 0.7 else "偏弱（<0.7）")
            out.append(
                f"排序能力：AUC={auc:.4f}，判别力{grade}"
                + ("，与 KS 量级相互印证" if ks is not None and ks > 0.3 else "，需结合 KS 复核一致性")
                + "。"
            )
        else:
            out.append(f"KS={ks:.4f}，区分度" + ("较强" if ks > 0.4 else "中等" if ks >= 0.3 else "偏弱") + "。")
        if acc is not None:
            out.append(
                f"在最优阈值下分类准确率约 {acc:.2%}"
                + (
                    "；样本类不平衡下请同时参考精确率/召回率而非只看准确率。"
                    if pv is not None and (pv < 0.1 or pv > 0.4)
                    else "。"
                )
            )
    if lvl:
        high_share = sum(ratio for idx, ratio in lvl if idx in ("L4", "L5"))
        low_share = sum(ratio for idx, ratio in lvl if idx in ("L1", "L2"))
        seg = "、".join(f"{idx} {ratio:.1%}" for idx, ratio in lvl)
        if high_share > 0.6:
            out.append(
                f"风险等级分布（{seg}）：L4/L5 合计 {high_share:.1%}，高风险主体占比较高，"
                "提示样本整体偏风险，若用于准入/定价需重点关注。"
            )
        elif low_share > 0.5:
            out.append(f"风险等级分布（{seg}）：L1/L2 合计 {low_share:.1%}，主体整体偏优质。")
        else:
            out.append(f"风险等级分布（{seg}）：高低风险较为分散，模型分层有效。")
    # 流动性/达标类
    for key in ("流动性覆盖率 LCR", "LCR", "流动性覆盖率"):
        if key in mm:
            v = _num(mm[key])
            if v is not None:
                margin = v - 1.0
                out.append(
                    f"LCR 为 {v:.1%}，高出监管阈值 {margin * 100:.1f} 个百分点"
                    + (
                        "，缓冲充足。"
                        if margin > 0.2
                        else "，缓冲有限，30 天净流出上升易触发告警。"
                        if margin > 0
                        else "，已低于 100% 阈值并触发告警，需立即补充高流动性资产或压降净流出。"
                    )
                )
            break
    if "告警指标数" in mm and _num(mm["告警指标数"]) and _num(mm["告警指标数"]) > 0:
        n = int(_num(mm["告警指标数"]))
        out.append(f"共 {n} 项指标低于监管阈值并告警，建议按「告警明细」逐项定位结构性原因。")
    # 市场风险：三方法对比与资本口径差异
    para = _num(mm.get("参数法 10d-VaR"))
    hist = _num(mm.get("历史模拟 10d-VaR"))
    mc = _num(mm.get("蒙特卡洛 10d-VaR"))
    if hist is not None and (para is not None or mc is not None):
        diffs = []
        if para is not None:
            diffs.append(f"参数法 {para / hist:.2f}x")
        if mc is not None:
            diffs.append(f"蒙特卡洛 {mc / hist:.2f}x")
        out.append(
            "三方法 VaR 对比（以历史模拟为基准）："
            + "、".join(diffs)
            + "，方法间差异主要来自分布假设；若差异过大需复核因子映射与尾部假设。"
        )
    if "内部模型法市场风险资本" in mm and "标准法资本合计" in mm:
        im = _num(mm["内部模型法市场风险资本"])
        st = _num(mm["标准法资本合计"])
        if im is not None and st is not None and st > 0:
            ratio = im / st
            out.append(
                f"内部模型法资本约为标准法的 {ratio:.2f} 倍"
                + (
                    "，模型法在获监管认可时可体现风险敏感性优势；需说明差异来自乘数/sVaR 叠加口径。"
                    if ratio < 1.2
                    else "，明显高于标准法，需复核乘数、sVaR 与均值窗口口径。"
                )
            )
    # FTP
    if "客户平均利差 margin" in mm or "客户平均 EVA" in mm:
        out.append("客户盈利分析需把利差/EVA 与风险成本、资本占用结合看，负 EVA 客户应识别定价与成本结构问题。")
    if not out:
        out.append("主要结论以指标卡与章节明细为准；建议结合压力情景与限额综合研判。")
    return out


# ---------------------------------------------------------------------------
# 组装
# ---------------------------------------------------------------------------
def _section_lines(result: dict) -> str:
    titles = [s.get("title") for s in result.get("sections", [])][:12]
    return "；".join(t for t in titles if t) or "（无结构化章节）"


def _safe_narrative(result: dict, max_len: int = 2600) -> str:
    text = (result.get("narrative") or "").strip()
    if not text or text.startswith("（无）"):
        return ""
    return text[:max_len]


def build_prompt(engine_label: str, result: dict) -> str:
    """大模型提示词：附数值与洞察要点，要求逐项点评与综合。"""
    rows = _metric_rows(result)
    mm = _metrics_map(result)
    insights = _insights(engine_label, mm, rows)
    metric_blk = "\n".join(f"- {n}：{v}" + (f"（{h}）" if h else "") for n, v, h in rows)
    ins_blk = "\n".join(f"- {i}" for i in insights)
    process = _safe_narrative(result)
    return (
        "你是资深银行风控分析师。请基于某银行风控引擎的**模拟计量结果**写一份"
        "结构化 Markdown 分析报告，要求：1) 不编造任何数字；2) 明确教学模拟口径，"
        "不构成监管结论；3) 含以下四节：\n"
        "## 一、总体结论\n## 二、关键指标解读\n## 三、计量过程与口径说明\n"
        "## 四、风险提示与改进建议\n"
        "总体结论给出 2~3 句判断；关键指标逐项用一句话点评并做跨指标综合；"
        "正文 600 字左右。\n\n"
        f"【引擎】{engine_label}\n"
        f"【关键指标】\n{metric_blk or '（无）'}\n"
        f"【离线洞察要点】\n{ins_blk or '（无）'}\n"
        f"【计量章节】\n{_section_lines(result)}\n"
        f"【计算过程】\n{process or '（无）'}\n"
        f"【免责】{result.get('disclaimer', '')}\n"
    )


def _overall_verdict(engine_label: str, rows, insights: list[str]) -> str:
    head = insights[0] if insights else ""
    return (
        f"**总体判断**：本次「{engine_label}」的模拟计量已完成。{head}\n"
        "以下按「关键指标解读 → 计量过程与口径 → 风险提示与改进建议」展开。\n"
    )


def _fallback(engine_label: str, result: dict) -> str:
    """规则模板报告：总体结论 + 逐项解读 + 交叉观察 + 过程 + 差异化建议。"""
    rows = _metric_rows(result)
    mm = _metrics_map(result)
    insights = _insights(engine_label, mm, rows)
    process = _safe_narrative(result)
    section_txt = _section_lines(result)
    pver = result.get("param_version")
    pver_txt = f"（参数版本 {pver}）" if pver else ""

    lines = [
        f"## 一、总体结论\n",
        _overall_verdict(engine_label, rows, insights),
        f"本次计量全部基于**随机合成模拟数据**{pver_txt}，用于学习演示。\n",
        "\n## 二、关键指标解读\n",
    ]
    if rows:
        for i, (n, v, hint) in enumerate(rows, 1):
            lines.append(f"{i}. **{n}**：{v}")
            if hint:
                lines.append(f"   - 口径：{hint}")
        lines.append("")
    else:
        lines.append("（本次无结构化指标卡，请以章节明细为准）\n")

    if insights:
        lines += ["**综合观察**："]
        lines += [f"- {t}" for t in insights]
        lines.append("")

    lines += ["## 三、计量过程与口径说明\n"]
    if process:
        lines.append(process + "\n")
    lines.append(
        f"计量覆盖章节：{section_txt}。监管系数与阈值为教学示意值，"
        "正式口径以国家金融监督管理总局正式文件为准；模拟数据存在随机"
        "波动，如需复现请固定随机种子。\n"
    )

    lines += ["\n## 四、风险提示与改进建议\n"]
    lines += _advice(engine_label, rows)
    lines.append(
        "\n> 免责：本报告由规则模板离线生成（未调用大模型），仅供学习演示，不可直接用于银行生产合规与监管报送。"
    )
    return "\n".join(lines)


def _advice(engine_label: str, rows) -> list[str]:
    """差异化建议（按引擎与指标给出）。"""
    joined = engine_label + "|" + "|".join(n for n, _, _ in rows)
    adv = []
    if any(k in joined for k in ("AUC", "KS", "评分", "评级", "违约")):
        adv += [
            "1. 关注评分卡等级分布是否过度集中与 PSI 稳定性，防止样本外漂移；",
            "2. 类不平衡样本应以精确率/召回率、KS/AUC 而非准确率为主决策依据；",
            "3. 教学模型不可直接用于授信决策，正式使用需基于真实数据重训并做外部验证。",
        ]
    elif any(k in joined for k in ("VaR", "sVaR", "压力", "市场")):
        adv += [
            "1. 核对三方法 VaR 差异与回测三色区，突破集中时复核模型假设与参数；",
            "2. 对重尾与相关性假设保持审慎，压力情景应定期更新；",
            "3. 模型法与标准法资本差异需书面说明口径与假设。",
        ]
    elif any(k in joined for k in ("覆盖率", "NSFR", "缺口", "匹配", "流动")):
        adv += [
            "1. 关注期限错配与活期沉淀假设的敏感性，建议校准行为模型；",
            "2. 低于阈值的指标应定位结构性原因并准备应急融资预案。",
        ]
    else:
        adv.append("1. 指标解读需结合同一时点的压力情景与限额阈值综合判断。")
    adv += [
        "4. 建议固定随机种子复算以隔离样本波动，并做敏感性分析。"
        if not adv
        else f"{len(adv) + 1}. 建议固定随机种子复算以隔离样本波动，并做敏感性分析。"
    ]
    return adv


def generate_report(engine_label: str, result: dict, config: LLMConfig | None = None) -> Report:
    """生成智能分析报告（LLM 优先，回退增强型规则模板）。"""
    config = config or LLMConfig.from_env()
    if config.configured:
        text = _chat_once("你输出严格遵循给定结构，不编造数据。", build_prompt(engine_label, result), config)
        if text:
            return Report(
                title=f"{engine_label} · 智能分析报告", markdown=text.strip(), source="llm", model=config.model
            )
    return Report(
        title=f"{engine_label} · 智能分析报告",
        markdown=_fallback(engine_label, result).strip(),
        source="fallback",
        model=None,
    )
