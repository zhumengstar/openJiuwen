"""受控模板渲染与语音绑定解析（FEAT-001 US-002）。

边界：渲染只替换已声明变量占位符，绝不生成或改写其他文本；
变量缺失/未声明/类型/格式不符、语音缺失或不匹配，一律稳定错误码失败，
不产生任何可播放结果。
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Optional

from .errors import (
    RESOLUTION_FAILED,
    VAR_FORMAT_INVALID, VAR_MISSING, VAR_TYPE_MISMATCH, VAR_UNKNOWN,
    VOICE_MISSING, VOICE_MISMATCH, DialogueGovernanceError,
)
from .models import ScriptAsset, VarDecl, VoiceAsset
from .store import VersionedStore

_PLACEHOLDER = re.compile(r"\{([A-Za-z_][A-Za-z0-9_]*)\}")
_DATE_PATTERN = re.compile(r"^\d{4}-\d{2}-\d{2}$")
_INT_PATTERN = re.compile(r"^-?\d+$")


def verified_asset(store: VersionedStore, kind: str, entity_id: str,
                   version: int) -> dict:
    """读取精确依赖并核对登记摘要；缺失或损坏统一失败关闭。"""
    try:
        record = store.get(kind, entity_id, version)
        entity = store.get_model(kind, entity_id, version)
        if entity.content_digest() != record.get("content_sha256"):
            raise ValueError("content digest mismatch")
    except (DialogueGovernanceError, ValueError) as exc:
        raise DialogueGovernanceError(
            RESOLUTION_FAILED,
            f"运行绑定依赖缺失或损坏：{kind}/{entity_id} v{version}") from exc
    return record


@dataclass
class RenderOutcome:
    """确定性渲染结果 + 审计摘要（模板版本与实际使用的变量名）。"""

    text: str
    script_id: str
    script_version: int
    template_id: Optional[str] = None
    template_version: Optional[int] = None
    variables_used: list[str] = field(default_factory=list)


def _check_type(decl: VarDecl, value) -> None:
    if decl.type == "int" and not _INT_PATTERN.match(str(value)):
        raise DialogueGovernanceError(
            VAR_TYPE_MISMATCH, f"变量 {decl.name} 应为整数", field=decl.name)
    if decl.type == "date" and not _DATE_PATTERN.match(str(value)):
        raise DialogueGovernanceError(
            VAR_TYPE_MISMATCH, f"变量 {decl.name} 应为 YYYY-MM-DD 日期",
            field=decl.name)


def _check_declared(decl: VarDecl, value) -> None:
    if decl.pattern and not re.match(decl.pattern, str(value)):
        raise DialogueGovernanceError(
            VAR_FORMAT_INVALID, f"变量 {decl.name} 不满足格式约束",
            field=decl.name)


def render_script(store: VersionedStore, script: ScriptAsset,
                  variables: Optional[dict] = None) -> RenderOutcome:
    """渲染一条话术：只替换已声明变量占位符，输出确定文本与审计摘要。"""
    variables = dict(variables or {})
    variables_used: list[str] = []
    template = None
    if script.template_ref is not None:
        record = verified_asset(store, "template", script.template_ref.asset_id,
                                script.template_ref.version)
        template = record  # 已登记的受控模板
        declared: dict[str, VarDecl] = {
            v["name"]: VarDecl.model_validate(v) for v in template["variables"]}
        placeholders = set(_PLACEHOLDER.findall(template["text"]))
        unknown_placeholders = placeholders - set(declared)
        if unknown_placeholders:
            raise DialogueGovernanceError(
                VAR_UNKNOWN,
                f"模板文本含未声明占位符：{sorted(unknown_placeholders)}")
        unknown_values = set(variables) - set(declared)
        if unknown_values:
            raise DialogueGovernanceError(
                VAR_UNKNOWN, f"传入了未声明变量：{sorted(unknown_values)}")
        for name, decl in declared.items():
            if name in variables:
                _check_type(decl, variables[name])
                _check_declared(decl, variables[name])
            elif decl.required:
                raise DialogueGovernanceError(
                    VAR_MISSING, f"缺少必填变量 {name}", field=name)

        def _substitute(match: re.Match) -> str:
            name = match.group(1)
            variables_used.append(name)
            return str(variables[name])

        text = _PLACEHOLDER.sub(_substitute, template["text"])
        outcome = RenderOutcome(
            text=text, script_id=script.script_id,
            script_version=script.version,
            template_id=template["template_id"],
            template_version=template["version"],
            variables_used=sorted(set(variables_used)))
    else:
        text = script.text
        outcome = RenderOutcome(text=text, script_id=script.script_id,
                                script_version=script.version)
    leftovers = _PLACEHOLDER.findall(outcome.text)
    if leftovers:
        raise DialogueGovernanceError(
            VAR_MISSING, f"渲染后仍存在未填充占位符：{leftovers}")
    return outcome


def resolve_voice(store: VersionedStore, script: ScriptAsset) -> VoiceAsset:
    """解析可播放语音：缺失或不匹配文本版本即失败，不返回替代内容。"""
    if script.voice is None:
        raise DialogueGovernanceError(
            VOICE_MISSING, f"话术 {script.script_id} v{script.version} 未绑定语音")
    if (script.voice.matched_script_id != script.script_id
            or script.voice.matched_script_version != script.version):
        raise DialogueGovernanceError(
            VOICE_MISMATCH,
            f"语音绑定与话术版本不匹配：{script.script_id} v{script.version}")
    registered = verified_asset(store, "voice", script.voice.voice_id,
                                script.voice.version)
    if (registered["matched_script_id"] != script.script_id
            or registered["matched_script_version"] != script.version):
        raise DialogueGovernanceError(
            VOICE_MISMATCH, "语音登记记录与话术绑定不一致")
    return VoiceAsset.model_validate(registered)
