"""
引擎注册表与路由解析模块 (Engine Registry & Routing)
==================================================

读取 engines.yaml 注册 6 个可编排的底层风控引擎；对客户诉求做
**规则关键词评分路由**（无大模型也可命中），命中后返回：

    RouteResult(engine_id, label, matched_keywords, score, params)

- 关键词表权重越高越强（3=强，2=中，1=弱）；
- 多引擎命中时取加权总分最高者；同分按注册顺序（liqrisk→…→entity）；
- 客户消息中常见数量词（如「5000 家企业」）会尝试映射到该引擎默认参数
  （n_samples / n_events 等可解析数字字段），解析失败用默认值。

本模块不含计量逻辑；大模型精化在 llm_routing() 中实现（未配置则直接
使用规则结果），保证任何环境都有有效输出。
"""

import logging
import os
import re
from dataclasses import dataclass

import yaml

logger = logging.getLogger(__name__)

# 注册表默认路径（与本模块同目录）
DEFAULT_REGISTRY_PATH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "engines.yaml")

# 仓库 community 根（本文件位于 community/finance/scenario/risk-llm-coach/agent/coach/）
_COMMUNITY_ROOT = os.path.abspath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "..", "..")
)
SCENARIO_ROOT = os.path.join(_COMMUNITY_ROOT, "finance", "scenario")

# 引擎默认注册顺序（平局优先级）
_DEFAULT_ORDER = ["liqrisk", "mktrisk", "oprisk", "ftp", "debt", "entity"]

# 可解析为整数的自然语言数量词（数字在前或带单位）
_NUMBER_RE = re.compile(r"(\d[\d,]*)")

# 数量词单位 → 可映射的参数字段候选（按引擎 defaults 键启发式）
_SAMPLE_FIELDS = (
    "n_samples",
    "n_events",
    "n_assets",
    "n_customers",
    "n_loans",
    "n_deposits",
    "n_trading",
    "n_banking",
    "n_units",
    "n_kris",
)


@dataclass
class EngineSpec:
    """单引擎注册信息"""

    id: str
    label: str
    engine_package: str
    agent_dir: str
    doc_dir: str
    keywords: dict[str, int]
    defaults: dict[str, object]


@dataclass
class RouteResult:
    """路由结果"""

    engine_id: str
    label: str
    matched_keywords: list[str]
    score: int
    params: dict[str, object]
    routed_by: str = "rule"
    """routed_by: rule=关键词规则；llm=大模型精化；llm_fallback=大模型失败回退规则"""

    def summary(self) -> dict:
        """返回可序列化摘要。"""
        return {
            "engine_id": self.engine_id,
            "label": self.label,
            "matched_keywords": self.matched_keywords,
            "score": int(self.score),
            "params": self.params,
            "routed_by": self.routed_by,
        }


def load_registry(path: str = None) -> dict[str, EngineSpec]:
    """加载引擎注册表，返回 {engine_id: EngineSpec}。"""
    path = path or DEFAULT_REGISTRY_PATH
    with open(path, encoding="utf-8") as f:
        raw = yaml.safe_load(f)
    specs: dict[str, EngineSpec] = {}
    for item in raw.get("engines", []):
        eid = item["id"]
        specs[eid] = EngineSpec(
            id=eid,
            label=item.get("label", eid),
            engine_package=item["engine_package"],
            agent_dir=os.path.join(SCENARIO_ROOT, item["agent_dir"]),
            doc_dir=os.path.join(SCENARIO_ROOT, item["doc_dir"]),
            keywords=item.get("keywords", {}),
            defaults=dict(item.get("defaults", {})),
        )
    if not specs:
        raise ValueError("engines.yaml 未注册任何引擎")
    return specs


def _extract_number(text: str) -> int | None:
    """从消息中抽取第一个数量词（纯数字）。"""
    match = _NUMBER_RE.search(text)
    if not match:
        return None
    try:
        return int(match.group(1).replace(",", ""))
    except ValueError:
        return None


def _apply_number_param(text: str, spec: EngineSpec) -> dict[str, object]:
    """把消息中的数量词映射到该引擎第一个可解释的默认规模字段。"""
    params = dict(spec.defaults)
    number = _extract_number(text)
    if number is not None:
        for key in _SAMPLE_FIELDS:
            if key in params:
                params[key] = number
                break
    return params


def route_by_rules(message: str, registry: dict[str, EngineSpec] = None) -> RouteResult:
    """关键词规则路由：逐引擎统计命中权重，取最高分。"""
    registry = registry or load_registry()
    best_eid: str | None = None
    best_score = 0
    best_hits: list[str] = []
    text = (message or "").strip().upper()

    for eid in _DEFAULT_ORDER:
        if eid not in registry:
            continue
        spec = registry[eid]
        hits = [kw for kw in spec.keywords if kw.upper() in text]
        score = sum(spec.keywords[kw] for kw in hits)
        if score > best_score:
            best_score = score
            best_eid = eid
            best_hits = hits

    if best_eid is None or best_score <= 0:
        raise ValueError(
            "未能识别到可编排的风险主题，请补充风险类别关键词（例如：流动性、"
            "市场风险/VaR、操作风险、FTP 定价、债项违约、企业评级）"
        )

    spec = registry[best_eid]
    logger.info("规则路由命中：%s（关键词 %s，得分 %d）", best_eid, best_hits, best_score)
    return RouteResult(
        engine_id=best_eid,
        label=spec.label,
        matched_keywords=best_hits,
        score=best_score,
        params=_apply_number_param(message, spec),
        routed_by="rule",
    )


def route_message(message: str, llm_parser=None, registry: dict[str, EngineSpec] = None) -> RouteResult:
    """编排入口：规则路由为基础，可选 LLM 精化参数（失败不影响）。

    参数:
        llm_parser: callable(message, RouteResult) -> RouteResult；未提供时纯规则。
    """
    result = route_by_rules(message, registry)
    if llm_parser is not None:
        try:
            refined = llm_parser(message, result)
            if refined is not None:
                result = refined
        except Exception as exc:  # noqa: BLE001
            logger.warning("LLM 路由精化失败，沿用规则结果：%s", exc)
            result.routed_by = "llm_fallback"
    return result
