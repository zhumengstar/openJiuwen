"""FEAT-005：可解释外呼仿真工作台 API 回归（stdlib 真实 HTTP 服务）。

覆盖 VER-501（会话绑定）、VER-502（完整场景演示）、VER-503（特殊事件场景）、
VER-504（逐轮解释载荷）、VER-505（瀑布与指标）、VER-506（public-safe）。
"""

from __future__ import annotations

import importlib.util
import json
import threading
import urllib.error
import urllib.request
from urllib.parse import urljoin
from http.server import ThreadingHTTPServer
from pathlib import Path

import pytest

_BUILDER = Path(__file__).resolve().parents[1]
_WORKBENCH = _BUILDER / "examples" / "workbench"
_SAMPLE = _BUILDER / "data" / "sample"


@pytest.fixture(scope="module")
def server():
    spec = importlib.util.spec_from_file_location(
        "workbench_server", _WORKBENCH / "server.py")
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), module.WorkbenchHandler)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{httpd.server_address[1]}"
    yield module, base
    httpd.shutdown()


def _post(base, path, body):
    req = urllib.request.Request(
        base + path, data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
        headers={"Content-Type": "application/json"}, method="POST")
    with urllib.request.urlopen(req, timeout=120) as resp:
        return json.loads(resp.read())


def _get(base, path):
    with urllib.request.urlopen(base + path, timeout=30) as resp:
        return json.loads(resp.read())


def _run_scenario(base, session_id, scenario_id):
    return _post(base, f"/api/session/{session_id}/scenario",
                 {"scenario": scenario_id})


class TestSessionLifecycle:
    """TEST-001：会话创建绑定流程版本与 Manifest（VER-501）。"""

    @staticmethod
    def test_create_session(server):
        module, base = server
        session = _post(base, "/api/session", {"flow_id": "FL-COLLECT"})
        assert session["session_id"]
        assert session["flow_id"] == "FL-COLLECT"
        assert session["flow_version"] == 1
        assert len(session["manifest_sha"]) == 64
        state = module.SESSIONS[session["session_id"]]
        assert state.binding.manifest.content_sha256 == \
            session["manifest_sha"]


class TestScenarioPlay:
    """TEST-002/003：完整场景与特殊事件场景（VER-502/503）。"""

    @staticmethod
    def test_complete_scenario(server):
        """VER-502：明确意图→模糊多意图→结束 全链演示。"""
        module, base = server
        session = _post(base, "/api/session", {})
        result = _run_scenario(base, session["session_id"], "complete")
        turns = result["turns"]
        assert [t["action"] for t in turns] == [
            "remind", "clarify", "clarify", "hang_up"]
        assert all(t["gate_outcome"] == "released" for t in turns)
        chosen = [t["chosen_script_ref"]["asset_id"] for t in turns]
        assert chosen == ["SK-REM-001", "SK-CLAR-001", "SK-CLAR-001",
                          "SK-END-001"]

    @staticmethod
    def test_special_event_scenarios(server):
        """VER-503：五类特殊事件可分别演示并记录事件。"""
        module, base = server
        cases = {
            "complaint": ("EV-COMPLAINT", "handle_complaint"),
            "voicemail": ("EV-VOICEMAIL", "leave_message"),
            "wrong_number": ("EV-WRONG-NUMBER", "wrong_number"),
            "id_unconfirmed": ("EV-ID-UNCONFIRMED", "id_unconfirmed"),
        }
        for scenario_id, (event_id, action) in cases.items():
            session = _post(base, "/api/session", {})
            result = _run_scenario(base, session["session_id"], scenario_id)
            first = result["turns"][0]
            assert first["event"]["event_id"] == event_id
            assert first["action"] == action
            assert first["gate_outcome"] == "released"

    @staticmethod
    def test_not_owner_scenario_free_input(server):
        """非本人事件走自由输入路径（独立断言）。"""
        module, base = server
        session = _post(base, "/api/session", {})
        result = _post(base, f"/api/session/{session['session_id']}/turn",
                       {"utterance": "他不在，人不在附近"})
        turn = result["turn"]
        assert turn["event"]["event_id"] == "EV-NOT-OWNER"
        assert turn["action"] == "end_call"

    @staticmethod
    def test_not_owner_event_via_free_input(server):
        module, base = server
        session = _post(base, "/api/session", {})
        result = _post(base, f"/api/session/{session['session_id']}/turn",
                       {"utterance": "他不在，人不在附近"})
        turn = result["turn"]
        assert turn["event"]["event_id"] == "EV-NOT-OWNER"
        assert turn["action"] == "end_call"


class TestTurnPayloadExplainability:
    """TEST-004/005：逐轮解释载荷与页面区域（VER-504/505）。"""

    @staticmethod
    def test_turn_payload_explainability(server):
        module, base = server
        session = _post(base, "/api/session", {})
        result = _post(base, f"/api/session/{session['session_id']}/turn",
                       {"utterance": "我周五之前把这个钱还上"})
        turn = result["turn"]
        # VER-504：候选意图含置信度；候选话术含排除原因；最终话术 ID
        assert turn["candidates_intent"][0]["intent_id"] == \
            "INT-REPAY-PROMISE"
        assert any("confidence" in c for c in turn["candidates_intent"])
        assert all("reason" in c for c in turn["candidates"])
        assert turn["chosen_script_ref"]["asset_id"] == "SK-REM-001"
        # VER-505：瀑布与指标
        assert turn["latency"]["phases"]
        assert sum(turn["latency"]["phases"].values()) == \
            turn["latency"]["total_ms"]
        assert "p50_ms" in result["metrics"]
        assert "degradation_rate" in result["metrics"]

    @staticmethod
    def test_page_has_workbench_regions(server):
        """TEST-005 前置：页面包含对话/态势/决策/瀑布/指标/日志区域。"""
        module, base = server
        with urllib.request.urlopen(base + "/", timeout=30) as resp:
            page = resp.read().decode("utf-8")
        for dom_id in ("chat", "situation", "decision", "waterfall",
                       "metrics", "log", "scenes"):
            assert f'id="{dom_id}"' in page


