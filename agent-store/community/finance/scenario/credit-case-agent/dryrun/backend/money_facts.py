# -*- coding: utf-8 -*-
"""MONEY-FACT-r1 / r2：金额事实引用、精确校验与确定性渲染。

业务要求见根规格第27章（CCAI-DEMO-REQ@r4 + MONEY-FACT-r1）。
LA-20261101-R61 复评后在原实现上集中收口（不新增业务REQ）：

- 金额必须绑定同空间/同案件/同主体/同指标/同期间的权威字段；证据ID存在、
  数字出现在某个证据池、假设未证实均不能代替核验；
- 未识别的写法（缺单位、Markdown拆开单位、中文数字、外币）不得因“正则
  没命中”升级为已核验；金额表述从自由原文解析后必须明确四态；
- 派生（差额/合计/比率）绑定具名指标与操作数，合法同指标合计可用；
  比率必须能由两条权威事实复算，不能因为同句有正确金额就放行；
- factRef 绑定物理库身份/案件/字段稳定路径（含数组下标）/主体/期间；
  提交主链加载证据时同样校验 content hash，旧引用不会静默变新事实；
- 读时投影不再用“同案别处有同值”豁免本字段，也不丢弃未核验状态；
- 系统标识（Finding/证据/任务等 ID 与 factRef）内嵌数字不是金额，只豁免
  标识 token 内部，不按“数字附近有字母/连字符”全局跳过（R64）；
- 提供 validate_fields：同一对象所有承载金额的字段一起过门。
"""
from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import re
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation, ROUND_HALF_UP
from typing import Any, Dict, Iterable, List, Optional, Sequence, Tuple

VERIFIED = "VERIFIED"
MISMATCH = "MISMATCH"
UNVERIFIED = "UNVERIFIED"
ERROR = "ERROR"

_STATUS_ORDER = {VERIFIED: 0, UNVERIFIED: 1, MISMATCH: 2, ERROR: 3}

# ---------------------------------------------------------------- 指标角色

ROLE_LABELS: Dict[str, str] = {
    "credit_amount": "授信金额",
    "debt_due": "到期债务",
    "short_term_debt": "短期债务",
    "cash_balance": "期末现金余额",
    "revenue_reported": "账面收入",
    "revenue_declared": "申报口径收入",
    "related_party_amount": "关联往来金额",
    "guarantee_amount": "对外担保金额",
    "flow_inflow": "期间资金流入",
    "flow_outflow": "期间资金流出",
    "rapid_inflow": "单笔快进快出转入",
    "rapid_outflow": "单笔快进快出转出",
    "litigation_amount": "诉讼标的金额",
    "collateral_value": "押品评估值",
    "penalty_amount": "监管处罚金额",
    "operating_cash_flow": "经营现金流",
    "tax_amount": "增值税申报额",
    "total_liabilities": "负债合计",
    "ebitda": "EBITDA",
    "evidence_amount": "证据金额",
}

# 期间语义指标：文本出现“20xx年”时必须按字段年份/期间核对
_PERIOD_METRICS = {"revenue_reported", "revenue_declared",
                   "operating_cash_flow", "tax_amount"}

# JSON 字段（末段键/路径）→ 指标角色。比率/天数/年份等键不进入事实索引。
_PATH_ROLE_RULES: Tuple[Tuple[str, str], ...] = (
    ("related_transactions.amount", "related_party_amount"),
    ("regulatory_penalties.amount", "penalty_amount"),
    ("collaterals.appraised_value", "collateral_value"),
    ("rapid_round_trips.inflow", "rapid_inflow"),
    ("rapid_round_trips.outflow", "rapid_outflow"),
    # 兼容历史/简化夹具中的担保数组字段名（amountYuan/amount）
    ("guarantees.amount", "guarantee_amount"),
)
_KEY_ROLE_MAP: Dict[str, str] = {
    "related_party_transfer": "related_party_amount",
    "related_party_amount": "related_party_amount",
    "guarantees_out": "guarantee_amount",
    "cash_balance_end": "cash_balance",
    "cash_balance": "cash_balance",
    "inflow_total": "flow_inflow",
    "outflow_total": "flow_outflow",
    "declared_revenue_2025": "revenue_declared",
    "declared_revenue": "revenue_declared",
    "vat_declared_2025": "tax_amount",
    "vat_declared_prev": "tax_amount",
    "ocf_2025": "operating_cash_flow",
    "next_payment_amount": "debt_due",
    "short_term_debt": "short_term_debt",
    "total_liabilities": "total_liabilities",
    "ebitda": "ebitda",
    "appraised_value": "collateral_value",
}
_REVENUE_KEY_RE = re.compile(r"^(book_)?revenue_(20\d{2})$")
_NON_MONEY_KEYS = {
    "year", "days", "share", "ratio", "rate", "monthCount", "score",
    "percent", "pct", "revenue_yoy_2025", "revenue_growth_total_3y",
    "revenue_cagr_3y", "interest_coverage", "cash_to_short_debt",
    "debt_ratio", "gross_margin", "gross_margin_prev", "top_customer_ratio",
    "core_team_ratio", "overdue_24m", "overdue_max_days", "query_count_3m",
    "relatedPartyRatio", "top_counterparty_share", "outflow_within_days",
    "snap_seq", "seq", "version",
}

# 文字（证据原文/候选正文）窗口语义词 → 可能绑定的指标角色集合。
# 顺序即优先级：先匹配更具体的口径（如"申报口径收入"先于"收入"）。
_ROLE_WORDS: Tuple[Tuple[Tuple[str, ...], Tuple[str, ...]], ...] = (
    (("增值税申报销售收入", "申报销售收入", "申报销售额", "申报口径收入",
      "增值税申报销售额", "申报口径", "申报收入", "申报销售", "申报额",
      "增值税申报", "纳税申报"), ("revenue_declared",)),
    (("增值税",), ("tax_amount",)),
    (("报表营业收入", "账面收入", "营业收入", "销售收入", "营收", "报表",
      "账面", "收入"), ("revenue_reported",)),
    (("关联往来金额", "关联往来余额", "关联往来", "关联交易金额", "关联交易",
      "关联方划转", "关联方资金", "关联方往来", "往来款", "资金占用余额",
      "资金占用", "往来余额", "往来", "占用"), ("related_party_amount",)),
    (("对外担保敞口", "担保敞口", "对外担保余额", "对外担保", "担保余额",
      "担保金额", "担保"), ("guarantee_amount",)),
    (("期末现金余额", "现金余额", "存款余额", "余额", "现金", "存款"),
     ("cash_balance",)),
    (("下一期到期", "到期债务", "下一期", "到期", "还款"), ("debt_due",)),
    (("短期债务", "短期借款", "短债"), ("short_term_debt", "debt_due")),
    (("快进快出",), ("rapid_inflow", "rapid_outflow")),
    (("流入", "转入"), ("flow_inflow", "rapid_inflow")),
    (("流出", "转出", "划转"), ("flow_outflow", "rapid_outflow")),
    (("诉讼标的", "未结诉讼", "诉讼", "涉诉", "标的", "司法", "立案", "法院"),
     ("litigation_amount",)),
    (("押品评估值", "评估值", "押品", "抵押物", "估值", "抵押"),
     ("collateral_value",)),
    (("监管处罚", "处罚", "罚款", "罚没"), ("penalty_amount",)),
    (("经营活动现金流", "经营现金流", "现金流净额", "现金流"),
     ("operating_cash_flow",)),
    (("总负债", "负债合计"), ("total_liabilities",)),
    (("EBITDA", "息税折旧"), ("ebitda",)),
    (("授信金额", "授信敞口", "授信", "敞口", "额度", "贷款金额", "借款金额",
      "申请贷款"), ("credit_amount",)),
)

_UNIT_FACTOR: Dict[str, Decimal] = {
    "元": Decimal(1),
    "万": Decimal(10000),
    "万元": Decimal(10000),
    "w": Decimal(10000),
    "W": Decimal(10000),
    "亿": Decimal(100000000),
    "亿元": Decimal(100000000),
}
_UNIT_EXP: Dict[str, int] = {
    "元": 0, "万": 4, "万元": 4, "w": 4, "W": 4, "亿": 8, "亿元": 8,
}

_FULLWIDTH = str.maketrans({
    "０": "0", "１": "1", "２": "2", "３": "3", "４": "4", "５": "5",
    "６": "6", "７": "7", "８": "8", "９": "9", "．": ".",
    "－": "-", "﹣": "-", "　": " ",
})
_FW_COMMA_BETWEEN_DIGITS = re.compile(r"(?<=\d)，(?=\d)")

_NUM_PAT = r"(?:\d{1,3}(?:[,\s]\d{3})+|\d+)(?:\.\d+)?"
_MONEY_RE = re.compile(
    rf"(?P<prefix>大约|约|近|逾|超过|不足)?\s*"
    rf"(?P<sign>[-负])?\s*(?P<num>{_NUM_PAT})\s*"
    rf"(?P<unit>亿元|亿|万元|万|[wW](?![A-Za-z])|元)(?P<suffix>级)?")
# 中文数字金额：单位可写在全角/半角括号内（R62/A：六千零一十（万元））
_CN_MONEY_RE = re.compile(
    r"[零〇一二三四五六七八九十百千万亿两壹贰叁肆伍陆柒捌玖拾佰仟]{2,}"
    r"\s*(?:[（(]\s*)?(?:亿元|万元|亿|万|元)(?:\s*[)）])?")
# 阿拉伯数字 + 括号单位（6100（万元））：单位仍可确定，按万元解析
_PAREN_UNIT_RE = re.compile(
    rf"(?P<num>{_NUM_PAT})\s*[（(]\s*(?P<unit>亿元|万元|亿|万|元)\s*[)）]")
# 显式人民币标记后的裸数字（罚款99（人民币））：币种明确但缺单位，须显式未核验
_RMB_MARKED_RE = re.compile(
    r"(?<![\d.,])(?P<num>\d+(?:,\d{3})*(?:\.\d+)?)(?![\d.,])\s*"
    r"[（(]?\s*(?:人民币|RMB|CNY)(?:\s*[)）])?")
# 前置币种标记的裸数字（RMB60100000 / 人民币 60,100,000）：币种已知但缺
# 单位/指标口径，仍不能当已核验金额；R65 已披露的漏解析形式（MF-09）。
_RMB_PREFIX_RE = re.compile(
    r"(?<![A-Za-z0-9])(?P<mark>人民币|RMB|CNY|￥|¥)\s*[（(]?\s*"
    r"(?P<num>\d+(?:,\d{3})*(?:\.\d+)?)(?![\d.,])")
