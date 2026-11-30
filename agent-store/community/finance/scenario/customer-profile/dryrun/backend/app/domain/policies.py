"""规则中心及版本化政策。

确定性规则承担事实计算、RFM/生命周期、评分、NBA 资格、TTL、关系 readiness、权限和幂等，
不交给模型自由裁决。首期用类型化可测试政策/规则函数与存储。
"""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime
from typing import Any, Protocol

from app.core.clock import to_utc
from app.domain.contracts import IntentPolicy


class RulePolicyRow(Protocol):
    """政策行消费所需的最小投影（结构化，不绑定 ORM 类型）。

    覆盖 select_active_policy 的窗口/版本选择与 *_from_row 的参数解析；
    仅声明本模块实际读取的字段，避免把 ORM 私有细节带进领域层。
    """

    @property
    def policy_id(self) -> str:
        ...

    @property
    def version(self) -> int:
        ...

    @property
    def status(self) -> str:
        ...

    @property
    def effective_from(self) -> datetime | None:
        ...

    @property
    def effective_to(self) -> datetime | None:
        ...

    @property
    def params(self) -> dict[str, Any]:
        ...


# 内置政策默认参数（可被 RulePolicy 表覆盖）
DEFAULT_INTENT_TTL_DAYS = 30
DEFAULT_REVIEW_TTL_DAYS = 14
SCORE_POLICY_ID = "R-NBA-score"
DEFAULT_SCORE_THRESHOLD = 55

# （R14-RULE-PARAMETER-SCHEMA-GATE）：已知政策 kind 的
# 类型化参数 schema——提案/激活前按此校验，非法类型与边界在进入 active 前拒绝，
# 不把 int() 类型错误留到权威重算时才暴露（人工批准不替代参数合法性校验）。
# 未知 kind 无 schema：参数须为扁平 str/int/float/bool（探针类政策可注册），
# 仍拒绝嵌套/list/dict 与已知 kind 的未知键（版本/kind 不一致输入）。
RULE_PARAM_SCHEMAS: dict[str, dict[str, tuple[type, int | float, int | float]]] = {
    "intent_ttl": {
        "ttl_days": (int, 1, 3650),
        "review_ttl_days": (int, 1, 3650),
        "tag_ttl_hours": (int, 1, 87600),
    },
    "score_gate": {
        "threshold": (int, 0, 100),
        "generation": (int, 1, 10_000),
    },
    # retention 政策参数化——类别三档+期限+保管位置。
    # str 字段的 lo/hi 占位 0/0（不参与范围比较，类型校验已拒绝 bool/错误类型）。
    "retention": {
        "category": (str, 0, 0),  # evidence | audit | memory（值域在 API 层枚举校验）
        "retention_days": (int, 1, 36500),
        "location": (str, 0, 0),
    },
    # rfm_config 标量参数——R/F/M 三窗口、金额字段、
    # 币种、范围口径（嵌套键 event_types/bins/lifecycle_map 走形状表校验）。
    "rfm_config": {
        "recency_days": (int, 1, 3650),
        "frequency_days": (int, 1, 3650),
        "monetary_days": (int, 1, 3650),
        "amount_field": (str, 0, 0),
        "currency": (str, 0, 0),
        "family_scope": (str, 0, 0),  # self | family（值域在消费方校验）
    },
}

# rfm_config 参数含嵌套结构（list/dict），标量 schema
# 之外按形状白名单校验——防把任意嵌套塞进 params（版本/kind 不一致输入同样拒绝）。
RULE_NESTED_PARAM_SHAPES: dict[str, dict[str, str]] = {
    "rfm_config": {
        "event_types": "list[str]",  # 参与事件类型列表（非空，去重口径=customer+type）
        "bins": "dict[str, list[number]]",  # R/F/M 分档边界（升序）
        "lifecycle_map": "dict[str, str]",  # R{r}F{f}M{m} → 生命周期阶段
    },
}
_SCALAR_TYPES = (str, int, float, bool)
# mypy 提示：运行时校验 val 与 expected 类型一致后再比较；窄化为 int | float
_NumberT = (int, float)


def _validate_nested_shape(kind: str, key: str, val: object) -> None:
    """嵌套参数形状校验。

    形状白名单：list[str] / dict[str, str] / dict[str, list[number]]。
    只接受这三种（rfm_config 的 event_types/bins/lifecycle_map），
    其它嵌套结构一律拒绝（版本/kind 不一致输入不进入 active）。
    """
    shape = RULE_NESTED_PARAM_SHAPES[kind][key]
    if shape == "list[str]":
        if not isinstance(val, list) or not all(isinstance(x, str) for x in val) or not val:
            raise ValueError(f"params.{key}: must be non-empty list[str] for kind {kind}")
    elif shape == "dict[str, str]":
        if not isinstance(val, dict) or not all(isinstance(k, str) and isinstance(v, str) for k, v in val.items()):
            raise ValueError(f"params.{key}: must be dict[str, str] for kind {kind}")
    elif shape == "dict[str, list[number]]":
        if not isinstance(val, dict):
            raise ValueError(f"params.{key}: must be dict[str, list[number]] for kind {kind}")
        for k, edges in val.items():
            if not isinstance(k, str) or not isinstance(edges, list):
                raise ValueError(f"params.{key}.{k}: must be list of numbers for kind {kind}")
            for edge in edges:
                if isinstance(edge, bool) or not isinstance(edge, (int, float)):
                    raise ValueError(f"params.{key}.{k}: bin edges must be numbers")
    else:  # pragma: no cover - 形状表内部错误，防御性拒绝
        raise ValueError(f"params.{key}: unsupported internal shape {shape}")