class TestPublicSafe:
    """TEST-006：VER-506——载荷与页面无凭据/绝对路径/隐藏推理。"""

    @staticmethod
    def test_payloads_public_safe(server):
        module, base = server
        session = _post(base, "/api/session", {})
        result = _run_scenario(base, session["session_id"], "complete")
        blob = json.dumps(result, ensure_ascii=False).lower()
        for marker in ("api_key", "password", "secret", "authorization",
                       "c:\\\\", "d:\\\\", "隐藏推理"):
            assert marker not in blob, marker


class TestErrorContract:
    """运行期错误契约：非法引用以结构化 JSON 返回，不打断连接。"""

    @staticmethod
    def _post_status(base, path, body):
        """返回 (status, payload)：4xx 也读出 JSON 体而非抛异常。"""
        req = urllib.request.Request(
            base + path,
            data=json.dumps(body, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"}, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read())

    def test_unknown_flow_returns_structured_404(self, server):
        """未知 flow_id 建会话：返回 UNKNOWN_REF 结构化 404，而非连接重置。"""
        module, base = server
        status, payload = self._post_status(
            base, "/api/session", {"flow_id": "NO-SUCH-FLOW"})
        assert status == 404
        assert payload["code"] == "UNKNOWN_REF"
        assert "NO-SUCH-FLOW" in payload["error"]

    def test_empty_utterance_rejected_with_400(self, server):
        """空 utterance：400 结构化错误（错误路径家族回归）。"""
        module, base = server
        session = _post(base, "/api/session", {"flow_id": "FL-COLLECT"})
        status, payload = self._post_status(
            base, f"/api/session/{session['session_id']}/turn",
            {"utterance": ""})
        assert status == 400
        assert "utterance" in payload["error"]

    @pytest.mark.parametrize(
        ("body", "status", "declared_length"),
        [(b"[]", 400, None), (b"\xff", 400, None), (b"x", 413, 64 * 1024 + 1)],
        ids=["non-object", "invalid-encoding", "oversized"],
    )
    @staticmethod
    def test_invalid_or_oversized_request_is_rejected(server, body, status, declared_length):
        _, base = server
        headers = {"Content-Type": "application/json"}
        if declared_length is not None:
            headers["Content-Length"] = str(declared_length)
        request = urllib.request.Request(
            urljoin(base, "/api/session"), data=body, headers=headers, method="POST",
        )
        with pytest.raises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(request, timeout=30)
        assert error.value.code == status

    @pytest.mark.parametrize("header", ["Origin", "Host"])
    @staticmethod
    def test_cross_origin_or_nonlocal_host_is_rejected(server, header):
        _, base = server
        value = "https://example.invalid" if header == "Origin" else "example.invalid"
        request = urllib.request.Request(urljoin(base, "/api/scenarios"), headers={header: value})
        with pytest.raises(urllib.error.HTTPError) as error:
            urllib.request.urlopen(request, timeout=30)
        assert error.value.code == 403


class TestFrontendContract:
    """R3：前端渲染与后端响应形状的静态契约。

    评审实测「完整外呼」播放即崩（renderTurn 读 turn.metrics，而指标在响应
    外层）。此处锁定修复后的调用约定；浏览器层回归由人工验收执行。
    """

    @staticmethod
    def test_scenario_response_carries_outer_metrics(server):
        """场景播放响应：turns 与 metrics 都在外层（JS 消费的真实形状）。"""
        module, base = server
        session = _post(base, "/api/session", {})
        result = _post(base, f"/api/session/{session['session_id']}/scenario",
                       {"scenario": "complete"})
        assert set(result) >= {"turns", "metrics"}
        assert isinstance(result["turns"], list) and result["turns"]
        assert result["metrics"]["turns"] == len(result["turns"])

    @staticmethod
    def test_turn_response_carries_outer_metrics(server):
        """单轮接口同样在外层携带 metrics（renderMetrics 的数据源）。"""
        module, base = server
        session = _post(base, "/api/session", {})
        result = _post(base, f"/api/session/{session['session_id']}/turn",
                       {"utterance": "我周五之前把这个钱还上"})
        assert set(result) >= {"turn", "metrics"}
        assert result["metrics"]["turns"] >= 1

    @staticmethod
    def test_render_turn_no_longer_reads_turn_metrics(server):
        """renderTurn 不得再从 turn 上读 metrics（评审崩溃点）。"""
        module, base = server
        page = module.INDEX_PATH.read_text(encoding="utf-8")
        assert "renderMetrics(turn.metrics)" not in page
        assert "renderTurn(d.turn, d.metrics)" in page
        assert "renderTurn(t, null)" in page
        assert "if (metrics) renderMetrics(metrics)" in page