# 泛化金额标签 + 裸数字（金额-60100000）：标签存在但口径/单位不足，显式
# 未核验；不把连字符武断解释为负号或分隔符（R65 已披露形式）。
_GENERIC_AMOUNT_RE = re.compile(
    r"(?:金额|款项|数额|价款)\s*[（(]?\s*(?:为|是|=|:|-|—|–|－|：)?\s*"
    r"(?P<num>\d+(?:,\d{3})*(?:\.\d+)?)(?![\d.,%％年月日号天个倍])")
# 零解析兜底：币种标记与数字相邻却未被任何解析器识别，仍属“疑似金额”，
# 不能因表达式列表为空就授予 VERIFIED（R65 §5 共用失效机制）。
_RESIDUAL_CURRENCY_RE = re.compile(
    r"(?<![A-Za-z0-9])"
    r"(?:人民币|RMB|CNY|USD|HKD|EUR|JPY|美元|港币|欧元|日元|￥|¥|\$|€|£)"
    r"\s*[（(]?\s*\d[\d,]*(?:\.\d+)?"
    r"|\d[\d,]*(?:\.\d+)?\s*[（(]?\s*"
    r"(?:人民币|RMB|CNY|USD|HKD|EUR|JPY|美元|港币|欧元|日元)")
_FX_RE = re.compile(
    rf"(?P<num>{_NUM_PAT})\s*(?P<scale>万|亿)?\s*"
    r"(?P<unit>美元|USD|港币|HKD|欧元|EUR|日元|JPY)")
_PCT_RE = re.compile(r"(?P<num>\d+(?:\.\d+)?)\s*%")
# 无单位金额：≥3 位整数或千分位（避免把年份/天数/编号当金额）
_BARE_RE = re.compile(
    r"(?<![\d.,])(?P<num>\d{1,3}(?:[,\s]\d{3})+|\d{3,})(?:\.\d+)?"
    r"(?![\d.,])")
# 系统自身标识（R64/§5.1）：new_id() 的 "<prefix>-<hex>"、factRef 与通用
# 连字符代码 token；其中内嵌数字不是业务金额。只豁免标识 token 内部，不按
# “数字附近有字母/连字符”全局跳过，避免放过真实金额（MF-09/MF-23）。
_ID_PREFIXES = frozenset({
    "fd", "hyp", "ev", "an", "plan", "tt", "rpt", "cyc", "task", "run",
    "snap", "ee", "inb", "pla", "pb", "pba", "plp", "tev", "eval", "evt",
    "dec", "ct", "cc", "dis", "rh", "pex", "mf",
})
_ID_TOKEN_RE = re.compile(
    r"(?<![A-Za-z0-9_\-])([A-Za-z][A-Za-z0-9]*(?:[-_][A-Za-z0-9]+)+)"
    r"(?![A-Za-z0-9_\-])")
# new_id() 实际形状：<prefix>-<uuid4().hex[:8]>；只按该形状整体豁免，
# 避免把“ID-相邻金额”并进同一个 token。
_KNOWN_ID_RE = re.compile(r"[A-Za-z]+-[0-9a-fA-F]{6,}")
_ID_SEGMENT_RE = re.compile(r"[A-Za-z0-9]+")
_FACT_REF_TOKEN_RE = re.compile(
    r"(?<![A-Za-z0-9_\-])mf1\.[A-Za-z0-9_\-]+\.[0-9a-fA-F]{8,}")
_DIFF_WORDS = ("差额", "差异", "相差", "之差", "缺口", "多出", "少于",
               "减少", "增加", "下降", "上升", "差")
_SUM_WORDS = ("合计", "总计", "累计", "共计", "总额", "总和")
_RATIO_WORDS = ("差异率", "差额率", "占流入", "占收入", "占营收", "占授信",
                "占采购", "占比", "占款")
# R62/C：声明“占比”=直接除法，声明“差异率”=差额/分母；不得用另一种
# 规则的正确答案冒充当前声明的公式。无明确声明时保留两种规则。
_RATIO_DIRECT_WORDS = ("占比", "占流入", "占收入", "占营收", "占授信",
                       "占采购", "占款")
_RATIO_DIFF_WORDS = ("差异率", "差额率", "差异幅度")
_MONTH_IN_RE = re.compile(r"(20\d{2})\s*年\s*(\d{1,2})\s*月")
_MONTH_PERIOD_RE = re.compile(r"(20\d{2})\s*[-/年]\s*(\d{1,2})(?!\d)")

# 主体识别（用于拒绝未知主体/交换主体，不只依赖“金额在池中”）
_ENTITY_RE = re.compile(
    r"([\u4e00-\u9fa5A-Za-z0-9（）()·]{2,24}?"
    r"(?:股份有限公司|有限责任公司|有限公司|集团|企业|公司|工厂|厂))")
_GENERIC_SUBJECTS = {
    "借款人", "本企业", "该企业", "本公司", "公司", "企业", "关联方",
    "关联企业", "客户", "供应商", "对手方", "交易对手", "下游客户",
    "上游供应商", "双方", "银行", "本行", "该客户", "该借款人",
    "两家企业", "两笔", "多家企业", "相关企业",
}

_FAIL_KEY = os.environ.get("MONEY_FACT_KEY", "money-fact-r1-signing-key")
_PUNCT = "。；;!?！？\n"


# ---------------------------------------------------------------- 数据结构

@dataclass(frozen=True)
class MoneyFact:
    fact_ref: str
    evidence_id: str
    evidence_hash: str
    field_path: str
    metric_key: str
    value: Decimal
    subject: str = ""
    period: str = ""
    source: str = ""
    status: str = "active"
    # R63/C：交易/记录身份（如 related_transactions[].transactionId）。
    # 只用于判断“同一事实的重复观测”，不进入 factRef 载荷。
    item_key: str = ""

    @property
    def label(self) -> str:
        return ROLE_LABELS.get(self.metric_key, self.metric_key)

    def public(self) -> Dict[str, Any]:
        return {
            "factRef": self.fact_ref,
            "evidenceId": self.evidence_id,
            "fieldPath": self.field_path,
            "metricKey": self.metric_key,
            "label": self.label,
            "value": _decimal_text(self.value),
            "subject": self.subject,
            "period": self.period,
        }


@dataclass
class MoneyExpr:
    value: Decimal
    phrase: str
    unit: str
    start: int
    end: int
    decimals: int
    approximate: bool = False
    unsupported: str = ""


@dataclass
class Issue:
    status: str
    phrase: str
    value: Optional[Decimal] = None
    reason: str = ""
    metric_key: str = ""
    expected: List[Dict[str, Any]] = field(default_factory=list)
    rule: str = ""
    operands: List[str] = field(default_factory=list)
    field_name: str = ""
    # 表达式本身未被可靠解析（缺单位/口径/格式不支持），读取层不得用
    # “同案数值恰好相同”豁免；它与“点名口径但无证据”是两种未核验。
    unsupported: bool = False

    def public(self) -> Dict[str, Any]:
        out = {
            "status": self.status,
            "phrase": self.phrase,
            "reason": self.reason,
            "metricKey": self.metric_key or None,
            "expected": self.expected[:4],
        }
        if self.field_name:
            out["field"] = self.field_name
        if self.value is not None:
            out["value"] = _decimal_text(self.value)
        if self.rule:
            out["rule"] = self.rule
        if self.operands:
            out["operands"] = self.operands[:4]
        if self.unsupported:
            out["unsupported"] = True
        # 兼容既有审计/测试字段（短语与原值、权威锚点）
        out["textValue"] = float(self.value) if self.value is not None else None
        out["poolValue"] = (float(Decimal(self.expected[0]["value"]))
                            if self.expected else None)
        if self.expected and self.value and self.value != 0:
            try:
                ratio = Decimal(self.expected[0]["value"]) / self.value
                out["scale"] = int(ratio) if ratio == int(ratio) else float(ratio)
            except (InvalidOperation, ZeroDivisionError):
                out["scale"] = None
        return out


def _decimal_text(value: Decimal) -> str:
    text = format(value, "f")
    if "." in text:
        text = text.rstrip("0").rstrip(".")
    return text or "0"


# ---------------------------------------------------------------- 金额解析

def _normalize(text: str) -> str:
    """全角归一 + 去掉 Markdown 强调符/行内代码符（只影响解析，不改原文）。

    中文逗号保留为小句边界；只有数字之间的全角逗号才当作千分位转半角，
    避免把 "3,800 万，期末现金…" 的分句符吞进金额或把千分位当分句。
    """
    norm = _FW_COMMA_BETWEEN_DIGITS.sub(",", (text or "").translate(_FULLWIDTH))
    # **6,100 万元** / `6,100 万元`：强调符会拆开“数字+单位”，解析前移除
    if any(ch in norm for ch in ("*", "`")):
        norm = norm.replace("*", "").replace("`", "")
    return norm


def _overlaps(start: int, end: int, spans: Sequence[Tuple[int, int]]) -> bool:
    return any(s < end and start < e for s, e in spans)


def _is_cjk(ch: str) -> bool:
    return bool(ch) and "\u4e00" <= ch <= "\u9fff"


def _month_in(text: str) -> str:
    """文本中的年月（2026年3月 → 2026-03）；无月份返回空。"""
    m = _MONTH_IN_RE.search(text or "")
    if not m:
        return ""
    try:
        return f"{m.group(1)}-{int(m.group(2)):02d}"
    except ValueError:
        return ""


def _period_covers(period: str, year: str, month: str) -> bool:
    """权威事实期间是否覆盖文本声明的年/月（区间期间按年份覆盖）。"""
    p = str(period or "").strip()
    if not p:
        return False
    if any(sep in p for sep in ("~", "至", "—", "－")):
        return (not year) or (year in p)
    if month:
        m = _MONTH_PERIOD_RE.search(p)
        if m:
            return f"{m.group(1)}-{int(m.group(2)):02d}" == month
        return month in p
    return (not year) or (year in p)


def _role_label_near(norm: str, start: int, end: int,
                     radius: int = 14) -> bool:
    """无单位数字附近是否有金额字段标签（用于判“缺单位金额”）。"""
    window = norm[max(0, start - radius): end + radius]
    return any(word in window for words, _m in _ROLE_WORDS for word in words)


def _system_id_spans(norm: str) -> List[Tuple[int, int]]:
    """系统标识 token 内“不是金额”的数字片段位置。

    - 已知前缀且符合 new_id() 形状的对象 ID：整个 ID 内数字都不当金额；
    - 通用连字符 token：仅同时含字母和数字的片段才视为标识组成部分；
    - factRef `mf1.<body>.<sig>` 整体豁免。
    """
    spans: List[Tuple[int, int]] = []
    for m in _ID_TOKEN_RE.finditer(norm):
        token = m.group(1)
        known = (token.split("-", 1)[0].split("_", 1)[0].lower()
                 in _ID_PREFIXES and bool(_KNOWN_ID_RE.fullmatch(token)))
        for seg in _ID_SEGMENT_RE.finditer(token):
            text = seg.group(0)
            if not re.search(r"\d", text):
                continue
            if known or (re.search(r"[A-Za-z]", text) and re.search(r"\d", text)):
                spans.append((m.start(1) + seg.start(),
                              m.start(1) + seg.end()))
    for m in _FACT_REF_TOKEN_RE.finditer(norm):
        spans.append((m.start(), m.end()))
    return spans


