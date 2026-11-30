"""FEAT-001 T001：严格模型、append-only 版本库与合成样例资产回归。

覆盖 VER-001（稳定 ID/版本、重复读取一致）与 VER-002（合成标注、脱敏边界）。
"""

from __future__ import annotations

import json
import re

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.errors import (
    DialogueGovernanceError, IMMUTABLE_VIOLATION,
)
from dialogue_management_builder.models import ScriptAsset
from dialogue_management_builder.store import VersionedStore

SAMPLE_FILES = {
    "cluster": "clusters.json",
    "template": "templates.json",
    "script": "scripts.json",
    "voice": "voices.json",
    "node": "nodes.json",
    "flow": "flows.json",
}


def build_sample_store(tmp_path) -> VersionedStore:
    store = VersionedStore(tmp_path / "store")
    for kind, filename in SAMPLE_FILES.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    return store


class TestVersionedStore:
    """TEST-001：稳定 ID/版本寻址、重复读取一致、append-only 不可违反。"""

    @staticmethod
    def test_register_and_read_consistent(tmp_path):
        store = build_sample_store(tmp_path)
        first = store.get("script", "SK-REM-001", 1)
        second = store.get("script", "SK-REM-001", 1)
        assert first == second, "相同版本重复读取必须结果一致"
        assert first["content_sha256"], "登记时应写入内容审计摘要"

    @staticmethod
    def test_duplicate_register_rejected(tmp_path):
        store = build_sample_store(tmp_path)
        again = ScriptAsset.model_validate(
            store.get("script", "SK-REM-001", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            store.register("script", again)
        assert excinfo.value.code == IMMUTABLE_VIOLATION

    @staticmethod
    def test_unknown_ref_fails_closed(tmp_path):
        store = build_sample_store(tmp_path)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            store.get("script", "SK-NOPE", 1)
        assert excinfo.value.code == "UNKNOWN_REF"

    @staticmethod
    def test_new_version_appends_and_keeps_old(tmp_path):
        store = build_sample_store(tmp_path)
        old = ScriptAsset.model_validate(store.get("script", "SK-REM-001", 1))
        new = old.model_copy(update={"version": 2, "status": "draft",
                                     "content_sha256": ""})
        store.register("script", new)
        assert store.get("script", "SK-REM-001", 1)["text"] == old.text
        assert store.latest_version("script", "SK-REM-001") == 2

    @staticmethod
    def test_content_sha_covers_content_not_status(tmp_path):
        store = build_sample_store(tmp_path)
        record = store.get("script", "SK-REM-001", 1)
        promoted = ScriptAsset.model_validate(record).model_copy(
            update={"status": "retired"})
        rehashed = promoted.content_digest()
        assert rehashed == record["content_sha256"], \
            "生命周期状态变化不改变内容摘要（内容不变则摘要不变）"


class TestSampleAssetsHygiene:
    """TEST-002：VER-002——样例显式合成标注；页面/导出无敏感与宿主信息。"""

    @staticmethod
    def test_all_items_marked_synthetic():
        for kind, filename in SAMPLE_FILES.items():
            payload = json.loads((SAMPLE_DIR / filename).read_text(encoding="utf-8"))
            for item in payload["items"]:
                assert item.get("data_marker") == "synthetic", (
                    f"{filename}/{item} 缺少合成数据标注")

    @staticmethod
    def test_no_sensitive_or_host_info():
        blob_parts = []
        for filename in SAMPLE_FILES.values():
            blob_parts.append(
                (SAMPLE_DIR / filename).read_text(encoding="utf-8"))
        blob = "\n".join(blob_parts)
        assert not re.search(r"[A-Za-z]:\\\\", blob), "不得包含宿主绝对路径"
        assert not re.search(r"(?i)(api[_-]?key|password|secret|authorization)",
                             blob), "不得包含凭据标记"
        assert not re.search(r"\b1[3-9]\d{9}\b", blob), "不得包含手机号"
        assert "真实客户" not in blob
