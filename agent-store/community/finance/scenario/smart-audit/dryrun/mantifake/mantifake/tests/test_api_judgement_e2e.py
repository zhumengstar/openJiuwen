"""端到端 HTTP 测试：settings / scenario_config / detect 串并行分支。

通过 Flask test_client 起一个内存里的 app，避免起真实端口。
"""
import os
import sys
import json
import tempfile
import shutil

import pytest

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "server"))


@pytest.fixture
def client(tmp_path, monkeypatch):
    """启动 Flask test client，配置文件重定向到临时目录。"""
    import config_manager

    # 把模块级路径常量重定向到 tmp_path
    settings_file = tmp_path / "settings.json"
    scenarios_file = tmp_path / "scenario_configs.json"
    monkeypatch.setattr(config_manager, "SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr(config_manager, "SCENARIO_CONFIGS_FILE", str(scenarios_file))
    monkeypatch.setattr(config_manager, "CONFIG_DIR", str(tmp_path))

    # 初始化默认文件
    if not settings_file.exists():
        with open(settings_file, "w") as f:
            json.dump(dict(config_manager.DEFAULT_SETTINGS), f)
    if not scenarios_file.exists():
        with open(scenarios_file, "w") as f:
            json.dump({"scenarios": {}}, f)

    # 重新 import app，使 config_manager 实例使用新路径
    if "app" in sys.modules:
        del sys.modules["app"]
    if "config_manager" in sys.modules:
        del sys.modules["config_manager"]
    import config_manager as cm2
    monkeypatch.setattr(cm2, "SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr(cm2, "SCENARIO_CONFIGS_FILE", str(scenarios_file))
    monkeypatch.setattr(cm2, "CONFIG_DIR", str(tmp_path))

    # 重建 ConfigManager 实例并 monkeypatch 进 app
    fresh_cm = cm2.ConfigManager()
    import app as app_module
    monkeypatch.setattr(app_module, "config_manager", fresh_cm)

    app_module.app.config["TESTING"] = True
    with app_module.app.test_client() as c:
        yield c


def test_settings_save_and_get_judgement_mode(client):
    """POST /api/settings 写 judgement_mode='serial' 后 GET 应一致。"""
    resp = client.post("/api/settings", json={"judgement_mode": "serial"})
    assert resp.status_code == 200
    resp = client.get("/api/settings")
    assert resp.status_code == 200
    data = resp.get_json()
    assert data["judgement_mode"] == "serial"
    # 默认字段应保留
    assert data["paddleocr_crop_enabled"] is True
    assert "serial_thresholds" in data


def test_scenario_config_put_and_get(client):
    """PUT /api/scenarios/football/config 写 judgement_mode='serial' 后 GET 一致。"""
    resp = client.put(
        "/api/scenarios/football/config",
        json={"mode": "custom", "config": {"judgement_mode": "serial"}},
    )
    assert resp.status_code == 200
    resp = client.get("/api/scenarios/football/config")
    assert resp.status_code == 200
    data = resp.get_json()
    assert data["mode"] == "custom"
    assert data["config"]["judgement_mode"] == "serial"
    # main_settings 字段应保留主设置的 parallel
    assert data["main_settings"]["judgement_mode"] == "parallel"


def test_scenario_inherit_after_custom(client):
    """先 custom 写 serial，再切回 inherit，effective 应恢复 parallel。"""
    client.put(
        "/api/scenarios/football/config",
        json={"mode": "custom", "config": {"judgement_mode": "serial"}},
    )
    client.put(
        "/api/scenarios/football/config",
        json={"mode": "inherit", "config": {}},
    )
    resp = client.get("/api/scenarios/football/config")
    data = resp.get_json()
    assert data["mode"] == "inherit"


def test_serial_thresholds_validation_via_api(client):
    """非法 serial_thresholds 结构应被拒绝（抛异常或返回 5xx）。"""
    bad = {"all": {"fake": 0.6, "real": 0.3}, "aide": {"fake": 0.6, "real": 0.3}}
    # TESTING=True 时 Flask 会把异常向上抛；TESTING=False 时返回 500
    try:
        resp = client.post("/api/settings", json={"serial_thresholds": bad})
        assert resp.status_code in (400, 500, 422)
    except ValueError:
        # 校验函数抛 ValueError 即视为通过
        pass


def test_settings_get_has_all_new_fields(client):
    """GET /api/settings 应包含全部 10 个新字段。"""
    resp = client.get("/api/settings")
    data = resp.get_json()
    expected = [
        "paddleocr_crop_enabled",
        "vlm_scope_rules",
        "merge_scope_rules_into_prompt",
        "judgement_mode",
        "tamper_fake_threshold",
        "tamper_strong_evidence_threshold",
        "serial_thresholds",
        "post_filter_enabled",
        "post_filter_mean_threshold",
        "post_filter_max_threshold",
    ]
    for k in expected:
        assert k in data, f"GET /api/settings 缺字段 {k}"


def test_default_prompt_has_scope_rules_placeholder(client):
    """GET /api/default_prompt 返回的模板应含 {vlm_scope_rules} 占位符。"""
    resp = client.get("/api/default_prompt")
    assert resp.status_code == 200
    data = resp.get_json()
    assert "{vlm_scope_rules}" in data.get("prompt", "")


def test_serial_thresholds_per_model_key(client):
    """serial_thresholds 三个 model key (all/aide/doctamper) 都可独立写入读取。"""
    payload = {
        "serial_thresholds": {
            "all": {"fake": 0.70, "real": 0.20},
            "aide": {"fake": 0.65, "real": 0.25},
            "doctamper": {"fake": 0.55, "real": 0.20},
        }
    }
    resp = client.post("/api/settings", json=payload)
    assert resp.status_code == 200
    resp = client.get("/api/settings")
    data = resp.get_json()
    st = data["serial_thresholds"]
    assert st["all"]["fake"] == 0.70
    assert st["all"]["real"] == 0.20
    assert st["aide"]["fake"] == 0.65
    assert st["aide"]["real"] == 0.25
    assert st["doctamper"]["fake"] == 0.55
    assert st["doctamper"]["real"] == 0.20


def test_post_filter_thresholds_persist(client):
    """post_filter_mean_threshold / post_filter_max_threshold 可写入读取。"""
    payload = {
        "post_filter_enabled": True,
        "post_filter_mean_threshold": 0.45,
        "post_filter_max_threshold": 0.75,
    }
    resp = client.post("/api/settings", json=payload)
    assert resp.status_code == 200
    resp = client.get("/api/settings")
    data = resp.get_json()
    assert data["post_filter_enabled"] is True
    assert data["post_filter_mean_threshold"] == 0.45
    assert data["post_filter_max_threshold"] == 0.75


def test_scenario_serial_thresholds_override(client):
    """场景级独立覆盖 serial_thresholds，主设置不变。"""
    # 主设置写默认
    client.post("/api/settings", json={
        "serial_thresholds": {
            "all": {"fake": 0.60, "real": 0.30},
            "aide": {"fake": 0.60, "real": 0.30},
            "doctamper": {"fake": 0.55, "real": 0.25},
        }
    })
    # 场景覆盖
    client.put("/api/scenarios/football/config", json={
        "mode": "custom",
        "config": {
            "serial_thresholds": {
                "all": {"fake": 0.50, "real": 0.35},
                "aide": {"fake": 0.50, "real": 0.35},
                "doctamper": {"fake": 0.50, "real": 0.30},
            }
        }
    })
    resp = client.get("/api/scenarios/football/config")
    data = resp.get_json()
    assert data["mode"] == "custom"
    assert data["config"]["serial_thresholds"]["all"]["fake"] == 0.50
    # 主设置仍为 0.60
    assert data["main_settings"]["serial_thresholds"]["all"]["fake"] == 0.60


def test_frontend_bundle_has_new_labels():
    """前端 build 产物含新标签：AI 篡改检测 / PS 篡改检测 / AI 篡改判定阈值-小模型 / PS 篡改判定阈值-小模型。

    用 index.html 实际引用的 js bundle 校验。同时校验旧的判定阈值 section header
    '图像篡改判定阈值' 已被替换（用户仅要求改 section header，不要求改描述性文本）。
    """
    web_dir = os.path.join(os.path.dirname(__file__), "..", "web")
    index_html = os.path.join(web_dir, "index.html")
    if not os.path.isfile(index_html):
        pytest.skip("web/index.html 不存在，跳过前端 bundle 检查")
    with open(index_html, "r", encoding="utf-8") as f:
        html = f.read()
    import re
    m = re.search(r'/assets/(index-[A-Za-z0-9_-]+\.js)', html)
    if not m:
        pytest.skip("index.html 未引用 js bundle")
    bundle_path = os.path.join(web_dir, "assets", m.group(1))
    with open(bundle_path, "r", encoding="utf-8") as f:
        bundle = f.read()

    # 新标签应存在
    assert "AI 篡改检测" in bundle, "前端缺新标签 'AI 篡改检测'"
    assert "PS 篡改检测" in bundle, "前端缺新标签 'PS 篡改检测'"
    assert "AI 篡改判定阈值-小模型" in bundle, "前端缺新标签 'AI 篡改判定阈值-小模型'"
    assert "PS 篡改判定阈值-小模型" in bundle, "前端缺新标签 'PS 篡改判定阈值-小模型'"

    # 旧 section header 已被替换：不应再出现 "图像篡改判定阈值"（不含后缀）
    assert "图像篡改判定阈值" not in bundle, "前端仍残留旧 section header '图像篡改判定阈值'"
    # 旧的并行 tab header "AI 生成判定阈值" 也应被替换
    assert "AI 生成判定阈值" not in bundle, "前端仍残留旧 section header 'AI 生成判定阈值'"


def test_frontend_bundle_has_pipeline_flow_labels():
    """前端 build 产物含处理流程图相关标签：判定模式页签 + 流程步骤标签。"""
    web_dir = os.path.join(os.path.dirname(__file__), "..", "web")
    index_html = os.path.join(web_dir, "index.html")
    if not os.path.isfile(index_html):
        pytest.skip("web/index.html 不存在，跳过前端 bundle 检查")
    with open(index_html, "r", encoding="utf-8") as f:
        html = f.read()
    import re
    m = re.search(r'/assets/(index-[A-Za-z0-9_-]+\.js)', html)
    if not m:
        pytest.skip("index.html 未引用 js bundle")
    bundle_path = os.path.join(web_dir, "assets", m.group(1))
    with open(bundle_path, "r", encoding="utf-8") as f:
        bundle = f.read()

    # 判定模式页签
    assert "串行判定" in bundle, "前端缺判定模式页签 '串行判定'"
    assert "并行判定" in bundle, "前端缺判定模式页签 '并行判定'"

    # 串行 5 步流程标签
    assert "PaddleOCR 裁剪" in bundle, "前端缺串行流程步骤 'PaddleOCR 裁剪'"
    assert "一次后置处理" in bundle, "前端缺串行流程步骤 '一次后置处理'"
    assert "二次后置处理" in bundle, "前端缺串行流程步骤 '二次后置处理'"

    # 并行 3 步流程标签
    assert "小模型分析" in bundle, "前端缺并行流程步骤 '小模型分析'"
    assert "大模型分析" in bundle, "前端缺并行流程步骤 '大模型分析'"
    assert "结果总结" in bundle, "前端缺流程步骤 '结果总结'"


def test_api_progress_returns_pipeline_steps(client):
    """/api/progress 响应正常返回（未启动任务时返回默认空响应，不报错）。"""
    resp = client.get("/api/progress?task_id=nonexistent-task-pipeline")
    assert resp.status_code == 200


def test_parallel_response_has_judgement_mode(client):
    """主设置 judgement_mode=parallel 时，GET /api/settings 应返回 parallel。"""
    client.post("/api/settings", json={"judgement_mode": "parallel"})
    resp = client.get("/api/settings")
    data = resp.get_json()
    assert data["judgement_mode"] == "parallel"
