"""
对话编排器 (Risk LLM Coach Coordinator)
=======================================

把客户一句话诉求编排为：意图路由 → 子进程执行引擎 → 结果讲解：

    handle_message(message) -> {
        "reply": 自然语言讲解（LLM 或规则回退）,
        "intent": {engine_id, label, matched_keywords, score, params, routed_by},
        "result": 引擎统一结果（summary/sections/narrative/charts...）,
        "help":   未识别意图时的能力说明（可选）
    }

本模块不做计量；全部数据为模拟合成，仅供学习演示。
"""

import logging

from . import llm as coach_llm
from .llm import LLMConfig
from .registry import EngineSpec, RouteResult, load_registry, route_message
from .runner import run_engine

logger = logging.getLogger(__name__)

DEFAULT_MAX_MESSAGE = 2000

# 欢迎/帮助文案模板
HELP_TEXT = (
    "我可以调用 6 个银行风控引擎做**教学模拟计量**，可输入如：\n"
    '- 流动性："看看流动性覆盖率 LCR 是否达标" / "活期存款挤兑压力"\n'
    '- 市场："算一下组合的 10 天 VaR 与标准法资本" / "交易账户压力测试"\n'
    '- 操作："操作风险新标准法资本是多少" / "有哪些欺诈损失事件"\n'
    '- FTP："帮我做一笔 FTP 定价和客户盈利分析"\n'
    '- 债项违约："对 5000 笔债券做违约概率与评分卡"\n'
    '- 企业评级："给 3000 家企业主体做评级评分"\n'
    '您也可以带规模，例如"生成 200 家客户"。\n'
)


def _shorten(text: str, limit: int = DEFAULT_MAX_MESSAGE) -> str:
    """对客户消息截断防超长。"""
    return (text or "").strip()[:limit]


def _route_params(route: RouteResult, registry: dict[str, EngineSpec]) -> dict:
    """合并规则参数：仅保留注册表 defaults 中存在的键。"""
    spec = registry[route.engine_id]
    merged = dict(spec.defaults)
    merged.update({k: v for k, v in route.params.items() if k in spec.defaults})
    return merged


def handle_message(
    message: str,
    registry: dict[str, EngineSpec] = None,
    llm_config: LLMConfig | None = None,
    artifacts_root: str = None,
) -> dict:
    """编排一条客户消息。

    返回结构见模块 docstring；任何异常都会被捕获并转成可读错误文本。
    """
    registry = registry or load_registry()
    llm_config = llm_config or LLMConfig.from_env()
    text = _shorten(message)

    # 1) 路由（规则 + LLM 精化）
    try:
        route = route_message(
            text,
            llm_parser=(lambda m, r: coach_llm.refine_route(m, r, registry, llm_config))
            if llm_config.configured
            else None,
            registry=registry,
        )
    except ValueError as exc:
        return {"reply": f"{HELP_TEXT}\n> 解析说明：{exc}", "help": True}
    except Exception as exc:  # noqa: BLE001
        logger.exception("路由异常")
        return {"reply": f"意图解析异常：{exc}", "help": True}

    params = _route_params(route, registry)

    # 2) 执行引擎（子进程）
    result = run_engine(route.engine_id, params, artifacts_root=artifacts_root)

    # 3) 结果讲解
    if result.get("error"):
        reply = f"「{route.label}」执行失败：{result['error']}\n可尝试减小模拟规模，或换一个风险主题。"
        explain = {"source": "none", "model": None, "text": reply}
    else:
        explain = coach_llm.chat_explain(route, result, llm_config)

    return {
        "reply": explain["text"],
        "reply_source": explain["source"],
        "reply_model": explain.get("model"),
        "intent": route.summary(),
        "result": result,
        "help": False,
    }


def engine_help(registry: dict[str, EngineSpec] = None) -> list:
    """返回引擎能力清单（供前端展示可路由主题）。"""
    registry = registry or load_registry()
    out = []
    for eid, spec in registry.items():
        top = sorted(spec.keywords.items(), key=_weight_key, reverse=True)[:6]
        out.append({"id": eid, "label": spec.label, "keywords": [kw for kw, _w in top]})
    return out


def _weight_key(item):
    """关键词权重排序键（item=(keyword, weight)）。"""
    return item[1]
