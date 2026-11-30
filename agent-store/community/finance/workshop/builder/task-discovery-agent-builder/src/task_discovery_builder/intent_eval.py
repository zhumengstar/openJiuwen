"""意图路由评测集与评测器（FEAT-011）：路由决策的 P/R/F1 量化。

复用 FEAT-009 评测方法论：夹具标注「期望路由」（11 个需求方确认问法 +
范围外语料 + 快路径正例），对任意路由器计算 accuracy 与按类 P/R/F1；
LLM 不可用（route 返回 None）按未决断计入 fallback 并显式标注，
不冒充 LLM 口径。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any

ROUTE_COMMITMENT = "commitment-tracking"
ROUTE_PERSONAL = "personal-schedule"
ROUTE_OUT_OF_SCOPE = "out-of-scope"
ROUTE_FALLBACK = "fallback"  # route() 返回 None：LLM 不可用/判别失败
ROUTES: tuple[str, ...] = (ROUTE_COMMITMENT, ROUTE_PERSONAL, ROUTE_OUT_OF_SCOPE)


class RouteCorpusValidationError(ValueError):
    """评测夹具形状或标注非法。"""


@dataclass(frozen=True)
class RouteCase:
    question: str
    expected_route: str
    source: str = ""


@dataclass(frozen=True)
class RouteCorpus:
    cases: tuple[RouteCase, ...]


@dataclass(frozen=True)
class RouteDiff:
    question: str
    expected: str
    predicted: str
    backend: str
    ok: bool


@dataclass(frozen=True)
class RouteReport:
    accuracy: float
    per_class: dict[str, dict[str, float]]
    fallback_cases: int
    diffs: tuple[RouteDiff, ...] = field(default_factory=tuple)


def build_route_corpus(raw: dict[str, Any]) -> RouteCorpus:
    """夹具 → RouteCorpus；expected_route 必须是三路由枚举之一。"""

    cases_raw = raw.get("cases") if isinstance(raw, dict) else None
    if not isinstance(cases_raw, list) or not cases_raw:
        raise RouteCorpusValidationError("评测夹具需要非空 cases 列表")
    cases: list[RouteCase] = []
    seen: set[str] = set()
    for item in cases_raw:
        if not isinstance(item, dict):
            raise RouteCorpusValidationError("cases 条目必须是对象")
        question = str(item.get("question", "")).strip()
        expected = str(item.get("expected_route", "")).strip()
        if not question:
            raise RouteCorpusValidationError("question 不能为空")
        if expected not in ROUTES:
            raise RouteCorpusValidationError(
                f"expected_route 必须是 {ROUTES} 之一：{expected or '缺失'}"
            )
        if question in seen:
            raise RouteCorpusValidationError(f"评测问句重复：{question}")
        seen.add(question)
        cases.append(RouteCase(question=question, expected_route=expected,
                               source=str(item.get("source", ""))))
    return RouteCorpus(cases=tuple(cases))


def evaluate_router(router: Any, corpus: RouteCorpus) -> RouteReport:
    """对任意路由器（route → IntentResult|None）计算路由 P/R/F1。

    预测口径：IntentResult.intent 为预测路由；None 记为 fallback
    （未决断），计入 fallback_cases 并按错判处理。
    """

    diffs: list[RouteDiff] = []
    fallback_cases = 0
    correct = 0
    for case in corpus.cases:
        result = router.route(case.question)
        if result is None:
            predicted = ROUTE_FALLBACK
            backend = "fallback"
            fallback_cases += 1
        else:
            predicted = str(getattr(result, "intent", "")) or ROUTE_FALLBACK
            backend = str(getattr(result, "backend", "llm"))
        ok = predicted == case.expected_route
        if ok:
            correct += 1
        diffs.append(RouteDiff(question=case.question, expected=case.expected_route,
                               predicted=predicted, backend=backend, ok=ok))

    total = len(corpus.cases)
    per_class: dict[str, dict[str, float]] = {}
    for route in ROUTES:
        tp = sum(1 for d in diffs
                 if d.predicted == route and d.expected == route)
        fp = sum(1 for d in diffs
                 if d.predicted == route and d.expected != route)
        fn = sum(1 for d in diffs
                 if d.predicted != route and d.expected == route)
        precision = tp / (tp + fp) if tp + fp else 0.0
        recall = tp / (tp + fn) if tp + fn else 0.0
        f1 = (2 * precision * recall / (precision + recall)
              if precision + recall else 0.0)
        per_class[route] = {
            "precision": precision, "recall": recall, "f1": f1,
            "support": sum(1 for d in diffs if d.expected == route),
        }
    return RouteReport(
        accuracy=correct / total if total else 0.0,
        per_class=per_class,
        fallback_cases=fallback_cases,
        diffs=tuple(diffs),
    )