def parse_money(text: Optional[str]) -> List[MoneyExpr]:
    """提取文本中的金额表述（Decimal 元），含“无法核验”的写法。

    不再“正则没命中就当作没有金额”：无单位但带金额标签/人民币标记的
    数字、中文数字、外币都会作为显式未核验表达式返回，避免自由原文绕过。
    """
    if not text:
        return []
    norm = _normalize(text)
    out: List[MoneyExpr] = []
    spans: List[Tuple[int, int]] = []
    id_spans = _system_id_spans(norm)
    for m in _MONEY_RE.finditer(norm):
        if _overlaps(m.start(), m.end(), id_spans):
            continue
        raw_num = m.group("num").replace(",", "").replace(" ", "")
        # 外币金额交给 _FX_RE 明确判"未核验"，不把"万"当人民币先放行
        tail = norm[m.end():m.end() + 4]
        if re.match(r"\s*(美元|USD|港币|HKD|欧元|EUR|日元|JPY)", tail):
            continue
        try:
            num = Decimal(raw_num)
        except InvalidOperation:
            continue
        unit = m.group("unit")
        # "美元/港币/欧元/日元"里的"元"不是人民币单位——交 _FX_RE 明确未核验
        unit_pos = m.start("unit")
        if unit == "元" and unit_pos > 0 and norm[unit_pos - 1] in "美港欧日":
            continue
        factor = _UNIT_FACTOR.get(unit)
        if factor is None:
            continue
        sign = -1 if m.group("sign") else 1
        value = num * factor * sign
        decimals = len(raw_num.split(".")[1]) if "." in raw_num else 0
        prefix = m.group("prefix") or ""
        approximate = any(w in prefix for w in ("约", "近", "逾", "超过", "不足"))
        out.append(MoneyExpr(
            value=value, phrase=m.group(0).strip(), unit=unit,
            start=m.start(), end=m.end(), decimals=decimals,
            approximate=approximate))
        spans.append((m.start(), m.end()))
    # 括号单位（“6100（万元）”）单位仍是确定的，按括号内单位解析
    for m in _PAREN_UNIT_RE.finditer(norm):
        start, end = m.start(), m.end()
        if _overlaps(start, end, spans):
            continue
        raw_num = m.group("num").replace(",", "").replace(" ", "")
        try:
            num = Decimal(raw_num)
        except InvalidOperation:
            continue
        unit = m.group("unit")
        factor = _UNIT_FACTOR.get(unit)
        if factor is None:
            continue
        out.append(MoneyExpr(
            value=num * factor, phrase=m.group(0).strip(), unit=unit,
            start=start, end=end,
            decimals=len(raw_num.split(".")[1]) if "." in raw_num else 0))
        spans.append((start, end))
    for m in _CN_MONEY_RE.finditer(norm):
        if _overlaps(m.start(), m.end(), spans):
            continue
        out.append(MoneyExpr(value=Decimal(0), phrase=m.group(0).strip(),
                             unit="", start=m.start(), end=m.end(),
                             decimals=0, unsupported="中文数字金额暂不支持"))
        spans.append((m.start(), m.end()))
    for m in _FX_RE.finditer(norm):
        if _overlaps(m.start(), m.end(), spans):
            continue
        out.append(MoneyExpr(value=Decimal(0), phrase=m.group(0).strip(),
                             unit=m.group("unit"), start=m.start(), end=m.end(),
                             decimals=0, unsupported="外币金额暂不支持"))
        spans.append((m.start(), m.end()))
    # 显式人民币标记但缺单位/金额过小：币种已知仍不能当作已核验金额
    for m in _RMB_MARKED_RE.finditer(norm):
        start, end = m.start(), m.end()
        if _overlaps(start, end, spans) or _overlaps(start, end, id_spans):
            continue
        raw = m.group("num").replace(",", "")
        try:
            num = Decimal(raw)
        except InvalidOperation:
            continue
        if Decimal(1900) <= num <= Decimal(2100) and not re.search(
                r"年|月|日|号", norm[end:end + 6]):
            continue
        out.append(MoneyExpr(
            value=num, phrase=m.group(0).strip(), unit="",
            start=start, end=end,
            decimals=len(raw.split(".")[1]) if "." in raw else 0,
            unsupported="金额缺少单位/币种，无法核验"))
        spans.append((start, end))
    # 前置币种标记 + 裸数字（RMB60100000）：显式未核验，不因漏解析而放行
    for m in _RMB_PREFIX_RE.finditer(norm):
        start, end = m.start(), m.end()
        if _overlaps(start, end, spans) or _overlaps(start, end, id_spans):
            continue
        raw = m.group("num").replace(",", "")
        try:
            num = Decimal(raw)
        except InvalidOperation:
            continue
        out.append(MoneyExpr(
            value=num, phrase=m.group(0).strip(), unit="",
            start=start, end=end,
            decimals=len(raw.split(".")[1]) if "." in raw else 0,
            unsupported=f"{m.group('mark')} 后的金额缺少单位/指标口径，"
                        "无法核验"))
        spans.append((start, end))
    # 泛化金额标签 + 裸数字（金额-60100000）：显式未核验，不猜负号/口径
    for m in _GENERIC_AMOUNT_RE.finditer(norm):
        start, end = m.start(), m.end()
        if _overlaps(start, end, spans) or _overlaps(start, end, id_spans):
            continue
        raw = m.group("num").replace(",", "")
        try:
            num = Decimal(raw)
        except InvalidOperation:
            continue
        out.append(MoneyExpr(
            value=num, phrase=m.group(0).strip(), unit="",
            start=start, end=end,
            decimals=len(raw.split(".")[1]) if "." in raw else 0,
            unsupported="泛化金额标签缺少单位/指标口径，无法核验"))
        spans.append((start, end))
    for m in _BARE_RE.finditer(norm):
        start, end = m.start(), m.end()
        if _overlaps(start, end, spans) or _overlaps(start, end, id_spans):
            continue
        raw = m.group("num").replace(",", "").replace(" ", "")
        try:
            num = Decimal(raw)
        except InvalidOperation:
            continue
        tail = norm[end:end + 10]
        head = norm[max(0, start - 8):start]
        followed_currency = bool(re.match(r"\s*[（(]?\s*(人民币|RMB|CNY|元整)",
                                          tail))
        # 年份不是金额（证据里常写“营收 2025 同比 +19.52%”而不带“年”字），
        # 但显式人民币标记后仍按金额待核处理（R62/A：罚款2000（人民币））
        if Decimal(1900) <= num <= Decimal(2100) and not followed_currency:
            continue
        if re.match(r"\s*(年|月|日|号|天|个|倍|万|亿|元|w|W|%|个月)", tail):
            continue
        # 日期/编号形态：2025-07、2026-03、V2、第3期 等不是金额
        if re.match(r"[-/]\d{1,2}", tail) or re.search(r"\d{4}[-/]$", head):
            continue
        if re.search(r"(V|v|第|年|月|日|号|[\d,./])$", head):
            continue
        # 冒号/连字符后的数字：只有邻近明确金额角色词时才作为候选，
        # 避免“关联往来金额：60100000”被静默跳过（R64/MF-09 同轴边界）。
        if (head.endswith(("-", ":", "："))
                and not _role_label_near(norm, start, end)):
            continue
        # 标识符内嵌数字（案号 (2026)粤0305民初1234号 的 0305）不是金额：
        # 数字两侧都是中文字符且无单位/币种标记
        before_ch = norm[start - 1] if start > 0 else ""
        after_ch = norm[end] if end < len(norm) else ""
        if (_is_cjk(before_ch) and _is_cjk(after_ch)
                and not followed_currency):
            continue
        if not (followed_currency or _role_label_near(norm, start, end)):
            continue
        out.append(MoneyExpr(
            value=num, phrase=m.group(0).strip(), unit="",
            start=start, end=end,
            decimals=len(raw.split(".")[1]) if "." in raw else 0,
            unsupported="金额缺少单位/币种，无法核验"))
        spans.append((start, end))
    out.sort(key=lambda e: e.start)
    return out


def _residual_amount_phrase(text: Optional[str]) -> str:
    """零解析兜底：币种标记紧邻数字但没有任何解析结果时返回疑似短语。

    正常解析已覆盖的写法不会走到这里；本检查只用于防止“解析器漏掉某种
    写法 ⇒ 表达式列表为空 ⇒ 整段授予 VERIFIED”的共用失效（R65 §5）。
    """
    if not text:
        return ""
    norm = _normalize(text)
    id_spans = _system_id_spans(norm)
    for m in _RESIDUAL_CURRENCY_RE.finditer(norm):
        if _overlaps(m.start(), m.end(), id_spans):
            continue
        return m.group(0).strip()
    return ""


def _rounds_to(fact_value: Decimal, expr: MoneyExpr) -> bool:
    """"约 X" 是否等于事实值按展示精度四舍五入后的结果。"""
    exp = _UNIT_EXP.get(expr.unit)
    if exp is None:
        return False
    quantum = Decimal(10) ** (exp - expr.decimals)
    if quantum <= 0:
        return False
    try:
        rounded = (fact_value / quantum).quantize(
            Decimal(1), rounding=ROUND_HALF_UP) * quantum
    except InvalidOperation:
        return False
    return rounded == expr.value


# ---------------------------------------------------------------- factRef

def _b64(raw: bytes) -> str:
    return base64.urlsafe_b64encode(raw).decode().rstrip("=")


def _b64d(text: str) -> bytes:
    pad = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode(text + pad)


def _space_of(store: Any) -> str:
    """物理库身份：同一 caseId/evidenceId 在不同库中签发的引用不可互换。"""
    wid = getattr(store, "workspace_id", None)
    if wid:
        return str(wid)
    dbp = getattr(store, "db_path", None)
    if dbp:
        p = os.path.normcase(os.path.abspath(str(dbp)))
        for env_name, ws in (("STATE_DB", "business"),
                             ("DEMO_STATE_DB", "presentation")):
            env = os.environ.get(env_name)
            if env and os.path.normcase(os.path.abspath(env)) == p:
                return ws
        return "db:" + hashlib.sha256(p.encode("utf-8")).hexdigest()[:12]
    return "unknown"


def make_fact_ref(fact: MoneyFact, space: str = "", case_id: str = "") -> str:
    payload = {
        "w": space or "na",
        "c": case_id or "na",
        "e": fact.evidence_id,
        "p": fact.field_path,
        "m": fact.metric_key,
        "v": _decimal_text(fact.value),
        "h": fact.evidence_hash,
        "s": fact.subject,
        "t": fact.period,
    }
    body = _b64(json.dumps(payload, ensure_ascii=False, sort_keys=True)
                .encode("utf-8"))
    sig = hmac.new(_FAIL_KEY.encode("utf-8"), body.encode("utf-8"),
                   hashlib.sha256).hexdigest()[:16]
    return f"mf1.{body}.{sig}"


