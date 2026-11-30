"""FEAT-014 concept UI knowledge-build contract and HTTP regression tests."""

from __future__ import annotations

import importlib.util
import json
import threading
from contextlib import contextmanager
from http.client import HTTPConnection
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
CONCEPT_UI = ROOT / "examples" / "concept-ui"


def _load_module(name: str, path: Path):
    spec = importlib.util.spec_from_file_location(name, path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


@pytest.fixture(scope="module")
def knowledge_demo():
    return _load_module("knowledge_demo", CONCEPT_UI / "knowledge_demo.py")


@pytest.fixture(scope="module")
def concept_server(knowledge_demo, monkeypatch_module):
    # server.py imports knowledge_demo by module name because both files are launched
    # from the same directory in normal use.
    monkeypatch_module.syspath_prepend(str(CONCEPT_UI))
    return _load_module("concept_server", CONCEPT_UI / "server.py")


@pytest.fixture(scope="module")
def monkeypatch_module():
    from _pytest.monkeypatch import MonkeyPatch

    patch = MonkeyPatch()
    yield patch
    patch.undo()


@contextmanager
def _running_server(module):
    server = module.ThreadingHTTPServer(("127.0.0.1", 0), module.ConceptRequestHandler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server.server_address[1]
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=3)


def _request(port: int, method: str, path: str, payload: bytes | None = None):
    connection = HTTPConnection("127.0.0.1", port, timeout=5)
    headers = {"Content-Type": "application/json; charset=utf-8"} if payload else {}
    connection.request(method, path, body=payload, headers=headers)
    response = connection.getresponse()
    raw = response.read()
    connection.close()
    content_type = response.getheader("Content-Type", "")
    body = json.loads(raw.decode("utf-8")) if "application/json" in content_type else raw.decode("utf-8")
    return response.status, body


def test_frozen_trace_is_complete_deterministic_and_public_safe(knowledge_demo):
    first = knowledge_demo.load_trace()
    second = knowledge_demo.load_trace()

    assert first == second
    assert first is not second
    assert [stage["id"] for stage in first["stages"]] == list(knowledge_demo.STAGES)
    assert len(first["source"]["sheets"]) == 6
    assert sum(sheet["included"] for sheet in first["source"]["sheets"]) == 5
    assert first["metrics"] == {
        "nodes": 251,
        "node_types": {"PERSON": 200, "ORG_UNIT": 51},
        "edges": 679,
        "edge_types": {"MEMBER_OF": 379, "REPORTS_TO": 199, "LEADS": 51, "PART_OF": 50},
    }
    serialized = json.dumps(first, ensure_ascii=False).lower()
    assert "d:/" not in serialized and "d:\\" not in serialized
    assert "api_key" not in serialized and "bearer " not in serialized


def test_employee_014_relations_provenance_and_failure_semantics(knowledge_demo):
    trace = knowledge_demo.load_trace()
    employee_014 = next(node for node in trace["graph"]["nodes"] if node["id"] == "P015")
    leads = next(edge for edge in trace["graph"]["edges"] if edge["id"] == "E-LEADS")
    part_of = next(edge for edge in trace["graph"]["edges"] if edge["id"] == "E-PART")

    assert employee_014["label"] == "员工014"
    assert {source["sheet"] for source in employee_014["sources"]} == {"员工表", "管理者表"}
    assert leads["source"] == "P015" and leads["target"] == "O-ALG"
    assert len(part_of["sources"]) == 2
    assert trace["failure"]["stage"] == "validation"
    assert trace["failure"]["source"] == {"sheet": "员工表", "record": "P042", "rule": "组织引用必须存在"}


def test_probe_has_success_and_explicit_empty_state(knowledge_demo):
    assert knowledge_demo.run_probe("算法工程部负责人是谁？") == {
        "question": "算法工程部负责人是谁？",
        "status": "ok",
        "answer": "员工014",
        "focus": ["P015", "O-ALG", "E-LEADS"],
    }
    empty = knowledge_demo.run_probe("不存在的负责人是谁？")
    assert empty["status"] == "empty"
    assert empty["focus"] == []
    assert "未找到" in empty["answer"]


def test_html_exposes_dual_task_controls_filters_svg_and_safe_rendering():
    html = (CONCEPT_UI / "joint-review.html").read_text(encoding="utf-8")
    required = [
        'data-view="knowledge"', 'data-view="discovery"', 'id="playBtn"', 'id="pauseBtn"',
        'id="stepBtn"', 'id="replayBtn"', 'data-speed="900"', 'data-scenario="failure"',
        'id="stageList"', 'scrollIntoView', 'id="graph"', '<svg', 'id="probeQuestion"',
        "PERSON", "ORG_UNIT", "MEMBER_OF", "REPORTS_TO", "LEADS", "PART_OF",
        "overflow:hidden", "selectedIndex", "runIndex", "textContent", "esc(",
        "const probeReady=()", "$('#probeBtn').disabled=!probeReady()",
        "if(!probeReady())", "button.disabled=i>runIndex", "function resetProbe(",
        "Validation 未通过，未生成可查询的图谱知识。",
    ]
    for marker in required:
        assert marker in html


def test_read_only_knowledge_endpoints_and_existing_routes(concept_server):
    with _running_server(concept_server) as port:
        status, build = _request(port, "GET", "/api/knowledge-build")
        assert status == 200
        assert build["schema_version"] == "knowledge-build-trace/v1"
        assert build["metrics"]["edges"] == 679

        payload = json.dumps({"question": "算法工程部负责人是谁？"}, ensure_ascii=False).encode("utf-8")
        status, probe = _request(port, "POST", "/api/knowledge-probe", payload)
        assert status == 200 and probe["answer"] == "员工014"

        empty_payload = json.dumps({"question": "量子计算部负责人是谁？"}, ensure_ascii=False).encode("utf-8")
        status, empty = _request(port, "POST", "/api/knowledge-probe", empty_payload)
        assert status == 200 and empty["status"] == "empty"

        status, meta = _request(port, "GET", "/api/meta")
        assert status == 200 and meta["service"] == "task-discovery-concept-ui"
        status, homepage = _request(port, "GET", "/joint-review")
        assert status == 200 and "知识图谱构建" in homepage and "找事检索" in homepage

        ask_payload = json.dumps({"question": "我今天的工作安排", "preset": "normal"}, ensure_ascii=False).encode("utf-8")
        status, answer = _request(port, "POST", "/api/ask", ask_payload)
        assert status == 200 and answer["status"] == "ok"
        assert answer["preset_used"] == "normal" and answer["items"]


def test_invalid_requests_return_stable_public_errors(concept_server):
    with _running_server(concept_server) as port:
        status, invalid = _request(port, "POST", "/api/knowledge-probe", b"{not-json")
        assert status == 400 and invalid["error"] == "请求体不是合法 JSON"
        status, missing = _request(port, "POST", "/api/knowledge-probe", b"{}")
        assert status == 400 and missing["error"] == "question 不能为空"
        assert "traceback" not in json.dumps([invalid, missing], ensure_ascii=False).lower()
        assert "d:/" not in json.dumps([invalid, missing], ensure_ascii=False).lower()
