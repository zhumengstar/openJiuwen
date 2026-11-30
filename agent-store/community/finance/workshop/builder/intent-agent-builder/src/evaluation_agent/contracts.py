"""意图预测载荷契约（Data Part 结构化标签 + NO_MATCH 显式标记 + schema_version）。

载荷契约与通道契约（A2A 传输约定）分离：本模块只定义意图场景的预测输出结构，
由 Intent 场景与 Developer 生成模板共同维护。本期为 additive 首版；后续变更必须
保持 ``schema_version`` 主版本向后兼容。

NO_MATCH 采用显式标记字段表示（计划风险项记录：若 Developer 模板选择空列表语义，
由 L2 契约版本对齐调整）。
"""

from __future__ import annotations

from typing import Any

from finance_builder_base.contracts import ContractModel
from pydantic import Field, model_validator

PAYLOAD_SCHEMA_VERSION = "1.0"
SUPPORTED_PAYLOAD_MAJOR = PAYLOAD_SCHEMA_VERSION.split(".")[0]

#: 期望 Intent 中的保留标记：样本期望"不匹配任何标准 Intent"。
EXPECTED_NO_MATCH = "NO_MATCH"


class PayloadContractError(ValueError):
    """预测输出违反载荷契约（属于待测 Agent 的业务级错误）。"""


class IntentPrediction(ContractModel):
    """待测 Agent 在意图识别样本上的结构化预测输出（Data Part 载荷）。"""

    schema_version: str = Field(pattern=r"^\d+\.\d+$")
    labels: tuple[str, ...] = ()
    no_match: bool = False

    @model_validator(mode="after")
    def validate_no_match_marker(self) -> IntentPrediction:
        if self.no_match and self.labels:
            raise ValueError("no_match prediction may not carry labels")
        if not self.no_match and not self.labels:
            raise ValueError("prediction without labels must set no_match explicitly")
        return self


def encode_prediction(labels: tuple[str, ...] | list[str], *, no_match: bool = False) -> dict[str, Any]:
    """按载荷契约生成 Data Part 内容（含 schema_version）。"""
    return IntentPrediction(
        schema_version=PAYLOAD_SCHEMA_VERSION,
        labels=tuple(labels),
        no_match=no_match,
    ).model_dump(mode="json")


def parse_prediction(data: Any) -> IntentPrediction:
    """解析并校验 Data Part 载荷；违反契约时抛出 PayloadContractError。"""
    if not isinstance(data, dict):
        raise PayloadContractError("prediction data part must be a structured mapping")
    version = data.get("schema_version")
    if not isinstance(version, str) or not version:
        raise PayloadContractError("prediction payload is missing schema_version")
    if version.split(".")[0] != SUPPORTED_PAYLOAD_MAJOR:
        raise PayloadContractError("prediction payload has an unsupported schema_version")
    try:
        return IntentPrediction.model_validate(data)
    except ValueError as exc:
        raise PayloadContractError("prediction payload violates the payload contract") from exc


def judge_match(prediction: IntentPrediction, expected_intents: tuple[str, ...]) -> bool:
    """按期望 Intent 判定预测是否正确（含 NO_MATCH 双向判定）。"""
    if expected_intents == (EXPECTED_NO_MATCH,):
        return prediction.no_match
    if prediction.no_match:
        return False
    return set(prediction.labels) == set(expected_intents)