def resolve_fact_ref(entity: Any, ref: str) -> Optional[MoneyFact]:
    """校验并解析服务端签发的事实引用。

    签名/空间/案件/证据/hash/字段路径/主体/期间任一不符返回 None。
    """
    try:
        if not isinstance(ref, str) or not ref.startswith("mf1."):
            return None
        body, sig = ref[4:].rsplit(".", 1)
        expect = hmac.new(_FAIL_KEY.encode("utf-8"), body.encode("utf-8"),
                          hashlib.sha256).hexdigest()[:16]
        if not hmac.compare_digest(expect, sig):
            return None
        payload = json.loads(_b64d(body).decode("utf-8"))
        store, case_id, space = _ctx_parts(entity)
        if (payload.get("c") or "") != case_id:
            return None
        if (payload.get("w") or "") not in (space, "na"):
            return None
        evidence_id = payload.get("e") or ""
        field_path = payload.get("p") or ""
        metric_key = payload.get("m") or ""
        value = Decimal(str(payload.get("v")))
        row = store.query_one(
            "SELECT evidence_id, content, hash, status, type, source_tool,"
            " data_period FROM evidence"
            " WHERE evidence_id=? AND case_id=?", (evidence_id, case_id))
        if not row or row["status"] != "active":
            return None
        if row["hash"] != (payload.get("h") or ""):
            return None
        if _hash_content(row["content"]) != payload.get("h"):
            return None
        facts = _facts_from_evidence(row, space, case_id)
        for fact in facts:
            same_field = (fact.field_path == field_path
                          and fact.metric_key == metric_key)
            same_value = fact.value == value
            same_identity = ((payload.get("s") or "") == fact.subject
                             and (payload.get("t") or "") == fact.period)
            if same_field and same_value and same_identity:
                return fact
        return None
    except Exception:  # noqa: BLE001
        return None


def _hash_content(content: str) -> str:
    return hashlib.sha256((content or "").encode("utf-8")).hexdigest()[:16]


def _ctx_parts(entity: Any) -> Tuple[Any, str, str]:
    if hasattr(entity, "store") and hasattr(entity, "case_id"):
        return entity.store, entity.case_id, _space_of(entity.store)
    if isinstance(entity, tuple) and len(entity) == 2:
        return entity[0], entity[1], _space_of(entity[0])
    raise TypeError("entity must be CaseContext or (store, case_id)")


# ---------------------------------------------------------------- 事实索引

def _path_without_index(parts: Sequence[str]) -> str:
    return "/".join(p for p in parts if p and p != "[]" and not p.isdigit())


def _period_from_path(parts: Sequence[str]) -> str:
    for seg in reversed(list(parts)):
        m = re.search(r"(20\d{2})", str(seg))
        if m:
            return m.group(1)
    return ""


def _metric_for_key(key: str, path: List[str], ev_type: str) -> Optional[str]:
    parts = [p for p in (path + [key]) if p and p != "[]"]
    joined = _path_without_index(parts)
    for needle, metric in _PATH_ROLE_RULES:
        if needle.replace(".", "/") in joined:
            return metric
    if key in _KEY_ROLE_MAP:
        return _KEY_ROLE_MAP[key]
    if key in ("amountYuan", "amount_yuan"):
        return "guarantee_amount"
    m = _REVENUE_KEY_RE.match(key)
    if m:
        return "revenue_reported"
    if key in _NON_MONEY_KEYS:
        return None
    if key == "amount":
        if ev_type == "court":
            return "litigation_amount"
        if ev_type == "policy":
            return "penalty_amount"
    return None


def _prose_role(text: str, expr: MoneyExpr,
                exprs: Optional[Sequence[MoneyExpr]] = None
                ) -> Tuple[str, ...]:
    """绑定金额的字段角色：优先金额前方的字段标签，其次后方限定词。

    金额通常写成"标签 + 数值"；同一句里并列多个指标时（"增值税申报销售
    额 330,000,000 元与报表营业收入 380,012,000 元差…"），只取紧邻前
    方的标签可避免把 3.3 亿绑到"报表收入"。若标签与该金额之间还隔着另
    一笔金额（"现金 580 万对 680 万下一期到期"），则该标签属于前一笔，
    不参与本金额绑定；此时才使用后方标签（"下一期"→到期债务）。
    """
    window = text[max(0, expr.start - 16): expr.end + 16]
    offset = max(0, expr.start - 16)
    lo, hi = expr.start - offset, expr.end - offset
    others = [other for other in (exprs or []) if other is not expr]

    def _blocked_before(word_end_abs: int) -> bool:
        return any(word_end_abs <= other.start and other.end <= expr.start
                   for other in others)

    def _blocked_after(word_start_abs: int) -> bool:
        return any(expr.end <= other.start and other.end <= word_start_abs
                   for other in others)

    before: Optional[Tuple[int, int, int, Tuple[str, ...]]] = None
    after: Optional[Tuple[int, int, int, Tuple[str, ...]]] = None
    # 明确否认归属的表述（如"非本案关联往来字段"）不参与该角色绑定
    negated = False
    for w in ("非本案", "不是本案", "不属于本案", "非关联", "不是关联",
              "非往来", "不是往来"):
        if w in window:
            negated = True
            break
    for prio, (words, metrics) in enumerate(_ROLE_WORDS):
        if negated and set(metrics) & {"related_party_amount",
                                       "flow_inflow", "flow_outflow",
                                       "rapid_inflow", "rapid_outflow"}:
            continue
        for word in words:
            pos = window.find(word)
            while pos >= 0:
                end = pos + len(word)
                if end <= lo:
                    if not _blocked_before(offset + end):
                        dist = lo - end
                        score = (dist, -len(word), prio)
                        if before is None or score < before[:3]:
                            before = (*score, metrics)
                elif pos >= hi:
                    if not _blocked_after(offset + pos):
                        dist = pos - hi
                        score = (dist, -len(word), prio)
                        if after is None or score < after[:3]:
                            after = (*score, metrics)
                pos = window.find(word, pos + 1)
    if before is not None and after is not None:
        if before[0] <= 8 or after[0] <= 8:
            return before[3] if before[0] <= after[0] else after[3]
        return ()
    if before is not None and before[0] <= 8:
        return before[3]
    if after is not None and after[0] <= 8:
        return after[3]
    # 超过 8 字符的远处标签不作为本金额口径（避免整句"收入…"污染无关金额）；
    # 交由同案数值精确核对/未核验，必要口径由结构化字段绑定。
    return ()


def _expr_from_subject(node: Dict[str, Any]) -> str:
    for key in ("counterparty", "name", "authority", "caseNo", "type"):
        value = node.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()[:60]
    return ""


# 交易/记录身份键：同一数组中的两行若有不同身份，就是两笔可加的真实
# 交易；同一身份在多条证据中重复出现，才是同一条观测（R63/C）。
_ITEM_IDENTITY_KEYS = (
    "transactionId", "transaction_id", "tradeId", "trade_id",
    "contractNo", "contract_no", "invoiceNo", "invoice_no",
    "voucherNo", "voucher_no", "serialNo", "serial_no",
    "recordId", "record_id", "id",
)


def _item_identity(node: Dict[str, Any]) -> str:
    for key in _ITEM_IDENTITY_KEYS:
        value = node.get(key)
        if isinstance(value, (str, int)) and str(value).strip():
            return f"{key}={str(value).strip()[:40]}"
    return ""


def _facts_from_evidence(row: Dict[str, Any], space: str = "",
                         case_id: str = "") -> List[MoneyFact]:
    evidence_id = row["evidence_id"]
    ev_hash = row["hash"]
    ev_type = row.get("type") or ""
    source = row.get("source_tool") or ev_type
    period = row.get("data_period") or ""
    content = row.get("content") or ""
    # 提交主链同样校验内容 hash：内容被改写而 hash 字段未更新时不作为事实源
    if _hash_content(content) != ev_hash:
        return []
    facts: List[MoneyFact] = []

    def _add(metric: str, value: Decimal, path: str, subject: str = "",
             fact_period: str = "", item_key: str = "") -> None:
        if metric not in ROLE_LABELS:
            return
        fact = MoneyFact(
            fact_ref="", evidence_id=evidence_id, evidence_hash=ev_hash,
            field_path=path, metric_key=metric, value=value,
            subject=subject, period=fact_period or period, source=source,
            item_key=item_key)
        facts.append(MoneyFact(**{**fact.__dict__,
                                  "fact_ref": make_fact_ref(fact, space,
                                                            case_id)}))

    data: Any = None
    try:
        data = json.loads(content)
    except Exception:  # noqa: BLE001
        data = None

    if isinstance(data, (dict, list)):
        def walk(node: Any, path: List[str], subject: str,
                 period_hint: str = "", item_key: str = "") -> None:
            if isinstance(node, bool):
                return
            if isinstance(node, (int, float)):
                try:
                    value = Decimal(str(node))
                except InvalidOperation:
                    return
                metric = _metric_for_key(path[-1], path[:-1], ev_type)
                if metric:
                    _add(metric, value, "/".join(path), subject,
                         _period_from_path(path) or period_hint, item_key)
                return
            if isinstance(node, dict):
                subj = _expr_from_subject(node) or subject
                ident = _item_identity(node)
                if ident:
                    # 数组下标只代表出现位置；交易/记录身份才是事实身份
                    item_key = (f"{_path_without_index(path)}::{ident}"
                                if path else ident)
                hint = period_hint
                for key in ("month", "date", "period", "statMonth"):
                    raw = node.get(key)
                    if isinstance(raw, (str, int)) and str(raw).strip():
                        # 行级期间（如快进快出的 month=2026-03）是金额身份
                        hint = str(raw).strip()[:20]
                        break
                for k, v in node.items():
                    if k in _NON_MONEY_KEYS:
                        continue
                    walk(v, path + [k], subj, hint, item_key)
                return
            if isinstance(node, list):
                for idx, item in enumerate(node):
                    # 数组下标是字段身份的一部分（同值不同主体不能共用一个 ref）
                    walk(item, path + [str(idx)], subject, period_hint, item_key)

        walk(data, [], "")
        return facts

    # 文字证据（内置案固定资料）：金额 + 字段语义窗口 → 角色事实
    norm = _normalize(content)
    prose_exprs = parse_money(norm)
    last_roles: Tuple[str, ...] = ()
    last_end = -10_000
    for expr in prose_exprs:
        if expr.unsupported or not expr.unit:
            continue
        segment = _segment_of(norm, expr.start, expr.end)
        # 差额/合计/比率是派生结果，不作为权威基础事实进入索引（否则
        # “差额5,000万”会被当成独立字段，后续错误派生可借它过关）。
        if any(w in segment for w in _DIFF_WORDS + _SUM_WORDS):
            continue
        roles = _prose_role(norm, expr, prose_exprs)
        if not roles and last_roles:
            same_clause = (expr.start - last_end <= 40
                           and segment == _segment_of(norm, last_end, last_end))
            if same_clause:
                # 同一小句内连续金额共享最近的前置口径（“营收 2.86亿→3.18亿”）
                roles = last_roles
        if roles:
            last_roles, last_end = roles, expr.end
        if not roles:
            # 无字段标签的权威证据金额：保留为"证据金额"事实，供同案
            # 数值精确核对（不冒充某个业务口径）。
            _add("evidence_amount", expr.value,
                 f"text@{expr.start}:{expr.phrase}", "")
            continue
        for metric in roles:
            _add(metric, expr.value,
                 f"text@{expr.start}:{expr.phrase}", "")
    return facts


