"""单元测试：pipeline_step 事件发射 + record.judgement_mode 字段。

通过 monkeypatch mock 掉 AIDE / LLM / PaddleOCR，直接驱动 _analyze_serial 和
analyze_image_stream 的生成器，检查 progress_store 中的 pipeline_steps 状态机。
"""
import os
import sys
import json
import types
import time

import pytest

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))


@pytest.fixture
def app_ctx(tmp_path, monkeypatch):
    """初始化 app 模块上下文，重定向 config 路径到 tmp_path。"""
    import config_manager

    settings_file = tmp_path / "settings.json"
    scenarios_file = tmp_path / "scenario_configs.json"
    monkeypatch.setattr(config_manager, "SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr(config_manager, "SCENARIO_CONFIGS_FILE", str(scenarios_file))
    monkeypatch.setattr(config_manager, "CONFIG_DIR", str(tmp_path))

    if not settings_file.exists():
        with open(settings_file, "w") as f:
            json.dump(dict(config_manager.DEFAULT_SETTINGS), f)
    if not scenarios_file.exists():
        with open(scenarios_file, "w") as f:
            json.dump({"scenarios": {}}, f)

    for mod in ("config_manager", "app"):
        if mod in sys.modules:
            del sys.modules[mod]
    import config_manager as cm2
    monkeypatch.setattr(cm2, "SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr(cm2, "SCENARIO_CONFIGS_FILE", str(scenarios_file))
    monkeypatch.setattr(cm2, "CONFIG_DIR", str(tmp_path))
    fresh_cm = cm2.ConfigManager()
    import app as app_module
    monkeypatch.setattr(app_module, "config_manager", fresh_cm)
    return app_module


def _drain(gen):
    """消费生成器，返回 complete 事件的 record。"""
    record = None
    for chunk in gen:
        if chunk.get("type") == "complete":
            record = chunk.get("record")
    return record


def test_parallel_record_has_judgement_mode(app_ctx, monkeypatch):
    """并行模式 record 必须含 judgement_mode='parallel'。"""
    app = app_ctx
    # 确保主设置为 parallel
    app.config_manager.save_settings({"judgement_mode": "parallel"})

    # mock detectors 字典为空，跳过真实模型加载
    monkeypatch.setitem(app.detectors, "AIDE", {"ready": False, "dimension": "ai_generated"})
    # mock LLMJudge 避免真实调用

    class _FakeJudge:
        def __init__(self, *a, **kw):
            pass

        @staticmethod
        def evaluate(*a, **kw):
            return {"risk_level": "low", "explanation": "mock"}
    monkeypatch.setattr(app, "LLMJudge", _FakeJudge)
    # 跳过 LLM 配置要求
    monkeypatch.setattr(app.config_manager, "get_effective_settings",
                        lambda sid: {"judgement_mode": "parallel", "llm_api_key": "test", "enabled_detectors": None})

    record = _drain(app.analyze_image_stream(
        "/tmp/nonexistent.jpg", "test.jpg", "default",
        enable_llm_judgement=True, task_id="task-parallel-1", record_id="rec1",
    ))
    assert record is not None
    assert record.get("judgement_mode") == "parallel"


def test_serial_record_has_judgement_mode(app_ctx, monkeypatch):
    """串行模式 record 必须含 judgement_mode='serial'。"""
    app = app_ctx
    monkeypatch.setattr(app.config_manager, "get_effective_settings",
                        lambda sid: {
                            "judgement_mode": "serial",
                            "llm_api_key": "test",
                            "paddleocr_crop_enabled": False,  # 跳过 PaddleOCR
                            "serial_thresholds": {"all": {"fake": 0.6, "real": 0.3},
                                                  "aide": {"fake": 0.6, "real": 0.3},
                                                  "doctamper": {"fake": 0.55, "real": 0.25}},
                            "post_filter_enabled": True,
                            "post_filter_mean_threshold": 0.5,
                            "post_filter_max_threshold": 0.8,
                            "merge_scope_rules_into_prompt": False,
                            "vlm_scope_rules": "",
                            "enabled_detectors": None,
                        })
    # mock AIDE 未就绪 → mean=max=0 → decision=real
    monkeypatch.setitem(app.detectors, "AIDE", {"ready": False, "dimension": "ai_generated"})
    # mock LLMJudge

    class _FakeJudge:
        def __init__(self, *a, **kw):
            pass

        @staticmethod
        def evaluate(*a, **kw):
            return {"risk_level": "low", "explanation": "mock"}
    monkeypatch.setattr(app, "LLMJudge", _FakeJudge)

    record = _drain(app.analyze_image_stream(
        "/tmp/nonexistent.jpg", "test.jpg", "default",
        enable_llm_judgement=True, task_id="task-serial-1", record_id="rec2",
    ))
    assert record is not None
    assert record.get("judgement_mode") == "serial"


def test_parallel_pipeline_steps_emitted(app_ctx, monkeypatch):
    """并行模式 progress_store 必须有 3 步 pipeline_steps，最终全 done 或 skipped。"""
    app = app_ctx
    monkeypatch.setattr(app.config_manager, "get_effective_settings",
                        lambda sid: {"judgement_mode": "parallel", "llm_api_key": "", "enabled_detectors": None})
    monkeypatch.setitem(app.detectors, "AIDE", {"ready": False, "dimension": "ai_generated"})

    task_id = "task-parallel-2"
    _drain(app.analyze_image_stream(
        "/tmp/nonexistent.jpg", "test.jpg", "default",
        enable_llm_judgement=False, task_id=task_id, record_id="rec3",
    ))

    entry = app.progress_store.get(task_id)
    assert entry is not None
    assert entry["judgement_mode"] == "parallel"
    steps = entry["pipeline_steps"]
    assert len(steps) == 3
    assert [s["step_id"] for s in steps] == ["small_model", "llm_judge", "summary"]
    # llm_judge 因为没 api_key 应该被 skipped
    assert steps[1]["status"] == "skipped"
    # small_model / summary 必须 done
    assert steps[0]["status"] == "done"
    assert steps[2]["status"] == "done"


def test_serial_pipeline_steps_emitted(app_ctx, monkeypatch):
    """串行模式 progress_store 必须有 5 步 pipeline_steps。"""
    app = app_ctx
    monkeypatch.setattr(app.config_manager, "get_effective_settings",
                        lambda sid: {
                            "judgement_mode": "serial",
                            "llm_api_key": "test",
                            "paddleocr_crop_enabled": False,
                            "serial_thresholds": {"all": {"fake": 0.6, "real": 0.3},
                                                  "aide": {"fake": 0.6, "real": 0.3},
                                                  "doctamper": {"fake": 0.55, "real": 0.25}},
                            "post_filter_enabled": True,
                            "post_filter_mean_threshold": 0.5,
                            "post_filter_max_threshold": 0.8,
                            "merge_scope_rules_into_prompt": False,
                            "vlm_scope_rules": "",
                            "enabled_detectors": None,
                        })
    monkeypatch.setitem(app.detectors, "AIDE", {"ready": False, "dimension": "ai_generated"})

    class _FakeJudge:
        def __init__(self, *a, **kw):
            pass

        @staticmethod
        def evaluate(*a, **kw):
            return {"risk_level": "low", "explanation": "mock"}
    monkeypatch.setattr(app, "LLMJudge", _FakeJudge)

    task_id = "task-serial-2"
    _drain(app.analyze_image_stream(
        "/tmp/nonexistent.jpg", "test.jpg", "default",
        enable_llm_judgement=True, task_id=task_id, record_id="rec4",
    ))

    entry = app.progress_store.get(task_id)
    assert entry is not None
    assert entry["judgement_mode"] == "serial"
    steps = entry["pipeline_steps"]
    assert len(steps) == 5
    assert [s["step_id"] for s in steps] == ["paddle_ocr", "small_model", "vlm_first", "post_filter", "summary"]
    # AIDE 未就绪 → mean=0 → decision=real → vlm_first/post_filter 应 skipped
    assert steps[0]["status"] == "done"  # paddle_ocr
    assert steps[1]["status"] == "done"  # small_model
    assert steps[2]["status"] == "skipped"  # vlm_first
    assert steps[3]["status"] == "done"  # post_filter (即使 skipped VLM 也会跑一次)
    assert steps[4]["status"] == "done"  # summary


def test_pipeline_steps_skipped_when_no_vlm(app_ctx, monkeypatch):
    """serial 模式 AIDE 直接判 fake（mean>=fake_th），vlm_first/post_filter 中 vlm_first skipped。"""
    app = app_ctx
    monkeypatch.setattr(app.config_manager, "get_effective_settings",
                        lambda sid: {
                            "judgement_mode": "serial",
                            "llm_api_key": "test",
                            "paddleocr_crop_enabled": False,
                            "serial_thresholds": {"all": {"fake": 0.6, "real": 0.3},
                                                  "aide": {"fake": 0.6, "real": 0.3},
                                                  "doctamper": {"fake": 0.55, "real": 0.25}},
                            "post_filter_enabled": True,
                            "post_filter_mean_threshold": 0.5,
                            "post_filter_max_threshold": 0.8,
                            "merge_scope_rules_into_prompt": False,
                            "vlm_scope_rules": "",
                            "enabled_detectors": None,
                        })

    # mock AIDE detect 返回 prob_fake=0.9 → decision=fake
    class _FakeResult:
        prob_fake = 0.9
        verdict = "fake"
        detail = "mock"
        dimension = "ai_generated"
        detector_name = "AIDE"

    class _FakeAIDE:
        @staticmethod
        def detect(path):
            return _FakeResult()

        @staticmethod
        def detect_crops(path, crops):
            return {"mean": 0.9, "max": 0.95, "field_details": []}
    monkeypatch.setitem(app.detectors, "AIDE", {"ready": True, "dimension": "ai_generated", "adapter": _FakeAIDE()})

    class _FakeJudge:
        def __init__(self, *a, **kw):
            pass

        @staticmethod
        def evaluate(*a, **kw):
            return {"risk_level": "low", "explanation": "mock"}
    monkeypatch.setattr(app, "LLMJudge", _FakeJudge)

    task_id = "task-serial-3"
    _drain(app.analyze_image_stream(
        "/tmp/nonexistent.jpg", "test.jpg", "default",
        enable_llm_judgement=True, task_id=task_id, record_id="rec5",
    ))

    entry = app.progress_store.get(task_id)
    steps = entry["pipeline_steps"]
    # mean=0.9 >= fake_th=0.6 → decision=fake → vlm_first skipped, post_filter done
    assert steps[2]["status"] == "skipped"  # vlm_first
    assert steps[3]["status"] == "done"  # post_filter
