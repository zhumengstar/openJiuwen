"""FEAT-001 T002：受控模板渲染与语音绑定回归。

覆盖 VER-003（只替换声明位置+审计摘要）、VER-004（四类变量失败）、
VER-005（语音版本匹配/缺失/不匹配）。
"""

from __future__ import annotations

import pytest

from conftest import SAMPLE_DIR
from dialogue_management_builder.errors import (
    VAR_FORMAT_INVALID, VAR_MISSING, VAR_TYPE_MISMATCH, VAR_UNKNOWN,
    VOICE_MISSING, VOICE_MISMATCH, DialogueGovernanceError,
)
from dialogue_management_builder.models import ScriptAsset
from dialogue_management_builder.render import render_script, resolve_voice
from dialogue_management_builder.store import VersionedStore


def build_store(tmp_path) -> VersionedStore:
    store = VersionedStore(tmp_path / "store")
    for kind, filename in {
        "cluster": "clusters.json", "template": "templates.json",
        "script": "scripts.json", "voice": "voices.json",
        "node": "nodes.json", "flow": "flows.json",
    }.items():
        store.load_json_file(kind, SAMPLE_DIR / filename)
    return store


class TestControlledRender:
    """TEST-003/004：合法渲染确定；四类非法变量明确失败。"""

    @staticmethod
    def test_legal_render_is_deterministic_and_audited(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-002", 1))
        first = render_script(store, script,
                              {"due_amount": 1200, "due_date": "2026-09-20"})
        second = render_script(store, script,
                               {"due_amount": 1200, "due_date": "2026-09-20"})
        assert first.text == second.text
        assert first.text == "您的账户有一笔1200元欠款将于2026-09-20到期，请及时处理。"
        assert first.template_id == "TPL-REM-002" and first.template_version == 1
        assert first.variables_used == ["due_amount", "due_date"]

    @staticmethod
    def test_missing_required_variable(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-002", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            render_script(store, script, {"due_amount": 1200})
        assert excinfo.value.code == VAR_MISSING

    @staticmethod
    def test_unknown_variable(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-002", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            render_script(store, script,
                          {"due_amount": 1200, "due_date": "2026-09-20",
                           "bonus": "1"})
        assert excinfo.value.code == VAR_UNKNOWN

    @staticmethod
    def test_type_mismatch(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-002", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            render_script(store, script,
                          {"due_amount": "很多", "due_date": "2026-09-20"})
        assert excinfo.value.code == VAR_TYPE_MISMATCH

    @staticmethod
    def test_format_invalid(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-002", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            render_script(store, script,
                          {"due_amount": 1200, "due_date": "2030-01-01"})
        assert excinfo.value.code == VAR_FORMAT_INVALID

    @staticmethod
    def test_static_script_without_template(tmp_path):
        """无模板话术：原样输出，不引入任何变量替换。"""
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-NOT-001", 1))
        outcome = render_script(store, script, {"whatever": "x"})
        assert outcome.text == script.text
        assert outcome.template_id is None and outcome.variables_used == []


class TestVoiceBinding:
    """TEST-005：语音缺失/不匹配即失败，匹配则解析到版本。"""

    @staticmethod
    def test_resolves_matching_voice(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-REM-001", 1))
        voice = resolve_voice(store, script)
        assert voice.voice_id == "V-REM-001" and voice.version == 1

    @staticmethod
    def test_missing_voice_rejected(tmp_path):
        store = build_store(tmp_path)
        script = ScriptAsset.model_validate(store.get("script", "SK-CLAR-002", 1))
        with pytest.raises(DialogueGovernanceError) as excinfo:
            resolve_voice(store, script)
        assert excinfo.value.code == VOICE_MISSING

    @staticmethod
    def test_version_mismatch_rejected(tmp_path):
        store = build_store(tmp_path)
        record = dict(store.get("script", "SK-REM-001", 1))
        record["version"] = 2  # 语音登记仍绑定 v1 → 不匹配
        script = ScriptAsset.model_validate(record)
        with pytest.raises(DialogueGovernanceError) as excinfo:
            resolve_voice(store, script)
        assert excinfo.value.code == VOICE_MISMATCH