def load_facts(entity: Any,
               evidence_ids: Optional[Sequence[str]] = None,
               active_only: bool = True,
               include_case: bool = True) -> List[MoneyFact]:
    """加载本案权威金额事实（默认全部 active 证据；可限定候选引用证据）。

    active_only=False 且给定 evidence_ids：按历史版本的固定事实基准复核，
    证据当前是否失效不改变它当时作为报告依据的事实。
    """
    store, case_id, space = _ctx_parts(entity)
    facts: List[MoneyFact] = []
    # 案件授信金额本身也是权威事实（授信/额度类）
    case = (store.query_one("SELECT amount FROM cases WHERE case_id=?",
                            (case_id,)) if include_case else None)
    if case and case["amount"] is not None:
        try:
            # cases.amount 在种子/接口中均以"元"为单位（如 20_000_000）
            credit = Decimal(str(case["amount"]))
            fact = MoneyFact(
                fact_ref="", evidence_id=f"case:{case_id}", evidence_hash="case",
                field_path="cases.amount", metric_key="credit_amount",
                value=credit, source="case")
            facts.append(MoneyFact(**{**fact.__dict__,
                                      "fact_ref": make_fact_ref(fact, space,
                                                                case_id)}))
        except InvalidOperation:
            pass
    if evidence_ids is not None and not evidence_ids:
        return facts
    status_cond = " AND status='active'" if active_only else ""
    if evidence_ids:
        placeholders = ",".join("?" * len(evidence_ids))
        rows = store.query(
            "SELECT evidence_id, content, hash, status, type, source_tool,"
            " data_period FROM evidence"
            f" WHERE case_id=?{status_cond} AND evidence_id IN ({placeholders})"
            " ORDER BY created_at, rowid",
            (case_id, *list(evidence_ids)))
    else:
        rows = store.query(
            "SELECT evidence_id, content, hash, status, type, source_tool,"
            " data_period FROM evidence"
            f" WHERE case_id=?{status_cond} ORDER BY created_at, rowid",
            (case_id,))
    for row in rows:
        facts.extend(_facts_from_evidence(row, space, case_id))
    return facts


# ---------------------------------------------------------------- 文本上下文

_CLAUSE_PUNCT = "，；;。!?！？\n"


def _clause_bounds(text: str, start: int, end: int) -> Tuple[int, int]:
    left = max((text.rfind(p, 0, start) for p in _CLAUSE_PUNCT), default=-1)
    rights = [text.find(p, end) for p in _CLAUSE_PUNCT
              if text.find(p, end) >= 0]
    right = min(rights) if rights else len(text)
    return left + 1, right


def _segment_of(text: str, start: int, end: int) -> str:
    """取金额所在小句（含中文逗号分隔），用于主体/期间/派生操作数绑定。

    不使用半角逗号：金额千分位 "380,012,000" 不能被误判为小句边界。
    """
    lo, hi = _clause_bounds(text, start, end)
    return text[lo:hi]


def _sentence_of(text: str, start: int, end: int) -> str:
    """取金额所在整句（不含逗号），用于“差异率/占比”跨小句的比率复算。"""
    left = max((text.rfind(p, 0, start) for p in _PUNCT), default=-1)
    rights = [text.find(p, end) for p in _PUNCT if text.find(p, end) >= 0]
    right = min(rights) if rights else len(text)
    return text[left + 1:right][:200]


def _window_of(text: str, expr: MoneyExpr, radius: int = 20) -> str:
    return text[max(0, expr.start - radius): expr.end + radius]


def _year_in(text: str) -> str:
    m = re.search(r"(20\d{2})\s*年", text)
    return m.group(1) if m else ""


def _subject_heads(facts: Sequence[MoneyFact]) -> List[Tuple[str, List[MoneyFact]]]:
    heads: Dict[str, List[MoneyFact]] = {}
    for fact in facts:
        if not fact.subject:
            continue
        head = fact.subject.split("（")[0].strip()
        if not head:
            continue
        heads.setdefault(head, []).append(fact)
    return list(heads.items())


def _subject_scope(text: str, facts: Sequence[MoneyFact]
                   ) -> Tuple[List[MoneyFact], List[str]]:
    """按小句点名的实体限定事实范围。

    返回 (matched_facts, unknown_names)。named 为空表示本句未点名主体
    （不做主体过滤）；unknown 非空表示点名了本案没有的主体，不能回退
    到别人的数字池。
    """
    heads = _subject_heads(facts)
    matched: List[MoneyFact] = []
    for head, hf in heads:
        variants = {head}
        if len(head) >= 4:
            variants.add(head[:4])
        if any(v and v in text for v in variants):
            matched.extend(hf)
    unknown: List[str] = []
    for m in _ENTITY_RE.finditer(text):
        token = m.group(1).strip()
        if not token or token in _GENERIC_SUBJECTS:
            continue
        known = any(token in head or head in token or
                    (len(head) >= 4 and head[:4] in token)
                    for head, _hf in heads)
        if known:
            continue
        core = token
        for suffix in ("股份有限公司", "有限责任公司", "有限公司", "集团",
                       "企业", "公司", "工厂", "厂"):
            if core.endswith(suffix):
                core = core[:-len(suffix)]
                break
        if not core or core in _GENERIC_SUBJECTS or len(core) < 2:
            continue
        if any(core in head for head, _hf in heads):
            continue
        if token not in unknown:
            unknown.append(token)
    return matched, unknown


def _subject_marks(clause: str, facts: Sequence[MoneyFact]
                   ) -> List[Tuple[int, int, str, List[MoneyFact]]]:
    """小句内主体出现位置：能用全名时只用全名，避免同前缀主体混淆。

    R62/B：`东莞鑫华金属材料有限公司` 与 `东莞鑫华物流有限公司` 共享 4 字
    前缀；文本点名全名时应只绑定该主体，不能因前缀命中就回退到另一主体
    的金额集合。
    """
    heads = _subject_heads(facts)
    exact: List[Tuple[int, int, str, List[MoneyFact]]] = []
    prefix: List[Tuple[int, int, str, List[MoneyFact]]] = []
    for head, hf in heads:
        found = False
        start = 0
        while True:
            pos = clause.find(head, start)
            if pos < 0:
                break
            exact.append((pos, pos + len(head), head, hf))
            found = True
            start = pos + 1
        if found or len(head) < 4:
            continue
        short = head[:4]
        start = 0
        while True:
            pos = clause.find(short, start)
            if pos < 0:
                break
            prefix.append((pos, pos + len(short), head, hf))
            start = pos + 1
    return exact if exact else prefix


def _subject_for_expr(text: str, expr: MoneyExpr, lo: int, hi: int,
                      facts: Sequence[MoneyFact]
                      ) -> Tuple[List[MoneyFact], str]:
    """把单笔金额绑到小句内最近的主体（先前向，再无则后向）。

    同一小句并列多个主体时，每笔金额只与该主张主体的事实核对，不能用
    “另一主体的同值”通过（R62/B：双主体金额交换）。
    """
    clause = text[lo:hi]
    marks = _subject_marks(clause, facts)
    if not marks:
        return [], ""
    left = [m for m in marks if m[1] <= expr.start - lo]
    if left:
        _p, _e, head, hf = max(left, key=lambda m: m[0])
        return hf, head
    right = [m for m in marks if m[0] >= expr.end - lo]
    if right:
        _p, _e, head, hf = min(right, key=lambda m: m[0])
        return hf, head
    return [], ""


def _metric_groups_with_pos(text: str) -> List[Tuple[int, Tuple[str, ...]]]:
    """按出现位置返回文本中出现的指标角色组（去重，保留位置）。"""
    found: List[Tuple[int, Tuple[str, ...]]] = []
    for words, metrics in _ROLE_WORDS:
        best = None
        for word in words:
            pos = text.find(word)
            while pos >= 0:
                if word == "增值税" and text.startswith("增值税申报", pos):
                    pos = text.find(word, pos + 1)
                    continue
                break
            if pos >= 0:
                # 同一组词取最靠前的出现位置；更长的标签优先（同位置）
                key = (pos, -len(word))
                if best is None or key < best:
                    best = key
        if best is not None:
            found.append((best[0], tuple(metrics)))
    found.sort(key=lambda x: x[0])
    out: List[Tuple[int, Tuple[str, ...]]] = []
    for pos, metrics in found:
        if all(m != metrics for _p, m in out):
            out.append((pos, metrics))
    return out


def _metric_groups_in(text: str) -> List[Tuple[str, ...]]:
    """按出现位置返回文本中出现的指标角色组（去重）。

    “增值税申报销售额”同时命中“增值税”和“申报销售额”，此时按更具体的
    申报口径处理（增值税字段口径只在“增值税申报税额”等场景生效）。
    """
    return [metrics for _pos, metrics in _metric_groups_with_pos(text)]


def _specific_groups_in(text: str) -> List[Tuple[str, ...]]:
    """只认具体字段标签（≥4字或白名单短词），用于“标签较远”时的兜底绑定。

    “收入/现金/担保/划转”等泛化词常出现在解释性叙述里（“收入确认激进…
    4,200万无凭证”），不能仅凭它把金额改绑到另一个字段；这类金额按
    “同案权威数值/确定性复算”核对，无法核对才明确未核验。
    """
    allow_short = {"往来", "增值税", "短债"}
    found: List[Tuple[int, Tuple[str, ...]]] = []
    for words, metrics in _ROLE_WORDS:
        best = None
        for word in words:
            if len(word) < 4 and word not in allow_short:
                continue
            pos = text.find(word)
            while pos >= 0:
                if word == "增值税" and text.startswith("增值税申报", pos):
                    pos = text.find(word, pos + 1)
                    continue
                break
            if pos >= 0:
                key = (pos, -len(word))
                if best is None or key < best:
                    best = key
        if best is not None:
            found.append((best[0], tuple(metrics)))
    found.sort(key=lambda x: x[0])
    out: List[Tuple[str, ...]] = []
    for _pos, metrics in found:
        if metrics not in out:
            out.append(metrics)
    return out


