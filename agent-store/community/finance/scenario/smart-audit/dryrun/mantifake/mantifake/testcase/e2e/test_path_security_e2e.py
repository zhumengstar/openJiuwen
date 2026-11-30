"""E2E：/api/detect_by_path 路径穿越防护——secure_filename + realpath 边界校验。

对应 FCC 修复：FW.能力边界与代码一致（saved_filename 未做路径安全校验）。
通过 Flask test_client 起内存 app，验证 API 层拒绝 ../ 路径穿越。
"""
import os
import sys
import json
import tempfile

import pytest

sys.path.append(os.path.join(os.path.dirname(__file__), "..", "..", "server"))


@pytest.fixture
def client(tmp_path, monkeypatch):
    """启动 Flask test client，配置重定向到临时目录。"""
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

    for mod in ("app", "config_manager"):
        if mod in sys.modules:
            del sys.modules[mod]
    import config_manager as cm2
    monkeypatch.setattr(cm2, "SETTINGS_FILE", str(settings_file))
    monkeypatch.setattr(cm2, "SCENARIO_CONFIGS_FILE", str(scenarios_file))
    monkeypatch.setattr(cm2, "CONFIG_DIR", str(tmp_path))

    fresh_cm = cm2.ConfigManager()
    import app as app_module
    monkeypatch.setattr(app_module, "config_manager", fresh_cm)

    app_module.app.config["TESTING"] = True
    with app_module.app.test_client() as c:
        yield c


def test_detect_by_path_rejects_path_traversal(client):
    """saved_filename 含 ../ 路径穿越应被 secure_filename 拒绝（400）。"""
    resp = client.post("/api/detect_by_path", json={
        "saved_filename": "../../../../etc/passwd",
        "scenario_id": "default",
    })
    assert resp.status_code == 400, \
        f"../ 路径穿越未被拒绝: status={resp.status_code}"
    data = resp.get_json() or {}
    assert "无效" in data.get("error", "") or "invalid" in data.get("error", "").lower(), \
        f"错误信息不符: {data.get('error')}"


def test_detect_by_path_rejects_absolute_path(client):
    """saved_filename 为绝对路径应被 secure_filename 归一拒绝。"""
    resp = client.post("/api/detect_by_path", json={
        "saved_filename": "/etc/passwd",
        "scenario_id": "default",
    })
    assert resp.status_code == 400


def test_detect_by_path_missing_param(client):
    """缺少 saved_filename 应返回 400。"""
    resp = client.post("/api/detect_by_path", json={"scenario_id": "default"})
    assert resp.status_code == 400


def test_detect_by_path_nonexistent_file(client):
    """合法但不存在 的 saved_filename 应返回 404（非路径穿越，是正常 not found）。"""
    resp = client.post("/api/detect_by_path", json={
        "saved_filename": "never_uploaded_file.jpg",
        "scenario_id": "default",
    })
    assert resp.status_code == 404
