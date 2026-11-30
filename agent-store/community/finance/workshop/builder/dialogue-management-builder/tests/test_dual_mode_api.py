from http.server import ThreadingHTTPServer
import importlib.util
import json
from pathlib import Path
import threading
from urllib.error import HTTPError
from urllib.parse import urljoin
from urllib.request import Request, urlopen
import pytest
from test_autonomous_sessions import JourneyModel


@pytest.fixture
def api_server(tmp_path, monkeypatch):
    monkeypatch.setenv("DIALOGUE_STATE_DIR", str(tmp_path / "runtime"))
    monkeypatch.delenv("DIALOGUE_MODEL_NAME", raising=False)
    monkeypatch.delenv("DIALOGUE_MODEL_API_KEY", raising=False)
    path = Path(__file__).resolve().parents[1] / "examples/workbench/server.py"
    spec = importlib.util.spec_from_file_location("dual_mode_server", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), module.WorkbenchHandler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    yield module, f"http://127.0.0.1:{httpd.server_port}"
    httpd.shutdown()
    httpd.server_close()


def call(base, path, body=None, headers=None):
    request = Request(
        base + path,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json", **(headers or {})},
    )
    with urlopen(request, timeout=90) as response:
        return json.load(response)


def test_create_restore_and_actual_sdk_turn(api_server):
    module, base = api_server
    assert not call(base, "/api/v2/scenarios")["model"]["configured"]
    module.dual_projection().service.model = JourneyModel()
    session = call(
        base,
        "/api/v2/sessions",
        {"scenario_id": "repayment-reminder", "mode": "strict"},
    )
    sid = session["session_id"]
    payload = {
        "operation_id": "op1",
        "expected_revision": 0,
        "utterance": "是我，现在可以说，周五处理",
    }
    result = call(base, f"/api/v2/sessions/{sid}/turns", payload)
    assert result["current_node"] == "confirm_plan"
    assert result["turns"][-1]["nodes"] == [
        "business_guard",
        "mode_decision",
        "output_validation",
    ]
    assert call(base, f"/api/v2/sessions/{sid}/turns", payload) == result
    # 重新装配模拟服务重启，不依赖旧对象的进程内状态。
    module.DUAL_PROJECTION = None
    assert call(base, f"/api/v2/sessions/{sid}") == result
    assert call(base, "/api/v2/sessions")["sessions"][0]["revision"] == 1


@pytest.mark.parametrize(
    "payload",
    [
        {"scenario_id": "repayment-reminder", "mode": "unknown"},
        {"scenario_id": "repayment-reminder", "mode": "strict", "unexpected": True},
    ],
)
def test_invalid_creation_rejected(api_server, payload):
    _, base = api_server
    with pytest.raises(HTTPError) as exc:
        call(base, "/api/v2/sessions", payload)
    assert exc.value.code == 422


def test_wrong_origin_zero_projection_calls(api_server):
    module, base = api_server
    with pytest.raises(HTTPError) as exc:
        call(
            base,
            "/api/v2/sessions",
            {"scenario_id": "repayment-reminder", "mode": "strict"},
            {"Origin": "http://other.invalid"},
        )
    assert exc.value.code == 403
    assert module.DUAL_PROJECTION is None


def test_modes_have_independent_state_and_missing_model_is_honest(api_server):
    _, base = api_server
    strict = call(
        base,
        "/api/v2/sessions",
        {"scenario_id": "repayment-reminder", "mode": "strict"},
    )
    auto = call(
        base,
        "/api/v2/sessions",
        {"scenario_id": "repayment-reminder", "mode": "autonomous"},
    )
    failed = call(
        base,
        f"/api/v2/sessions/{auto['session_id']}/turns",
        {"operation_id": "op1", "expected_revision": 0, "utterance": "是我"},
    )
    assert failed["last_error"] == "dialogue-model-not-configured"
    assert failed["facts"] == []
    assert call(base, f"/api/v2/sessions/{strict['session_id']}")["revision"] == 0


def test_assets_and_legacy_page(api_server):
    _, base = api_server
    with urlopen(urljoin(base, "/dual-mode"), timeout=10) as response:
        page = response.read().decode()
    assert "你正在扮演客户" in page
    assert "设计预览" not in page
    assert "/dual-mode.js" in page
    with urlopen(urljoin(base, "/"), timeout=10) as response:
        assert "text/html" in response.headers["Content-Type"]
