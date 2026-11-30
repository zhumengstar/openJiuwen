"""append-only 版本化 JSON 存储：按 (kind, id, version) 寻址，重复读取结果一致。

- 每个实体种类对应存储根下的一个 JSON 文件（items 数组）；
- 登记即追加：同 (id, version) 重复登记被拒绝（IMMUTABLE_VIOLATION），
  已发布内容的任何变化都必须登记为新版本；
- content_sha256 在登记时对语义内容计算并写回记录，作为审计摘要；
- 存储只管版本与寻址，不做业务校验（审核状态/闭包/门禁属上层模块）。
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Optional, TypeVar

from .errors import (
    DialogueGovernanceError, IMMUTABLE_VIOLATION,
    UNKNOWN_REF,
)
from .models import ENTITY_KINDS, GovernanceModel

T = tuple[str, str, int]  # (kind, id, version)

EntityT = TypeVar("EntityT", bound=GovernanceModel)


class VersionedStore:
    """文件版 append-only 版本库。root 即存储根目录。"""

    def __init__(self, root: Path) -> None:
        self._root = Path(root)
        self._records: dict[str, list[dict]] = {k: [] for k in ENTITY_KINDS}
        self._index: dict[T, dict] = {}

    # -- 读取 ---------------------------------------------------------------

    @property
    def root(self) -> Path:
        return self._root

    def get(self, kind: str, entity_id: str, version: int) -> dict:
        """按精确版本读取原始记录；不存在即 UNKNOWN_REF（失败关闭语义）。"""
        record = self._index.get((kind, entity_id, version))
        if record is None:
            raise DialogueGovernanceError(
                UNKNOWN_REF,
                f"{kind}/{entity_id} v{version} 不在已登记版本中",
                field=f"{kind}_id")
        return record

    def get_model(self, kind: str, entity_id: str, version: int) -> GovernanceModel:
        return ENTITY_KINDS[kind].model_validate(self.get(kind, entity_id, version))

    def latest_version(self, kind: str, entity_id: str) -> Optional[int]:
        versions = [v for (k, i, v) in self._index if k == kind and i == entity_id]
        return max(versions) if versions else None

    def all(self, kind: str) -> list[dict]:
        return list(self._records[kind])

    # -- 登记 ---------------------------------------------------------------

    def register(self, kind: str, entity: GovernanceModel) -> GovernanceModel:
        """登记一个精确版本；同 (id, version) 重复即违反 append-only。"""
        id_field = _id_field(kind)
        entity_id = getattr(entity, id_field)
        version = int(getattr(entity, "version"))
        key: T = (kind, entity_id, version)
        if key in self._index:
            raise DialogueGovernanceError(
                IMMUTABLE_VIOLATION,
                f"{kind}/{entity_id} v{version} 已登记，内容变化必须登记为新版本")
        record = entity.model_dump(exclude={"content_sha256"})
        record["content_sha256"] = entity.content_digest()
        record = ENTITY_KINDS[kind].model_validate(record)
        self._records[kind].append(record.model_dump())
        self._index[key] = record.model_dump()
        return record

    def load_json_file(self, kind: str, path: Path) -> int:
        """从 JSON 文件（items 数组）批量登记，返回登记数量。"""
        payload = json.loads(Path(path).read_text(encoding="utf-8"))
        items = payload.get("items", []) if isinstance(payload, dict) else payload
        model_cls = ENTITY_KINDS[kind]
        count = 0
        for item in items:
            self.register(kind, model_cls.model_validate(item))
            count += 1
        return count


def _id_field(kind: str) -> str:
    if kind not in ENTITY_KINDS:
        raise DialogueGovernanceError(UNKNOWN_REF, f"未知实体种类 {kind}")
    return {
        "script": "script_id", "cluster": "cluster_id",
        "template": "template_id", "voice": "voice_id",
        "node": "node_id", "flow": "flow_id",
    }[kind]