def _pct_matches(value: Decimal, pct_text: str) -> bool:
    decimals = len(pct_text.split(".")[1]) if "." in pct_text else 0
    try:
        quant = Decimal(10) ** (-decimals)
        rounded = value.quantize(quant, rounding=ROUND_HALF_UP)
    except InvalidOperation:
        return False
    return rounded == Decimal(pct_text)


# ---------------------------------------------------------------- 校验

def _status_of(issues: Iterable[Issue]) -> str:
    status = VERIFIED
    for issue in issues:
        if _STATUS_ORDER[issue.status] > _STATUS_ORDER[status]:
            status = issue.status
    return status


def _expected(facts: Sequence[MoneyFact]) -> List[Dict[str, Any]]:
    seen = set()
    out: List[Dict[str, Any]] = []
    for fact in facts:
        key = (fact.metric_key, fact.value, fact.subject, fact.field_path)
        if key in seen:
            continue
        seen.add(key)
        out.append({"factRef": fact.fact_ref, "value": _decimal_text(fact.value),
                    "metricKey": fact.metric_key, "label": fact.label,
                    "subject": fact.subject, "evidenceId": fact.evidence_id})
    return out


def _dedup_facts(facts: Sequence[MoneyFact]) -> List[MoneyFact]:
    seen = set()
    out: List[MoneyFact] = []
    for fact in facts:
        key = (fact.metric_key, fact.value, fact.subject, fact.evidence_id,
               fact.field_path)
        if key in seen:
            continue
        seen.add(key)
        out.append(fact)
    return out


def _same_observation(a: MoneyFact, b: MoneyFact) -> bool:
    """两条事实是否同一条观测/同一笔交易（不得作为两笔可加项）。

    R63/C：交易身份优先——同一 transactionId（或合同/凭证号）的多次观测
    是同一条事实；不同交易身份即使金额相同也是两笔真实交易。身份缺失时
    不能仅凭“主体/指标/金额/期间相同”合并两笔，交由调用方显式待核。
    """
    if a.evidence_id == b.evidence_id and a.field_path == b.field_path:
        return True
    if a.item_key and b.item_key:
        return a.item_key == b.item_key and a.metric_key == b.metric_key
    return False


def _identity_ambiguous(a: MoneyFact, b: MoneyFact) -> bool:
    """两笔金额完全相同的同口径事实缺少交易身份，无法区分重复观测。"""
    return (not (a.item_key and b.item_key)
            and a.value == b.value
            and (a.subject or "") == (b.subject or "")
            and a.metric_key == b.metric_key
            and (a.period or "") == (b.period or ""))


def _try_derived(value: Decimal, facts: Sequence[MoneyFact], segment: str
                 ) -> Optional[Issue]:
    """白名单派生：差额/合计，操作数受句中具名指标约束。

    - 句中点名两个指标（"账面收入与申报收入差额"）→ 两条事实分别来自
      这两个指标；
    - 只点名一个指标（"期末现金差额"/"关联往来合计"）→ 两条事实都来自
      该指标（允许同指标合计，修复合法合计被拒）；
    - 未点名指标 → 合计只允许同一指标的两笔（确定性、可复算），差额不
      接受无口径组合，避免任意数对凑结果。
    """
    if len(facts) > 400:
        facts = list(facts)[:400]
    unique = _dedup_facts(facts)
    is_diff = any(w in segment for w in _DIFF_WORDS)
    is_sum = any(w in segment for w in _SUM_WORDS)
    if not (is_diff or is_sum):
        return None
    groups = _metric_groups_in(segment)
    pairs: List[Tuple[MoneyFact, MoneyFact]] = []
    if len(groups) >= 2:
        g1, g2 = groups[0], groups[1]
        left = [f for f in unique if f.metric_key in g1]
        right = [f for f in unique if f.metric_key in g2]
        pairs = []
        for a in left:
            for b in right:
                if (a.field_path != b.field_path
                        or a.evidence_id != b.evidence_id):
                    pairs.append((a, b))
    elif len(groups) == 1:
        g1 = groups[0]
        pool = [f for f in unique if f.metric_key in g1]
        pairs = []
        for i, a in enumerate(pool):
            for b in pool[i + 1:]:
                if (a.field_path != b.field_path
                        or a.evidence_id != b.evidence_id):
                    pairs.append((a, b))
    elif is_sum:
        by_metric: Dict[str, List[MoneyFact]] = {}
        for f in unique:
            by_metric.setdefault(f.metric_key, []).append(f)
        for pool in by_metric.values():
            for i, a in enumerate(pool):
                for b in pool[i + 1:]:
                    if (a.field_path != b.field_path
                            or a.evidence_id != b.evidence_id):
                        pairs.append((a, b))
    ambiguous: Optional[MoneyFact] = None
    for a, b in pairs:
        # 同一交易/同一观测的重复记录不能当成两笔可加项（R62/C）；
        # 不同交易身份的同额事实不在此列（R63/C）。
        if _same_observation(a, b):
            continue
        if is_sum and a.value + b.value == value and _identity_ambiguous(a, b):
            # 交易身份不足：不按“金额相同”自行合并，也不直接判错
            ambiguous = a
            continue
        if is_diff and a.value != b.value and abs(a.value - b.value) == value:
            return Issue(status=VERIFIED, phrase="", value=value,
                         metric_key=a.metric_key if a.metric_key == b.metric_key
                         else "derived_difference",
                         rule="difference",
                         operands=[a.fact_ref, b.fact_ref],
                         reason="按两条授权事实确定性复算差额")
        if is_sum and a.value + b.value == value:
            return Issue(status=VERIFIED, phrase="", value=value,
                         metric_key=a.metric_key if a.metric_key == b.metric_key
                         else "derived_sum",
                         rule="sum",
                         operands=[a.fact_ref, b.fact_ref],
                         reason="按授权事实确定性复算合计")
    if ambiguous is not None:
        return Issue(status=UNVERIFIED, phrase="", value=value,
                     metric_key=ambiguous.metric_key,
                     reason=("两笔同额同口径事实缺少交易/记录身份，无法确认"
                             "是不同真实交易还是同一事实的重复观测，待核"))
    return None


def _explicit_denominator(segment: str) -> Tuple[str, ...]:
    """解析“按X为分母/以X为分母/分母为X”的显式分母口径。"""
    m = re.search(r"(?:按|以|分母为|分母是)\s*([^，。；,]{2,24}?)"
                  r"(?:为分母|作分母|计算|的)", segment)
    if not m:
        return ()
    groups = _metric_groups_in(m.group(1))
    return groups[0] if groups else ()


def _group_year(metric_key: str,
                groups_pos: List[Tuple[int, Tuple[str, ...]]],
                segment: str) -> str:
    """该口径标签前最近的年份（“2024年账面收入…”→2024）。"""
    pos = -1
    for p, metrics in groups_pos:
        if metric_key in metrics:
            pos = p
            break
    if pos <= 0:
        return ""
    years = re.findall(r"(20\d{2})\s*年", segment[:pos])
    return years[-1] if years else ""


def _year_ok(fact: MoneyFact, groups_pos: List[Tuple[int, Tuple[str, ...]]],
             segment: str) -> bool:
    """口径年份与该事实期间是否一致（无年份线索时不否决）。"""
    year = _group_year(fact.metric_key, groups_pos, segment)
    if not year:
        return True
    p = str(fact.period or "")
    if not p:
        return fact.metric_key not in _PERIOD_METRICS
    return year in p


def _pct_issues(norm: str, facts: Sequence[MoneyFact]) -> List[Issue]:
    """比率复算：只校验“差异率/占比/占流入…”等金额派生比率。

    必须能由同案两条权威金额事实复算（比率或差额/分母），且支持显式
    分母口径（“按报表收入为分母”）；不接受“句中已有正确金额”或
    “某事实×任意百分比”式放行，也不对抵押率等非本批口径做猜测。
    """
    issues: List[Issue] = []
    unique = _dedup_facts(facts)
    for m in _PCT_RE.finditer(norm):
        # 只校验与“差异率/占比/占流入…”直接相邻的百分比；同句的增长率
        # （+6.45%、+19.52%）不属于金额派生比率，不能一并套用。
        near = norm[max(0, m.start() - 12): m.end()]
        if not any(w in near for w in _RATIO_WORDS):
            continue
        # 比率词与当前百分比之间不能夹着另一个百分比（避免把后面的
        # 增长率也当作差异率）
        if "%" in norm[max(0, m.start() - 12): m.start()]:
            continue
        segment = _sentence_of(norm, m.start(), m.end())
        groups_pos = _metric_groups_with_pos(segment)
        groups = [g for _p, g in groups_pos]
        pairs: List[Tuple[MoneyFact, MoneyFact]] = []
        if len(groups) >= 2:
            for i, left_group in enumerate(groups):
                for right_group in groups[i + 1:]:
                    left = []
                    for f in unique:
                        if f.metric_key in left_group and f.value != 0:
                            left.append(f)
                    right = []
                    for f in unique:
                        if f.metric_key in right_group and f.value != 0:
                            right.append(f)
                    pairs.extend((a, b) for a in left for b in right)
        # 单一口径内的百分比（如“关联销售占比 26%”）不是金额对金额的
        # 派生比率，不做猜测式复算（避免把业务占比误判为错值）。
        if not pairs:
            continue

        kept: List[Tuple[MoneyFact, MoneyFact]] = []
        for a, b in pairs:
            if (_year_ok(a, groups_pos, segment)
                    and _year_ok(b, groups_pos, segment)):
                kept.append((a, b))
        pairs = kept
        if not pairs:
            continue
        pct_text = m.group("num")
        denom_group = _explicit_denominator(segment)
        # R62/C：按当前声明的计算规则复算，不得用另一种规则的正确值放行
        kind = ""
        if any(w in near for w in _RATIO_DIFF_WORDS):
            kind = "diff"
        elif any(w in near for w in _RATIO_DIRECT_WORDS):
            kind = "direct"
        ok = False
        for a, b in pairs:
            for num, den in ((a, b), (b, a)):
                if denom_group and den.metric_key not in denom_group:
                    continue
                try:
                    if kind in ("", "direct") and _pct_matches(
                            num.value * 100 / den.value, pct_text):
                        ok = True
                        break
                    if kind in ("", "diff"):
                        diff = abs(num.value - den.value)
                        if diff and _pct_matches(diff * 100 / den.value,
                                                 pct_text):
                            ok = True
                            break
                except (InvalidOperation, ZeroDivisionError):
                    continue
            if ok:
                break
        if not ok:
            issues.append(Issue(
                status=MISMATCH, phrase=m.group(0),
                reason=("比率无法由同案权威金额事实复算（须绑定分母/操作数）"
                        f"：{m.group(0)}")))
    return issues


