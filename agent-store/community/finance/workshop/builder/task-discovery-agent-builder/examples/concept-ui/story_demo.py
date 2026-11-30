"""FEAT-015 deterministic and public-safe joint-review story projection."""

from __future__ import annotations

import json
import re
from copy import deepcopy
from pathlib import Path

from knowledge_demo import load_trace


STORY_PATH = Path(__file__).with_name("joint-review-story.json")
STORY_STEPS = ("knowledge", "people", "tasks", "schedule")
STORY_QUESTIONS = (
    "算法工程部负责人是谁",
    "算法工程部有哪些联创复盘候选人",
    "员工016与产品与技术中心是什么关系",
)
HANDOFF_FIELDS = ("story_id", "person_id", "topic", "task_ids")
WINDOWS_PATH = re.compile(r"[A-Za-z]:[\\/]")
FORBIDDEN_TEXT = (
    "api" + "_" + "key",
    "bear" + "er ",
    "pass" + "word",
    "sec" + "ret",
)


class StoryError(ValueError):
    """A stable public-safe validation error for the frozen story."""


def _assert_public_safe(value: object) -> None:
    text = json.dumps(value, ensure_ascii=False).lower()
    if WINDOWS_PATH.search(text) or any(marker in text for marker in FORBIDDEN_TEXT):
        raise StoryError("联创故事包含不允许公开的本机路径或凭据信息")


def _source_matches(element: dict, reference: dict) -> bool:
    return any(
        source.get("sheet") == reference.get("sheet")
        and source.get("record") == reference.get("record")
        and source.get("rule") == reference.get("rule")
        for source in element.get("sources", [])
    )


def _is_connected_path(path: list[str], graph: dict) -> bool:
    """Return whether IDs form a connected node-edge-node traversal."""

    nodes = {item.get("id") for item in graph.get("nodes", [])}
    edges = {
        item.get("id"): item
        for item in graph.get("edges", [])
        if item.get("id")
    }
    if len(path) < 3 or len(path) % 2 == 0:
        return False
    if any(node_id not in nodes for node_id in path[::2]):
        return False
    for index in range(1, len(path), 2):
        edge = edges.get(path[index])
        if edge is None:
            return False
        adjacent_nodes = {path[index - 1], path[index + 1]}
        if {edge.get("source"), edge.get("target")} != adjacent_nodes:
            return False
    return True


def validate_story(story: dict, trace: dict | None = None) -> None:
    """Validate deterministic story structure and FEAT-014 graph references."""

    if story.get("schema_version") != "joint-review-story/v1":
        raise StoryError("联创故事版本不受支持")
    story_meta = story.get("story", {})
    if not story_meta.get("id") or story_meta.get("knowledge_mode") != "frozen-snapshot":
        raise StoryError("联创故事缺少稳定标识或冻结知识模式")
    if tuple(step.get("id") for step in story_meta.get("steps", [])) != STORY_STEPS:
        raise StoryError("联创故事步骤顺序不正确")

    queries = story.get("queries", [])
    if tuple(query.get("question") for query in queries) != STORY_QUESTIONS:
        raise StoryError("联创故事固定查询不完整")
    if len({query.get("id") for query in queries}) != len(queries):
        raise StoryError("联创故事查询标识不唯一")

    graph = (trace or load_trace()).get("graph", {})
    elements = {
        item["id"]: item
        for item in [*graph.get("nodes", []), *graph.get("edges", [])]
        if item.get("id")
    }
    people = {
        item["id"]
        for item in graph.get("nodes", [])
        if item.get("type") == "PERSON" and item.get("id")
    }
    tasks = story.get("tasks", [])
    task_by_id = {task.get("id"): task for task in tasks if task.get("id")}
    if len(task_by_id) != len(tasks) or any(task.get("person_id") not in people for task in tasks):
        raise StoryError("联创故事任务标识或人物引用不正确")

    candidate_ids: set[str] = set()
    for query in queries:
        candidates = query.get("candidates", [])
        if not candidates:
            raise StoryError("联创故事查询缺少候选人")
        if bool(query.get("ambiguous")) != (len(candidates) > 1):
            raise StoryError("联创故事歧义状态与候选数量不一致")
        if query.get("ambiguous") and query.get("selected_candidate"):
            raise StoryError("歧义查询不得预选候选人")
        for candidate in candidates:
            candidate_id = candidate.get("id")
            if not candidate_id or candidate_id in candidate_ids:
                raise StoryError("联创故事候选标识不唯一")
            candidate_ids.add(candidate_id)
            person_id = candidate.get("person_id")
            if person_id not in people or not candidate.get("reason"):
                raise StoryError("联创故事候选人物或推荐理由不正确")
            path = candidate.get("path", [])
            if path[:1] != [person_id] or not _is_connected_path(path, graph):
                raise StoryError("联创故事关系路径引用不正确")
            task_ids = candidate.get("task_ids", [])
            if not task_ids or any(
                task_id not in task_by_id
                or task_by_id[task_id].get("person_id") != person_id
                for task_id in task_ids
            ):
                raise StoryError("联创故事候选任务引用不正确")
            evidence = candidate.get("evidence_refs", [])
            if not evidence or any(
                reference.get("element_id") not in elements
                or not _source_matches(elements[reference["element_id"]], reference)
                for reference in evidence
            ):
                raise StoryError("联创故事来源证据无法在图谱快照中定位")

    handoff = story.get("handoff", {})
    if handoff.get("status") != "preview-only" or tuple(handoff.get("fields", [])) != HANDOFF_FIELDS:
        raise StoryError("联创故事日程交接预览不正确")
    _assert_public_safe(story)


def load_story() -> dict:
    """Load and validate the frozen story, returning an independent copy."""

    try:
        story = json.loads(STORY_PATH.read_text(encoding="utf-8"))
        validate_story(story)
    except (OSError, json.JSONDecodeError) as exc:
        raise StoryError("联创故事演示数据暂时不可用") from exc
    return deepcopy(story)


def build_handoff(story: dict, person_id: str, task_ids: list[str]) -> dict:
    """Build a preview-only handoff from validated, stable story identifiers."""

    validate_story(story)
    known_tasks = {
        task["id"]: task
        for task in story["tasks"]
        if task.get("person_id") == person_id
    }
    if not task_ids or any(task_id not in known_tasks for task_id in task_ids):
        raise StoryError("日程交接任务与人物不匹配")
    return {
        "story_id": story["story"]["id"],
        "person_id": person_id,
        "topic": story["story"]["topic"],
        "task_ids": list(task_ids),
    }
