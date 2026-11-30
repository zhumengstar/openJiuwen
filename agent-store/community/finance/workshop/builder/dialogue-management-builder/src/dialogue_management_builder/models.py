"""Dialogue 治理层严格模型：流程→节点→资产三级版本树。

版本关系（owner 已确认）：
  外呼流程版本 FlowRef(flow_id, version)
    └─ 精确引用可复用节点版本 NodeRef(node_id, version)
         └─ 精确引用话术/受控模板/语音版本 AssetRef(asset_id, version)

- 已发布内容不可原地修改：任何内容变化必须登记为新版本（append-only）；
- content_sha256 由存储层对版本内容计算，作为审计摘要（不含生命周期状态）；
- 人工审核在 Builder 外部完成，以 ``approved`` 状态作为可审计输入进入概念机。
"""

from __future__ import annotations

import hashlib
import json
from enum import Enum
from typing import Literal, Optional

from pydantic import BaseModel, ConfigDict, Field

SCHEMA_VERSION = "1.0"

DataMarker = Literal["synthetic", "anonymized", "poc"]


class AssetStatus(str, Enum):
    """资产生命周期：人工审核在 Builder 外完成，状态作为可审计输入。"""

    DRAFT = "draft"
    APPROVED = "approved"
    RETIRED = "retired"


class GovernanceModel(BaseModel):
    """所有 Dialogue 治理实体的公共约束：禁止未声明字段；携带内容审计摘要。"""

    model_config = ConfigDict(extra="forbid")

    content_sha256: str = ""

    def content_payload(self) -> dict:
        """参与 content_sha256 的语义内容（排除生命周期状态与摘要自身）。"""
        payload = self.model_dump(exclude={"status", "content_sha256"})
        return json.loads(json.dumps(payload, ensure_ascii=False, default=str))

    def content_digest(self) -> str:
        canonical = json.dumps(
            self.content_payload(), ensure_ascii=False, sort_keys=True,
            separators=(",", ":"))
        return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


class AssetRef(GovernanceModel):
    """对任意受治理资产的精确版本引用。"""

    asset_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    kind: Literal["script", "template", "voice", "cluster"] = "script"


class NodeRef(GovernanceModel):
    """对可复用节点精确版本的引用。"""

    node_id: str = Field(min_length=1)
    version: int = Field(ge=1)


class FlowRef(GovernanceModel):
    """对外呼流程精确版本的引用。"""

    flow_id: str = Field(min_length=1)
    version: int = Field(ge=1)


class VarDecl(GovernanceModel):
    """受控变量声明：话术只允许填充预先声明的变量。"""

    name: str = Field(min_length=1)
    type: Literal["str", "int", "date"] = "str"
    required: bool = True
    pattern: Optional[str] = None


class ControlledTemplate(GovernanceModel):
    """受控变量模板：模板文本中仅允许出现已声明变量的占位符。"""

    template_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    text: str
    variables: list[VarDecl] = Field(default_factory=list)
    data_marker: DataMarker = "synthetic"


class VoiceAsset(GovernanceModel):
    """预生成语音引用：必须与话术文本版本匹配才可播放。"""

    voice_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    audio_format: str = "wav"
    matched_script_id: str = Field(min_length=1)
    matched_script_version: int = Field(ge=1)
    data_marker: DataMarker = "synthetic"


class ScriptAsset(GovernanceModel):
    """审核话术：文本版本 + 所属话术簇 + 适用动作 + 可选模板/语音绑定。

    usage 区分「第一次说」（first）与「重复说」（repeat）；profile_tags 为
    画像定向标签（含 default 兜底），供决策层针对性选择（FEAT-002）。
    """

    script_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    cluster_id: str = Field(min_length=1)
    action: str = Field(min_length=1)
    status: AssetStatus = AssetStatus.DRAFT
    text: str = Field(min_length=1)
    usage: Literal["first", "repeat"] = "first"
    profile_tags: list[str] = Field(default_factory=lambda: ["default"])
    template_ref: Optional[AssetRef] = None
    voice: Optional[VoiceAsset] = None
    data_marker: DataMarker = "synthetic"


class ScriptCluster(GovernanceModel):
    """话术簇：同一沟通动作下的审核话术集合，供策略层（FEAT-002）挑选。"""

    cluster_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    name: str = Field(min_length=1)
    description: str = ""
    data_marker: DataMarker = "synthetic"


class ReusableNode(GovernanceModel):
    """可复用对话节点：投诉、非本人等跨流程处理单元的独立版本。"""

    node_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    purpose: str = Field(min_length=1)
    node_type: Literal["stage_main", "special_global"] = "stage_main"
    actions: list[str] = Field(default_factory=list)
    asset_refs: list[AssetRef] = Field(default_factory=list)
    status: AssetStatus = AssetStatus.DRAFT
    data_marker: DataMarker = "synthetic"


class StageBinding(GovernanceModel):
    """业务阶段骨架中的一段：业务阶段名 → 精确节点版本。"""

    stage: str = Field(min_length=1)
    node_ref: NodeRef


class CallFlow(GovernanceModel):
    """外呼流程版本：业务阶段骨架 + 精确节点版本引用，不枚举意图组合。"""

    flow_id: str = Field(min_length=1)
    version: int = Field(ge=1)
    title: str = Field(min_length=1)
    entry_stage: str = Field(min_length=1)
    stages: list[StageBinding] = Field(min_length=1)
    status: AssetStatus = AssetStatus.DRAFT
    data_marker: DataMarker = "synthetic"


class DependencyManifest(GovernanceModel):
    """运行依赖快照：发布时固化的完整精确依赖，不可变，回放依据。"""

    flow_ref: FlowRef
    node_refs: list[NodeRef]
    asset_refs: list[AssetRef]
    data_marker: DataMarker = "synthetic"


ENTITY_KINDS: dict[str, type[GovernanceModel]] = {
    "script": ScriptAsset,
    "cluster": ScriptCluster,
    "template": ControlledTemplate,
    "voice": VoiceAsset,
    "node": ReusableNode,
    "flow": CallFlow,
}