def validate_text(entity: Any, text: Optional[str],
                  evidence_ids: Optional[Sequence[str]] = None,
                  evidence_pool: Optional[Sequence[str]] = None
                  ) -> Dict[str, Any]:
    """校验一段业务文本中的全部金额表述（四态，失败不放行）。

    绑定顺序：引用证据池优先，缺失时回退全案；但回退只用于同一指标角色
    的权威事实，不做“数字在池中即通过”。主体/期间/指标不匹配、无该口径
    事实、无法解析的写法都显式未核验或判不一致。

    evidence_pool：把核验限定在一组固定证据（历史报告按自己版本的事实
    基准复核），此时不看证据当前状态，也不混入后续新增事实。
    """
    try:
        exprs = parse_money(text)
        norm = _normalize(text)
        has_ratio = any(w in norm for w in _RATIO_WORDS)
        if not exprs and not (has_ratio and _PCT_RE.search(norm)):
            # 零解析 ≠ 没有金额主张：币种标记紧邻数字却未识别，必须显式
            # 未核验（fail-closed），不能把“没提取到”当成“证明没有金额”。
            residual = _residual_amount_phrase(text)
            if residual:
                issue = Issue(
                    status=UNVERIFIED, phrase=residual,
                    reason="疑似金额/币种标记无法可靠解析，不能作为已核验金额",
                    unsupported=True)
                return {"status": UNVERIFIED, "issues": [issue.public()],
                        "error": None}
            return {"status": VERIFIED, "issues": [], "error": None}
        if evidence_pool is not None:
            all_facts = load_facts(entity, list(evidence_pool),
                                   active_only=False, include_case=False)
            ref_facts = all_facts
        else:
            ref_facts = load_facts(entity, evidence_ids) if evidence_ids else []
            all_facts = load_facts(entity, None)
        pools = [p for p in (ref_facts, all_facts) if p]
        records: List[Dict[str, Any]] = []
        for expr in exprs:
            rec: Dict[str, Any] = {"expr": expr, "metrics": (), "issue": None}
            if expr.unsupported:
                rec["issue"] = Issue(
                    status=UNVERIFIED, phrase=expr.phrase, value=expr.value,
                    reason=f"{expr.unsupported}，不能作为已核验金额",
                    unsupported=True)
                records.append(rec)
                continue
            segment = _segment_of(norm, expr.start, expr.end)
            metrics = _prose_role(norm, expr, exprs)
            if not metrics:
                # 标签较远但紧邻金额处只有一个具体字段口径时，仍按该口径
                # 绑定，避免“数字恰好等于另一字段”被当成已核验（数字池
                # 放行）；只用 ±8 字窗口，避免把叙述性长句里的泛化词
                # （“现金短债比…货币资金 1,800,000 元”）错绑成别的字段。
                # 明确否认归属（“非本案关联往来字段”）时不做该兜底绑定。
                near_text = norm[max(0, expr.start - 8): expr.end + 8]
                negated_near = False
                for w in ("非本案", "不是本案", "不属于本案", "非关联",
                          "不是关联", "非往来", "不是往来"):
                    if w in near_text:
                        negated_near = True
                        break
                if not negated_near:
                    groups = _specific_groups_in(near_text)
                    if len(groups) == 1:
                        metrics = groups[0]
            rec["metrics"] = metrics
            _matched, unknown_subjects = _subject_scope(segment, all_facts)
            if unknown_subjects:
                rec["issue"] = Issue(
                    status=UNVERIFIED, phrase=expr.phrase, value=expr.value,
                    reason=("未找到主体「" + "、".join(unknown_subjects[:2])
                            + "」在本案的权威金额事实，不能借用其他主体金额"),
                    metric_key=metrics[0] if metrics else "")
                records.append(rec)
                continue
            # R62/B：每笔金额绑定小句内最近主体，不用同小句其他主体金额
            lo, hi = _clause_bounds(norm, expr.start, expr.end)
            subject_facts, _subject_name = _subject_for_expr(
                norm, expr, lo, hi, all_facts)
            sentence = _sentence_of(norm, expr.start, expr.end)
            year = _year_in(segment) or _year_in(sentence)
            month = _month_in(segment) or _month_in(sentence)
            if metrics:
                role_facts: List[MoneyFact] = []
                for pool in pools:
                    role_facts = [f for f in pool if f.metric_key in metrics]
                    if role_facts:
                        break
                if subject_facts:
                    scoped = [f for f in role_facts if f in subject_facts]
                    if role_facts and not scoped:
                        rec["issue"] = Issue(
                            status=MISMATCH, phrase=expr.phrase,
                            value=expr.value, metric_key=metrics[0],
                            reason=(f"该主体在本案没有"
                                    f"{ROLE_LABELS.get(metrics[0], metrics[0])}"
                                    "的权威字段，不能挂其他主体金额"),
                            expected=_expected(role_facts))
                        records.append(rec)
                        continue
                    role_facts = scoped
                if (year or month) and role_facts:
                    # R62/B：期间/月份是金额身份的一部分；来源没有期间时
                    # 不能用来证明某个具体年份（财税口径）。
                    period_hit = []
                    for f in role_facts:
                        period_ok = (
                            (str(f.period or "") != ""
                             and _period_covers(f.period, year, month))
                            or (not f.period
                                and f.metric_key not in _PERIOD_METRICS))
                        if period_ok:
                            period_hit.append(f)
                    if not period_hit:
                        rec["issue"] = Issue(
                            status=MISMATCH, phrase=expr.phrase,
                            value=expr.value, metric_key=metrics[0],
                            reason=((f"{month} " if month else f"{year} 年")
                                    + "没有该口径的权威金额事实"
                                    "（不能使用其他期间字段）"),
                            expected=_expected(role_facts))
                        records.append(rec)
                        continue
                    role_facts = period_hit
                if not role_facts:
                    rec["issue"] = Issue(
                        status=UNVERIFIED, phrase=expr.phrase,
                        value=expr.value, metric_key=metrics[0],
                        reason=("本案没有该口径的权威金额事实（"
                                f"{ROLE_LABELS.get(metrics[0], metrics[0])}），"
                                "不能借用其他字段金额"))
                    records.append(rec)
                    continue
                hit = next((f for f in role_facts if f.value == expr.value),
                           None)
                if hit is None and expr.approximate:
                    hit = next((f for f in role_facts
                                if _rounds_to(f.value, expr)), None)
                if hit is not None:
                    records.append(rec)
                    continue
                derived = _try_derived(
                    expr.value, subject_facts or all_facts,
                    _sentence_of(norm, expr.start, expr.end))
                if derived is not None:
                    if derived.status != VERIFIED:
                        rec["issue"] = derived
                    records.append(rec)
                    continue
                if expr.approximate:
                    # 与权威字段相差 10% 以内：属于“约数写错/精度失真”，判
                    # 不一致；其余情况：带影响/测算语义的才是估算（明确未核
                    # 验），事实性金额仍按不一致处理（“约”不能掩盖数量级错值）。
                    near = []
                    for f in role_facts:
                        if f.value == 0:
                            continue
                        if (abs(expr.value - f.value)
                                <= abs(f.value) * Decimal("0.1")):
                            near.append(f)
                    if near:
                        rec["issue"] = Issue(
                            status=MISMATCH, phrase=expr.phrase,
                            value=expr.value, metric_key=metrics[0],
                            reason=("约数与权威字段不符："
                                    f"{ROLE_LABELS.get(metrics[0], metrics[0])}"
                                    f"应为 {format_money(near[0].value)}"),
                            expected=_expected(near))
                        records.append(rec)
                        continue
                    estimate = False
                    for w in ("承压", "侵蚀", "压缩", "影响", "预计",
                              "测算", "估算", "压力", "冲击", "拖累",
                              "节省", "损失"):
                        if w in segment:
                            estimate = True
                            break
                    if estimate:
                        rec["issue"] = Issue(
                            status=UNVERIFIED, phrase=expr.phrase,
                            value=expr.value, metric_key=metrics[0],
                            reason=("约数是影响/测算估算，未能由权威金额"
                                    "复算，属于未核验估算"),
                            expected=_expected(role_facts))
                    else:
                        rec["issue"] = Issue(
                            status=MISMATCH, phrase=expr.phrase,
                            value=expr.value, metric_key=metrics[0],
                            reason=("约数与权威字段不符："
                                    f"{ROLE_LABELS.get(metrics[0], metrics[0])}"
                                    f"应为 {format_money(role_facts[0].value)}"),
                            expected=_expected(role_facts))
                    records.append(rec)
                    continue
                rec["issue"] = Issue(
                    status=MISMATCH, phrase=expr.phrase, value=expr.value,
                    metric_key=metrics[0],
                    reason=(f"与权威字段不符：{ROLE_LABELS.get(metrics[0], metrics[0])}"
                            f"应为 {format_money(role_facts[0].value)}"),
                    expected=_expected(role_facts))
                records.append(rec)
                continue
            # 未点名口径：允许“同案数值精确匹配/确定性派生”，但主体仍受约束
            scope = list(subject_facts) if subject_facts else list(all_facts)
            exact = next((f for f in scope if f.value == expr.value), None)
            if exact is not None:
                records.append(rec)
                continue
            if expr.approximate:
                rounded = next((f for f in scope
                                if _rounds_to(f.value, expr)), None)
                if rounded is not None:
                    records.append(rec)
                    continue
            derived = _try_derived(
                expr.value, scope,
                _sentence_of(norm, expr.start, expr.end))
            if derived is not None:
                if derived.status != VERIFIED:
                    rec["issue"] = derived
                records.append(rec)
                continue
            rec["issue"] = Issue(
                status=UNVERIFIED, phrase=expr.phrase, value=expr.value,
                reason="未找到同案同口径权威金额事实或可复算依据",
                expected=[])
            records.append(rec)
        # 同句继承：句中已有正确锚点建立了口径时，同句另一错值不能因
        # 前方标签被锚点隔开而降级为"未核验"（MF-10）。
        for i, rec in enumerate(records):
            issue = rec["issue"]
            if not issue or issue.status != UNVERIFIED or not rec["expr"].unit:
                continue
            expr = rec["expr"]
            left = max((norm.rfind(p, 0, expr.start) for p in _PUNCT),
                       default=-1)
            rights = [norm.find(p, expr.end) for p in _PUNCT
                      if norm.find(p, expr.end) >= 0]
            right = min(rights) if rights else len(norm)
            sib: List[MoneyFact] = []
            for j, other in enumerate(records):
                if i == j or not other["metrics"]:
                    continue
                pos = other["expr"].start
                if left < pos < right:
                    sib.extend(f for f in all_facts
                               if f.metric_key in other["metrics"])
            if not sib:
                continue
            if any(f.value == expr.value for f in sib):
                continue
            if expr.approximate and any(_rounds_to(f.value, expr) for f in sib):
                continue
            metric = sib[0].metric_key
            rec["issue"] = Issue(
                status=MISMATCH, phrase=expr.phrase, value=expr.value,
                metric_key=metric,
                reason=(f"同句权威口径不符：{ROLE_LABELS.get(metric, metric)}"
                        f"应为 {format_money(sib[0].value)}"),
                expected=_expected(sib))
        issues = [r["issue"] for r in records if r["issue"] is not None]
        issues.extend(_pct_issues(norm, all_facts))
        return {"status": _status_of(issues),
                "issues": [i.public() for i in issues], "error": None}
    except Exception as e:  # noqa: BLE001
        return {"status": ERROR, "issues": [],
                "error": f"金额校验执行异常：{str(e)[:160]}"}


