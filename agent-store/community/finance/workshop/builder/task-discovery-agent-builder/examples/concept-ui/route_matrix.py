# -*- coding: utf-8 -*-
"""意图路由实测矩阵：真模型逐问验证路由识别（部署验收工具）。

数据与代码分离——问句矩阵来自 JSON 数据文件，加载顺序::

    1. route_matrix.json       部署方自备（gitignored，按 route_matrix.sample.json
                               的形状准备自己环境的问法集）
    2. route_matrix.sample.json 内置脱敏样例（数据形状的设计样例）

用法（需先按 model.example.json 配置 model.local.json）::

    PYTHONUTF8=1 python examples/concept-ui/route_matrix.py

逐条调用意图路由器，输出 期望/实际 路由对照与识别率。
离线回归口径（假模型）见 tests/fixtures/intent_eval.json，二者同步维护。
设计约束：不读任何密钥入码；凭据只来自本地配置；样例数据已脱敏。
"""
from __future__ import annotations

import json
import logging
from pathlib import Path

_TOOL_ROOT = Path(__file__).resolve().parent
_LOG = logging.getLogger(__name__)

from task_discovery_builder.deep_search import match_template  # noqa: E402
from task_discovery_builder.intent_eval import build_route_corpus  # noqa: E402
from task_discovery_builder.intent_router import build_intent_router  # noqa: E402
from task_discovery_builder.llm_extract import load_model_settings  # noqa: E402


def load_cases():
    """问句矩阵加载：部署自备数据优先，内置脱敏样例兜底。

    数据校验复用评测器口径（build_route_corpus）：缺字段、未知路由、
    重复问句一律拒绝（fail-closed）——验收工具不得对坏数据虚报通过。
    """
    for name in ("route_matrix.json", "route_matrix.sample.json"):
        path = _TOOL_ROOT / name
        if path.is_file():
            payload = json.loads(path.read_text(encoding="utf-8"))
            try:
                corpus = build_route_corpus(payload)
            except ValueError as exc:
                raise ValueError(f"{name} 数据非法") from exc
            _LOG.info("问句矩阵：%s（%d 条，校验通过）", name, len(corpus.cases))
            return corpus.cases
    raise ValueError("未找到问句矩阵数据文件（route_matrix.json / .sample.json）")


def main() -> int:
    settings = load_model_settings(_TOOL_ROOT / "model.local.json")
    router = build_intent_router(settings)
    if router is None:
        _LOG.error("LLM 未配置（model.local.json / TASK_DISCOVERY_LLM_*），无法实测。")
        return 1

    try:
        cases = load_cases()
    except ValueError as exc:
        _LOG.error("无法加载问句矩阵：%s", exc)
        return 2
    miss = 0
    for index, case in enumerate(cases, start=1):
        probe_hit = match_template(case.question) is not None
        result = router.route(case.question)
        actual = result.intent if result is not None else "None"
        ok = actual == case.expected_route
        miss += 0 if ok else 1
        mark = "OK " if ok else "MISS"
        via = "（探针已命中）" if probe_hit else ""
        _LOG.info("%s [%s→%s]%s 样例 %d", mark, case.expected_route, actual, via, index)

    _LOG.info("路由识别率：%d/%d", len(cases) - miss, len(cases))
    return 0 if miss == 0 else 2


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    raise SystemExit(main())
