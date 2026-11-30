"""
大模型交互模块（LLM Router & Chat）
===================================

- ``refine_route(message, route, registry, config)``：将规则路由结果与客户
  消息交给大模型精化（抽取数值规模/修正引擎），失败返回 None（沿用规则）；
- ``chat_explain(route, result, config)``：对引擎计量结果生成自然语言讲解，
  未配置/失败时回退模板拼接（任何环境都有输出）。

环境变量沿用仓库约定：``MAAS_*`` 优先、``LLM_*`` 兜底。

⚠️ 大模型输出仅作讲解辅助，不替代任何监管口径；全部数据为模拟合成。
"""

import json
import logging
import os
from dataclasses import dataclass

logger = logging.getLogger(__name__)

DEFAULT_API_BASE = "__YOUR_BASE_URL__"
DEFAULT_MODEL = "__YOUR_MODEL_DEPLOYMENT_ID__"
DEFAULT_TIMEOUT = 120
DEFAULT_TEMPERATURE = 0.2


@dataclass
class LLMConfig:
    """大模型配置（教练端复用 MAAS/LLM 环境约定）"""

    api_base: str = DEFAULT_API_BASE
    api_key: str = ""
    model: str = DEFAULT_MODEL
    temperature: float = DEFAULT_TEMPERATURE
    timeout: int = DEFAULT_TIMEOUT
    enabled: bool = True

    @property
    def configured(self) -> bool:
        return (
            self.enabled
            and bool(self.api_key)
            and not self.api_key.startswith("__YOUR_")
            and bool(self.model)
            and not self.model.startswith("__YOUR_")
        )

    @classmethod
    def from_env(cls) -> "LLMConfig":
        return cls(
            api_base=os.getenv("MAAS_BASE_URL", os.getenv("LLM_API_BASE", DEFAULT_API_BASE)),
            api_key=os.getenv("MAAS_API_KEY", os.getenv("LLM_API_KEY", "__YOUR_API_KEY__")),
            model=os.getenv("MAAS_MODEL", os.getenv("LLM_MODEL", DEFAULT_MODEL)),
            temperature=float(os.getenv("LLM_TEMPERATURE", DEFAULT_TEMPERATURE)),
            timeout=int(os.getenv("LLM_TIMEOUT", DEFAULT_TIMEOUT)),
            enabled=os.getenv("LLM_ENABLED", "true").lower() != "false",
        )


def _chat_once(system: str, user: str, config: LLMConfig) -> str | None:
    """OpenAI 兼容单轮对话，异常返回 None。"""
    try:
        from openai import OpenAI  # 惰性导入
    except ImportError:
        logger.info("未安装 openai，走本地回退")
        return None
    try:
        client = OpenAI(base_url=config.api_base, api_key=config.api_key)
        resp = client.chat.completions.create(
            model=config.model,
            messages=[
                {"role": "system", "content": system},
                {"role": "user", "content": user},
            ],
            temperature=config.temperature,
            timeout=config.timeout,
        )
        return (resp.choices[0].message.content or "").strip() or None
    except Exception as exc:  # noqa: BLE001
        logger.warning("大模型调用失败：%s", exc)
        return None


def _extract_json(text: str | None) -> dict | None:
    """从 LLM 输出中提取 JSON 对象（容忍 ```json 围栏）。"""
    if not text:
        return None
    start = text.find("{")
    end = text.rfind("}")
    if start < 0 or end <= start:
        return None
    try:
        return json.loads(text[start: end + 1])
    except json.JSONDecodeError as exc:
        logger.warning("LLM JSON 解析失败：%s", exc)
        return None


def refine_route(message: str, route, registry, config: LLMConfig | None = None):
    """大模型精化规则路由：输出 engine_id 与 params 覆盖，失败返回 None。

    返回:
        RouteResult | None：None 表示精化失败，调用方沿用规则结果。
    """
    config = config or LLMConfig.from_env()
    if not config.configured:
        return None
    engines_desc = "\n".join(f"- {eid}: {spec.label}（参数示例：{spec.defaults}）" for eid, spec in registry.items())
    system = (
        "你是银行风控助手路由解析器。根据客户诉求从下列可用风控引擎中选择最合适"
        "的一个并抽取模拟规模参数。只输出 JSON："
        '{"engine_id": "...", "reason": "简短原因", "params_override": {"字段": 值}}。'
        "参数字段必须取自该引擎 defaults 中的键。不编造。"
    )
    user = (
        f"可用引擎：\n{engines_desc}\n"
        f"规则预选：{route.engine_id}（{route.label}）\n"
        f"客户诉求：{message}\n"
        "请给出 engine_id（可纠正预选）与参数覆盖，无额外参数时 params_override 为空对象。"
    )
    payload = _extract_json(_chat_once(system, user, config))
    if not payload:
        return None
    target_id = payload.get("engine_id") or route.engine_id
    if target_id not in registry:
        target_id = route.engine_id
    params = dict(route.params)
    overrides = payload.get("params_override") or {}
    for k, v in overrides.items():
        if k in registry[target_id].defaults and isinstance(v, (int, float)):
            params[k] = int(v) if isinstance(registry[target_id].defaults[k], int) else float(v)
    route.engine_id = target_id
    route.label = registry[target_id].label
    route.params = params
    route.routed_by = "llm"
    logger.info("LLM 路由精化：%s（reason=%s）", target_id, payload.get("reason"))
    return route


def build_explain_prompt(route, result: dict) -> str:
    """根据计量结果构造讲解提示词。"""
    cards = "\n".join(f"- {c['name']}：{c['value']}" for c in result.get("summary_rows", []))
    sections = "\n".join(f"- {s['title']}" for s in result.get("sections", [])[:8])
    return (
        "以下是银行风控引擎的模拟计量结果摘要，请用客户易懂的中文做一段"
        " 250 字以内的结论讲解（先给一句总体判断，再点出最关键 2~3 个指标含义，"
        "最后给一条提示）。不要编造摘要之外的数字；说明数据为教学模拟。\n\n"
        f"【引擎】{route.label}\n"
        f"【关键指标】\n{cards or '（无）'}\n"
        f"【明细章节】\n{sections or '（无）'}\n"
    )


def _fallback_explain(route, result: dict) -> str:
    """内置讲解模板（未配置/调用失败时回退）。"""
    cards = result.get("summary_rows", [])[:6]
    lines = [f"已为您完成「{route.label}」的模拟计量（教学演示数据）。"]
    if cards:
        lines.append("关键结果：")
        for c in cards:
            lines.append(f"- {c['name']}：{c['value']}")
    lines.append("结果仅供学习演示，不可直接用于银行生产合规与监管报送。")
    return "\n".join(lines)


def chat_explain(route, result: dict, config: LLMConfig | None = None) -> dict:
    """对结果生成自然语言讲解。返回 {"source","model","text"}。"""
    config = config or LLMConfig.from_env()
    if config.configured:
        text = _chat_once(
            "你是银行风控顾问，讲解务必准确、克制，不编造数字。", build_explain_prompt(route, result), config
        )
        if text:
            return {"source": "llm", "model": config.model, "text": text}
    return {"source": "fallback", "model": None, "text": _fallback_explain(route, result)}