def validate_fields(entity: Any, fields: Dict[str, Optional[str]],
                    evidence_ids: Optional[Sequence[str]] = None
                    ) -> Dict[str, Any]:
    """同一对象所有承载金额的字段一起验证（工具提交/最终JSON共用）。

    逐字段复用 validate_text，合并四态；任一字段 ERROR 即整体 ERROR。
    """
    issues: List[Dict[str, Any]] = []
    status = VERIFIED
    error: Optional[str] = None
    try:
        for name, text in (fields or {}).items():
            if not text:
                continue
            rep = validate_text(entity, text, evidence_ids)
            if _STATUS_ORDER.get(rep.get("status"), 3) > _STATUS_ORDER[status]:
                status = rep.get("status")
            if rep.get("error"):
                error = rep["error"]
            for issue in rep.get("issues") or []:
                issues.append({**issue, "field": name})
        return {"status": status, "issues": issues, "error": error}
    except Exception as e:  # noqa: BLE001
        return {"status": ERROR, "issues": [],
                "error": f"金额校验执行异常：{str(e)[:160]}"}


def inspect_text(entity: Any, text: Optional[str],
                 evidence_pool: Optional[Sequence[str]] = None
                 ) -> Optional[Dict[str, Any]]:
    """读时投影：不一致/未核验都可见，且不用同案别处同值豁免本字段。

    读时与提交共用同一事实绑定；历史对象原文不改写，只附加状态。
    evidence_pool 用于历史报告：按该报告自己的版本事实基准复核，后续
    无关事实的新增/失效不改变历史时点结论。
    """
    report = validate_text(entity, text, None, evidence_pool=evidence_pool)
    if report["status"] == VERIFIED:
        return None
    if report["status"] == ERROR:
        return {"status": ERROR,
                "message": "金额核验未完成：" + (report.get("error") or "内部异常"),
                "issues": []}
    issues = list(report.get("issues") or [])
    # 仅“未点名口径且数值恰好是本案某权威字段值”的老文本不在阅读层判错；
    # 一旦绑定到具体口径（metricKey 非空），不因别处同值而免责。
    try:
        if evidence_pool is not None:
            facts = load_facts(entity, list(evidence_pool), active_only=False,
                               include_case=False)
        else:
            facts = load_facts(entity, None)
        kept = []
        for issue in issues:
            unbound = (issue.get("status") == UNVERIFIED
                       and not issue.get("metricKey"))
            supported = (bool(issue.get("value"))
                         and not issue.get("unsupported"))
            if unbound and supported:
                value = Decimal(str(issue["value"]))
                if any(f.value == value for f in facts):
                    continue
            kept.append(issue)
        issues = kept
    except Exception:  # noqa: BLE001
        pass
    if not issues:
        return None
    status = (MISMATCH if any(i.get("status") == MISMATCH for i in issues)
              else UNVERIFIED)
    messages = [i["reason"] for i in issues[:3] if i.get("reason")]
    message = ("金额与权威证据字段不一致，需更正：" + "；".join(messages)
               if status == MISMATCH
               else "金额未核验：" + "；".join(messages))
    return {"status": status, "message": message, "issues": issues[:4]}


# ---------------------------------------------------------------- 渲染

def format_money(value: Decimal) -> str:
    """确定性金额格式：整万元用万元表示，否则用元。"""
    try:
        value = Decimal(value)
    except InvalidOperation:
        return "待核实"
    if value == 0:
        return "0 元"
    if abs(value) >= Decimal(10000) and value % Decimal(10000) == 0:
        return f"{value / Decimal(10000):,.0f} 万元"
    if value == value.to_integral_value():
        return f"{value:,.0f} 元"
    return f"{value:,.2f} 元"


def render_fact(fact: MoneyFact) -> str:
    subject = f"（{fact.subject}）" if fact.subject else ""
    period = f"，期间 {fact.period}" if fact.period else ""
    return (f"{fact.label}{subject} {format_money(fact.value)}"
            f"（{fact.evidence_id}{period}）")


def verified_facts_summary(entity: Any, limit: int = 6) -> str:
    """用已核验事实生成确定性业务摘要（正文全部被移除时的诚实兜底）。"""
    try:
        facts = [f for f in load_facts(entity, None)
                 if f.metric_key != "credit_amount"]
        picked: List[MoneyFact] = []
        seen = set()
        for fact in facts:
            key = (fact.metric_key, fact.subject)
            if key in seen:
                continue
            seen.add(key)
            picked.append(fact)
            if len(picked) >= limit:
                break
        if not picked:
            return "本次调查的金额事实未通过核验，已保留证据与调查对象，请核对证据后重试。"
        return ("本次调查已核验金额事实：" +
                "；".join(render_fact(f) for f in picked) + "。")
    except Exception:  # noqa: BLE001
        return "本次调查的金额事实未通过核验，请核对证据后重试。"


_SENT_SPLIT = re.compile(r"(?<=[。；;!?！？\n])")


def has_amount_claim(text: str) -> bool:
    """文本是否包含金额主张（含无法解析但带币种/金额标记的疑似金额）。"""
    if not text:
        return False
    if parse_money(text):
        return True
    if _residual_amount_phrase(text):
        return True
    norm = _normalize(text)
    return any(w in norm for w in _RATIO_WORDS) and bool(_PCT_RE.search(norm))


def _has_amount_claim(text: str) -> bool:
    return has_amount_claim(text)


def sanitize_business_text(entity: Any, text: Optional[str]
                           ) -> Tuple[str, Dict[str, Any]]:
    """仅保留已核验金额句；未核验/不一致句移除并给出可读待核提示。

    - 无金额表述时原样返回（不改动无关内容）；
    - 代码围栏内若含金额载荷，整体视为技术载荷：核验通过则保留，否则
      移出业务正文并留痕（原始载荷仍在任务事件/审计中）；
    - 返回 stat 中的 partial=True 表明正文为部分完成，不冒充完整分析。
    """
    if not text:
        return text or "", {"status": VERIFIED, "removed": 0, "partial": False}
    if not _has_amount_claim(text):
        return text, {"status": VERIFIED, "removed": 0, "partial": False}
    parts = text.split("```")
    kept_all: List[str] = []
    issues: List[Dict[str, Any]] = []
    whole_status = VERIFIED
    for idx, part in enumerate(parts):
        if idx % 2 == 1:
            fence = "```" + part + "```"
            if not _has_amount_claim(part):
                kept_all.append(fence)
                continue
            rep = validate_text(entity, part, None)
            if rep["status"] == VERIFIED:
                kept_all.append(fence)
                continue
            whole_status = rep["status"]
            issues.extend(rep.get("issues") or [
                {"status": rep["status"],
                 "reason": rep.get("error") or "代码块金额未通过核验"}])
            kept_all.append("\n> 技术代码块中的金额载荷未通过核验，"
                            "已移至审计/技术视图，未混入已核验业务正文。\n")
            continue
        if not part:
            continue
        whole = validate_text(entity, part, None)
        if whole["status"] != VERIFIED:
            whole_status = whole["status"]
        kept: List[str] = []
        for sentence in _SENT_SPLIT.split(part):
            if not sentence or not sentence.strip():
                continue
            if not _has_amount_claim(sentence):
                kept.append(sentence)
                continue
            rep = validate_text(entity, sentence, None)
            if rep["status"] == VERIFIED:
                kept.append(sentence)
            else:
                issues.extend(rep.get("issues") or [])
                if rep["status"] == ERROR and rep.get("error"):
                    issues.append({"status": ERROR, "reason": rep["error"]})
        kept_all.append("".join(kept))
    body = "".join(kept_all).strip()
    if not issues:
        return text, {"status": VERIFIED, "removed": 0, "partial": False,
                      "issues": []}
    if not body:
        body = verified_facts_summary(entity)
    note = ("\n\n> 金额核验提示：有 "
            f"{len(issues)} 处金额表述未通过权威事实核验，已从已核验业务"
            "正文中移除；本次输出为**部分完成**，未核验原文保留在审计/"
            "技术视图。请以证据字段核对后再引用。")
    return body + note, {"status": whole_status, "removed": len(issues),
                         "partial": True, "issues": issues[:6]}


def summarize_issues(report: Dict[str, Any], limit: int = 3) -> str:
    """把校验结果转成给模型/审计看的可读原因。"""
    if report.get("status") == ERROR:
        return "金额校验未完成：" + (report.get("error") or "内部异常")
    parts: List[str] = []
    for issue in (report.get("issues") or [])[:limit]:
        expected = issue.get("expected") or []
        exp_txt = "、".join(
            f"{e.get('label') or e.get('metricKey')} {format_money(Decimal(e['value']))}"
            f"（{e.get('evidenceId')}）" for e in expected[:2])
        label = issue.get("phrase") or issue.get("reason") or "金额表述"
        status = issue.get("status")
        if status == MISMATCH:
            parts.append(f"{label} 与权威事实不符"
                         + (f"，应为 {exp_txt}" if exp_txt else "")
                         + (f"（{issue.get('reason')}）"
                            if issue.get("reason") else ""))
        elif status == UNVERIFIED:
            parts.append(f"{label} 未核验（{issue.get('reason')}）")
        else:
            parts.append(f"{label} 校验异常（{issue.get('reason')}）")
    if not parts:
        return "金额未通过核验"
    return "金额事实核验未通过，请按权威字段改写后重提：" + "；".join(parts)


def has_blocking_issue(report: Dict[str, Any],
                       allow_unverified: bool = False) -> bool:
    """提交门判定：MISMATCH/ERROR 总是阻断；UNVERIFIED 按调用方契约。"""
    status = (report or {}).get("status")
    if status in (MISMATCH, ERROR):
        return True
    if status == UNVERIFIED and not allow_unverified:
        return True
    return False


def audit_payload(report: Dict[str, Any]) -> Dict[str, Any]:
    return {"status": (report or {}).get("status"),
            "reason": summarize_issues(report or {}),
            "issues": ((report or {}).get("issues") or [])[:3],
            "error": (report or {}).get("error")}


def json_default(value: Any) -> Any:
    if isinstance(value, Decimal):
        return float(value)
    raise TypeError(type(value).__name__)