def validate_rule_params(kind: str, params: dict[str, Any]) -> None:
    """校验规则参数：类型错误/越界/未知键在提案时即抛错。

    - 已知 kind：键必须匹配 RULE_PARAM_SCHEMAS[kind]，缺键走政策默认（可选参数），
      未知键拒绝（防止把 intent_ttl 参数塞进 score_gate 等版本/kind 不一致输入）。
    - 未知 kind：仅允许扁平标量值（兼容测试/治理探针），嵌套结构拒绝。
    - bool 是 int 子类：schema 声明 int 时显式排除 bool（True 不是合法 TTL）。
    - rfm_config 嵌套键按 RULE_NESTED_PARAM_SHAPES 形状白名单校验
      （list[str]/dict[str,str]/dict[str,list[number]]），标量键走常规校验。
    """
    schema = RULE_PARAM_SCHEMAS.get(kind)
    if schema is None:
        # rfm_config 为已知嵌套 kind，没有标量 schema
        nested = RULE_NESTED_PARAM_SHAPES.get(kind)
        if nested is not None:
            for key, val in params.items():
                if key not in nested:
                    raise ValueError(f"params.{key}: unknown parameter for kind {kind}")
                _validate_nested_shape(kind, key, val)
            return
        for key, val in params.items():
            if not isinstance(key, str):
                raise ValueError(f"params.{key}: key must be string")
            if not isinstance(val, _SCALAR_TYPES):
                raise ValueError(f"params.{key}: unsupported type {type(val).__name__} for unknown kind {kind}")
        return
    for key, val in params.items():
        if key not in schema:
            # rfm_config 走嵌套形状表（上面的 None 分支只覆盖无标量 schema 的 kind；
            # 已知 kind + 嵌套键的兜底在嵌套表中命中后直接形状校验）
            nested = RULE_NESTED_PARAM_SHAPES.get(kind, {})
            if key in nested:
                _validate_nested_shape(kind, key, val)
                continue
            raise ValueError(f"params.{key}: unknown parameter for kind {kind}")
        expected, lo, hi = schema[key]
        if isinstance(val, bool) and expected is not bool:
            raise ValueError(f"params.{key}: must be {expected.__name__}, got bool")
        if not isinstance(val, expected):
            raise ValueError(f"params.{key}: must be {expected.__name__}, got {type(val).__name__}")
        # str 字段不做数值范围比较（retention.category/location 的
        # lo/hi 占位 0/0 仅为 schema 类型元组形状；值域枚举在消费方/API 层校验）。
        if isinstance(val, _NumberT) and not (lo <= val <= hi):
            raise ValueError(f"params.{key}: value {val} out of range [{lo}, {hi}]")


@dataclass(frozen=True)
class ScorePolicy:
    policy_id: str
    version: int
    threshold: int
    generation: int = 1


def select_active_policy(
    policies: Sequence[RulePolicyRow], at: datetime, *, policy_id: str | None = None
) -> RulePolicyRow | None:
    """在生效窗口 [from,to) 内选择适用的最高版本政策（不按匹配顺序错误选无关配置）。"""
    at = to_utc(at)
    candidates = []
    for p in policies:
        if policy_id is not None and p.policy_id != policy_id:
            continue
        if p.status != "active":
            continue
        if p.effective_from is not None and at < to_utc(p.effective_from):
            continue
        if p.effective_to is not None and at >= to_utc(p.effective_to):
            continue
        candidates.append(p)
    if not candidates:
        return None
    return max(candidates, key=lambda p: p.version)


def intent_policy_from_row(row: RulePolicyRow | None, fallback: IntentPolicy | None = None) -> IntentPolicy:
    fallback = fallback or IntentPolicy()
    if row is None:
        return fallback
    params = row.params or {}
    return IntentPolicy(
        policy_id=row.policy_id or fallback.policy_id,
        version=row.version or fallback.version,
        ttl_days=int(params.get("ttl_days", fallback.ttl_days)),
        review_ttl_days=int(params.get("review_ttl_days", fallback.review_ttl_days)),
        # 政策参数可显式配 tag_ttl_hours（默认未配置走 ttl_days）
        tag_ttl_hours=(
            int(params["tag_ttl_hours"]) if params.get("tag_ttl_hours") is not None else fallback.tag_ttl_hours
        ),
    )


def score_policy_from_row(row: RulePolicyRow | None) -> ScorePolicy:
    if row is None:
        return ScorePolicy(SCORE_POLICY_ID, 1, DEFAULT_SCORE_THRESHOLD)
    params = row.params or {}
    return ScorePolicy(
        policy_id=row.policy_id or SCORE_POLICY_ID,
        version=row.version or 1,
        threshold=int(params.get("threshold", DEFAULT_SCORE_THRESHOLD)),
        generation=int(params.get("generation", row.version or 1)),
    )
