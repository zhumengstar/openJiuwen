"""FEAT-015 joint-review story and concept UI regression tests."""

from __future__ import annotations

import importlib.util
import json
import secrets
import threading
from contextlib import contextmanager
from copy import deepcopy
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
def monkeypatch_module():
    from _pytest.monkeypatch import MonkeyPatch

    patch = MonkeyPatch()
    yield patch
    patch.undo()


@pytest.fixture(scope="module")
def story_demo(monkeypatch_module):
    monkeypatch_module.syspath_prepend(str(CONCEPT_UI))
    return _load_module("story_demo_feat015", CONCEPT_UI / "story_demo.py")


@pytest.fixture(scope="module")
def concept_server(story_demo, monkeypatch_module):
    return _load_module("concept_server_feat015", CONCEPT_UI / "server.py")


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
    return response.status, response.getheader("Content-Type", ""), raw


def test_story_schema_is_deterministic_and_has_three_fixed_queries(story_demo):
    first = story_demo.load_story()
    second = story_demo.load_story()

    assert first == second
    assert first is not second
    assert first["schema_version"] == "joint-review-story/v1"
    assert [step["id"] for step in first["story"]["steps"]] == list(
        story_demo.STORY_STEPS
    )
    assert [query["question"] for query in first["queries"]] == list(
        story_demo.STORY_QUESTIONS
    )
    assert first["story"]["mode_label"] == "本地冻结快照 / 概念演示"


def test_cross_reference_paths_and_provenance_are_validated(story_demo):
    story = story_demo.load_story()
    story_demo.validate_story(story)

    invalid_path = deepcopy(story)
    invalid_path["queries"][0]["candidates"][0]["path"].append("MISSING-NODE")
    with pytest.raises(story_demo.StoryError, match="关系路径"):
        story_demo.validate_story(invalid_path)

    disconnected_path = deepcopy(story)
    disconnected_path["queries"][0]["candidates"][0]["path"][1] = "E-PART"
    with pytest.raises(story_demo.StoryError, match="关系路径"):
        story_demo.validate_story(disconnected_path)

    invalid_source = deepcopy(story)
    invalid_source["queries"][0]["candidates"][0]["evidence_refs"][0][
        "record"
    ] = "UNKNOWN"
    with pytest.raises(story_demo.StoryError, match="来源证据"):
        story_demo.validate_story(invalid_source)


def test_ambiguity_has_no_preselection_and_handoff_uses_stable_ids(story_demo):
    story = story_demo.load_story()
    ambiguous = next(query for query in story["queries"] if query["ambiguous"])

    assert len(ambiguous["candidates"]) == 3
    assert "selected_candidate" not in ambiguous
    assert [candidate["person_id"] for candidate in ambiguous["candidates"]] == [
        "P015",
        "P016",
        "P017",
    ]
    handoff = story_demo.build_handoff(
        story, "P016", ["TASK-REVIEW-003", "TASK-REVIEW-004"]
    )
    assert handoff == {
        "story_id": "demo-bank-review-001",
        "person_id": "P016",
        "topic": "示例银行与 示例科技公司 合作项目复盘会",
        "task_ids": ["TASK-REVIEW-003", "TASK-REVIEW-004"],
    }
    with pytest.raises(story_demo.StoryError, match="任务与人物"):
        story_demo.build_handoff(story, "P016", ["TASK-REVIEW-001"])


def test_public_safe_validation_rejects_host_paths_and_credentials(story_demo):
    story = story_demo.load_story()
    unsafe_path = deepcopy(story)
    unsafe_path["story"]["title"] = "D:/private/source.xlsx"
    with pytest.raises(story_demo.StoryError, match="不允许公开"):
        story_demo.validate_story(unsafe_path)

    unsafe_credential = deepcopy(story)
    unsafe_credential["story"]["title"] = f"Bearer {secrets.token_urlsafe(32)}"
    with pytest.raises(story_demo.StoryError, match="不允许公开"):
        story_demo.validate_story(unsafe_credential)


def test_http_story_routes_and_existing_routes_are_compatible(concept_server):
    with _running_server(concept_server) as port:
        status, content_type, raw = _request(port, "GET", "/api/joint-review-story")
        story = json.loads(raw.decode("utf-8"))
        assert status == 200 and "application/json" in content_type
        assert story["schema_version"] == "joint-review-story/v1"

        status, content_type, raw = _request(
            port,
            "GET",
            "/joint-review?story=demo-bank-review-001&step=people&query=review-candidates",
        )
        assert status == 200 and "text/html" in content_type
        assert b'id="storyTimeline"' in raw

        status, content_type, raw = _request(port, "GET", "/joint-review-story.js")
        assert status == 200 and "text/javascript" in content_type
        assert b"URLSearchParams" in raw and b"textContent" in raw

        status, _, raw = _request(port, "GET", "/api/meta")
        assert status == 200
        assert json.loads(raw.decode("utf-8"))["service"] == "task-discovery-concept-ui"

        status, _, raw = _request(port, "GET", "/api/knowledge-build")
        assert status == 200
        assert json.loads(raw.decode("utf-8"))["metrics"]["nodes"] == 251

        payload = json.dumps(
            {"question": "我今天的工作安排", "preset": "normal"},
            ensure_ascii=False,
        ).encode("utf-8")
        status, _, raw = _request(port, "POST", "/api/ask", payload)
        assert status == 200
        assert json.loads(raw.decode("utf-8"))["status"] == "ok"


def test_http_story_failure_is_stable_and_public_safe(concept_server, monkeypatch):
    def unavailable():
        raise concept_server.StoryError("D:/private/trace")

    monkeypatch.setattr(concept_server, "load_story", unavailable)
    with _running_server(concept_server) as port:
        status, _, raw = _request(port, "GET", "/api/joint-review-story")
    payload = json.loads(raw.decode("utf-8"))
    assert status == 503
    assert payload["error"] == "联创故事演示数据暂时不可用"
    serialized = json.dumps(payload, ensure_ascii=False).lower()
    assert "d:/" not in serialized and "traceback" not in serialized


def test_html_and_script_expose_story_contract_with_safe_rendering():
    html = (CONCEPT_UI / "joint-review.html").read_text(encoding="utf-8")
    script = (CONCEPT_UI / "joint-review-story.js").read_text(encoding="utf-8")
    required_html = [
        'data-view="people"',
        'id="storyTimeline"',
        'data-story-step="knowledge"',
        'data-story-step="people"',
        'data-story-step="tasks"',
        'data-story-step="schedule"',
        'id="enterPeopleBtn"',
        'id="peopleView"',
        'id="candidateList"',
        'id="storyProvenance"',
        'id="storyTaskPanel"',
        'id="storyEvidence"',
        'id="handoffPreview"',
        'src="/joint-review-story.js"',
    ]
    for marker in required_html:
        assert marker in html
    required_script = [
        "URLSearchParams",
        "history.replaceState",
        "selectedCandidateId",
        'step === "people"',
        'step = "people"',
        "story_id",
        "person_id",
        "task_ids",
        "candidate.evidence_refs",
        "textContent",
        "resetStory",
    ]
    for marker in required_script:
        assert marker in script
    assert ".innerHTML" not in script
    assert "https://" not in script and "http://" not in script
