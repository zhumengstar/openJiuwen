"""审核资产输出门禁（FEAT-001 US-007）。

所有面向客户的文本与音频在输出前必须通过门禁：调用方提交运行绑定内的
结构化节点、话术引用和受控变量（不接受自由文本）；门禁沿运行绑定的
DependencyManifest 解析节点与话术，校验状态与变量，定位语音版本，返回
可审计输出记录。未知引用、未审核或停用状态、绑定外内容、变量校验失败、
语音不匹配一律拒绝——不返回可播放文本或音频，不生成替代自由文本
（安全降级话术的选择属于 FEAT-004）。
"""

from __future__ import annotations

from pydantic import Field

from .errors import OUT_OF_MANIFEST, DialogueGovernanceError
from .models import AssetRef, GovernanceModel, NodeRef
from .release import RunManager
from .render import render_script


class GateRequest(GovernanceModel):
    """结构化门禁请求：不接受自由文本，只接受精确引用与受控变量。"""

    run_id: str = Field(min_length=1)
    node_ref: NodeRef
    script_ref: AssetRef
    variables: dict[str, str | int] = Field(default_factory=dict)
    basis: str = Field(min_length=1)


class OutputRecord(GovernanceModel):
    """成功放行的可审计输出记录：流程—节点—话术—文本—语音五层追溯。"""

    run_id: str
    flow_id: str
    flow_version: int
    node_id: str
    node_version: int
    script_id: str
    script_version: int
    rendered_text: str
    voice_id: str
    voice_version: int
    basis: str


class GateDenial(GovernanceModel):
    """拒绝记录：稳定原因码 + 可审计信息，无可播放内容。"""

    run_id: str
    code: str
    message: str


def gate_output(manager: RunManager, request: GateRequest) -> OutputRecord:
    """执行输出门禁；拒绝时抛 DialogueGovernanceError（稳定原因码）。"""
    binding = manager.binding(request.run_id)
    node = manager.resolve_node(binding, request.node_ref)
    script = manager.resolve_script(binding, request.script_ref)

    # 话术必须属于该节点的资产引用（节点→话术归属关系受 Manifest 约束）
    pinned_ids = {(ref.asset_id, ref.version) for ref in node.asset_refs}
    if (request.script_ref.asset_id, request.script_ref.version) not in pinned_ids:
        raise DialogueGovernanceError(
            OUT_OF_MANIFEST,
            f"话术 {request.script_ref.asset_id} 不属于节点 "
            f"{node.node_id} v{node.version} 的登记资产")

    outcome = render_script(
        manager.store, script, dict(request.variables))
    voice = manager.resolve_voice(binding, script)

    return OutputRecord(
        run_id=request.run_id,
        flow_id=binding.flow_ref.flow_id,
        flow_version=binding.flow_ref.version,
        node_id=request.node_ref.node_id,
        node_version=request.node_ref.version,
        script_id=script.script_id,
        script_version=script.version,
        rendered_text=outcome.text,
        voice_id=voice.voice_id,
        voice_version=voice.version,
        basis=request.basis,
    )


def gate_output_checked(manager: RunManager,
                        request: GateRequest) -> dict:
    """门禁的判定式封装：released/denied 二态，拒绝记录稳定原因码。"""
    try:
        record = gate_output(manager, request)
    except DialogueGovernanceError as exc:
        return {"outcome": "denied",
                "denial": GateDenial(
                    run_id=request.run_id, code=exc.code,
                    message=exc.message).model_dump()}
    return {"outcome": "released", "record": record.model_dump()}
