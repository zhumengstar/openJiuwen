# Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
"""Read models of the run facts: overview, run list, run detail, Modeling."""

from __future__ import annotations

import pytest

from integration.observability.facts.recorder import FactRecorder
from integration.observability.facts.writer import FactWriter, wait_until_idle
from integration.observability.query import RunFilters, VisibleScope, resolve_window
from integration.observability.query import views
from integration.observability.query.reader import DAY_MS, Window, find_summary
from observability_fact_helpers import DAY0, summary, write_summaries
from test_observability_facts_pipeline import T0, _emit_sample_run, _start

HOUR_MS = 3_600_000
NOW = DAY0 + 20 * HOUR_MS


@pytest.fixture
def workspaces(tmp_path, monkeypatch):
    """Two visible workspaces whose fact directories live under ``tmp_path``."""
    directories = {"ws-alpha": tmp_path / "alpha", "ws-beta": tmp_path / "beta"}
    monkeypatch.setattr(views, "log_dir", directories.get)
    scope = VisibleScope(workspaces={workspace: {"id": workspace, "name": workspace} for workspace in directories})
    return scope, directories


def _window(window_id="24h", now=NOW, retention_days=30):
    return resolve_window(window_id, now_ms=now, retention_days=retention_days)


def test_windows_are_bucket_aligned_and_respect_retention():
    seven_days = _window("7d")
    clamped = _window("30d", retention_days=3)
    one_hour = _window("1h", now=NOW + 7 * 60_000)

    assert (one_hour.from_ms, one_hour.to_ms) == (NOW - 50 * 60_000, NOW + 7 * 60_000 + 1)
    assert (seven_days.from_ms, seven_days.bucket_ms) == (DAY0 - 6 * DAY_MS, DAY_MS)
    assert len(seven_days.days()) == 7
    assert clamped.from_ms == DAY0 - 2 * DAY_MS
    assert _window("bogus").id == "24h"


def test_overview_kpis_follow_the_metric_definitions(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        summary("run-1", start_ms=DAY0 + HOUR_MS, duration_ms=1000, tokens=(100, 10, 50),
                tools={"web_search": (2, 0, 3000)}, breakdown={"llm_ms": 600, "tool_ms": 300, "context_ms": 50,
                                                                "other_ms": 50}),
        summary("run-2", start_ms=DAY0 + 2 * HOUR_MS, duration_ms=2000, status="awaiting_input",
                tools={"execute_script": (1, 1, 5000)}),
        summary("run-3", start_ms=DAY0 + 2 * HOUR_MS + 10, duration_ms=3000, status="error"),
        summary("run-4", start_ms=DAY0 + 3 * HOUR_MS, duration_ms=4000, status="cancelled", complete=False),
    ])
    write_summaries(directories["ws-beta"], [summary("run-5", workspace_id="ws-beta", user_id="user-b",
                                                     start_ms=DAY0 + 4 * HOUR_MS, duration_ms=5000)])

    body = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")
    result = body["summary"]

    assert (result["run_count"], result["error_count"], result["cancelled_count"]) == (5, 1, 1)
    assert result["success_rate"] == 0.6
    assert result["duration_ms"] == {"p50": 3000, "p75": 4000, "p90": 5000, "p95": 5000, "p99": 5000}
    assert result["incomplete_count"] == 1
    assert result["tokens"] == {"input": 500, "output": 90, "cache_hit": 90, "total": 590, "cache_hit_rate": 0.18}
    assert [tool["tool_name"] for tool in body["tools"]] == ["execute_script", "web_search"]
    assert body["tools"][1]["avg_ms"] == 1500
    assert sum(body["breakdown"].values()) == result["avg_duration_ms"] == 3000
    assert len(body["trend"]) == 24
    assert body["trend"][5] == {"start_ms": DAY0 + 2 * HOUR_MS, "end_ms": DAY0 + 3 * HOUR_MS, "run_count": 2,
                                "error_count": 1, "cancelled_count": 0}
    assert (body["trend"][6]["run_count"], body["trend"][6]["cancelled_count"]) == (1, 1)
    assert [row["run_id"] for row in body["recent_runs"]] == ["run-5", "run-4", "run-3", "run-2", "run-1"]


def test_overview_options_ignore_the_active_filters(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-a", user_id="user-a", model="gpt-4o")])
    write_summaries(directories["ws-beta"], [summary("run-b", workspace_id="ws-beta", user_id="user-b",
                                                     model="glm-4")])

    body = views.build_overview(scope, _window(), RunFilters(user="user-a", workspace="ws-alpha"),
                                today="2025-10-10")

    assert body["summary"]["run_count"] == 1
    assert body["options"]["users"] == ["user-a", "user-b"]
    assert body["options"]["models"] == ["glm-4", "gpt-4o"]
    # Neither workspace has an owner, so neither belongs to a user.
    assert body["options"]["user_workspaces"] == {"user-a": [], "user-b": []}
    assert body["options"]["workspaces"] == [
        {"id": "ws-alpha", "name": "ws-alpha", "owner": "", "is_default": False},
        {"id": "ws-beta", "name": "ws-beta", "owner": "", "is_default": False},
    ]


def _owned_workspaces(tmp_path, monkeypatch):
    """A global default, two same-named personal workspaces, a shared and an unowned one."""
    workspaces = {
        "ws-team": {"id": "ws-team", "name": "team", "owner": "admin", "is_default": True},
        "home-user-a": {"id": "home-user-a", "name": "默认工作空间", "owner": "user-a"},
        "home-user-b": {"id": "home-user-b", "name": "默认工作空间", "owner": "user-b"},
        "ws-shared": {"id": "ws-shared", "name": "shared", "owner": "user-a", "members": ["user-b"]},
        "ws-open": {"id": "ws-open", "name": "open"},
    }
    directories = {workspace_id: tmp_path / workspace_id for workspace_id in workspaces}
    monkeypatch.setattr(views, "log_dir", directories.get)
    return workspaces, directories


def test_each_users_workspaces_are_the_ones_they_own_or_belong_to(tmp_path, monkeypatch):
    workspaces, directories = _owned_workspaces(tmp_path, monkeypatch)
    write_summaries(directories["home-user-a"], [summary("run-1", workspace_id="home-user-a", user_id="admin")])
    write_summaries(directories["ws-team"], [summary("run-2", workspace_id="ws-team", user_id="user-b")])
    scope = VisibleScope(workspaces=workspaces, default_workspace_id="ws-team")

    options = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10",
                                   known_users=["admin", "user-a", "user-b", "user-c"])["options"]

    assert [item["id"] for item in options["workspaces"]] == sorted(workspaces)
    assert options["workspaces"][1] == {"id": "home-user-b", "name": "默认工作空间", "owner": "user-b",
                                        "is_default": False}
    assert options["workspaces"][4] == {"id": "ws-team", "name": "team", "owner": "admin", "is_default": True}
    # Neither the admin's role nor a run elsewhere widens a user's list: their
    # runs in other workspaces show under all workspaces.
    assert options["user_workspaces"] == {
        "admin": ["ws-team"],
        "user-a": ["home-user-a", "ws-shared"],
        "user-b": ["home-user-b", "ws-shared"],
        "user-c": [],
    }

    # Run rows name their workspace; the shared personal name carries its owner.
    recent = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")["recent_runs"]
    assert {(row["workspace_name"], row["workspace_owner"]) for row in recent} == {
        ("默认工作空间", "user-a"), ("team", ""),
    }


def test_a_user_is_offered_their_own_workspaces_not_every_accessible_one(tmp_path, monkeypatch):
    workspaces, directories = _owned_workspaces(tmp_path, monkeypatch)
    write_summaries(directories["ws-open"], [summary("run-1", workspace_id="ws-open", user_id="user-a")])
    write_summaries(directories["ws-team"], [summary("run-2", workspace_id="ws-team", user_id="admin")])
    accessible = {key: value for key, value in workspaces.items() if key != "home-user-b"}
    scope = VisibleScope(workspaces=accessible, default_workspace_id="ws-team", initiator="user-a")

    options = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")["options"]

    # The global default and the unowned workspace they ran in are open to them, but not theirs.
    assert [item["id"] for item in options["workspaces"]] == ["home-user-a", "ws-shared"]
    assert options["users"] == ["user-a"]


def test_overview_without_runs_reports_no_sample_values(workspaces):
    scope, _directories = workspaces

    body = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")

    assert body["summary"]["run_count"] == 0
    assert body["summary"]["success_rate"] is None
    assert body["summary"]["duration_ms"] is None
    assert body["breakdown"] is None
    assert all(row["run_count"] == 0 for row in body["trend"])


def test_day_rollups_give_exactly_the_raw_answer(workspaces):
    scope, directories = workspaces
    runs = []
    for day in range(7):
        for index in range(3):
            runs.append(summary("run-{}-{}".format(day, index), start_ms=DAY0 - day * DAY_MS + index * HOUR_MS,
                                duration_ms=1000 + 37 * (day * 3 + index), status=("success", "error")[index == 2],
                                user_id=("user-a", "user-b")[index % 2], tools={"web_search": (1, 0, 100 + day)}))
    write_summaries(directories["ws-alpha"], runs)
    window = _window("7d")
    filters = RunFilters(user="user-a")

    from_rollups = views.build_overview(scope, window, filters, today="2025-10-10")
    from_raw = views.build_overview(scope, window, filters, today="2025-10-01")

    assert from_rollups["summary"] == from_raw["summary"]
    assert from_rollups["trend"] == from_raw["trend"]
    assert from_rollups["tools"] == from_raw["tools"]
    assert sorted(path.name for path in directories["ws-alpha"].glob("rollup-*.json"))[0] == "rollup-2025-10-04.json"

    # A backfilled summary changes the day's source size, so its rollup is rebuilt.
    write_summaries(directories["ws-alpha"], [summary("run-late", start_ms=DAY0 - DAY_MS + 5 * HOUR_MS)])
    refreshed = views.build_overview(scope, window, filters, today="2025-10-10")
    assert refreshed["summary"]["run_count"] == from_rollups["summary"]["run_count"] + 1


def test_run_list_filters_sorts_and_pages_with_a_cursor(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        summary("run-{}".format(index), start_ms=DAY0 + index * HOUR_MS, duration_ms=(index + 1) * 1000,
                session_id="session-{}".format(index % 2), tools={"web_search": (1, 0, 10)} if index % 3 else None)
        for index in range(7)
    ])
    window = _window()

    first = views.list_runs(scope, window, RunFilters(), limit=3)
    second = views.list_runs(scope, window, RunFilters(), limit=3, cursor=first["next_cursor"])
    third = views.list_runs(scope, window, RunFilters(), limit=3, cursor=second["next_cursor"])
    paged = [row["run_id"] for page in (first, second, third) for row in page["runs"]]

    assert paged == ["run-{}".format(index) for index in range(6, -1, -1)]
    assert (first["total"], third["next_cursor"]) == (7, None)
    by_duration = views.list_runs(scope, window, RunFilters(min_ms=5000), sort="duration_ms", order="asc")
    assert [row["run_id"] for row in by_duration["runs"]] == ["run-4", "run-5", "run-6"]
    drill = RunFilters(tool="web_search", session="session-1", from_ms=DAY0, to_ms=DAY0 + 4 * HOUR_MS)
    assert [row["run_id"] for row in views.list_runs(scope, window, drill)["runs"]] == ["run-1"]
    assert views.list_runs(scope, window, RunFilters(workspace="ws-unseen"))["total"] == 0


def _record_sample_run(log_dir, run_id):
    log_dir.mkdir(parents=True, exist_ok=True)
    writer = FactWriter(detail_capacity=1000, summary_capacity=100)
    recorder = FactRecorder(writer=writer, log_dir_for=lambda _workspace: log_dir)
    _start(recorder, run_id)
    _emit_sample_run(recorder, run_id)
    recorder.run_ended(run_id=run_id, status="completed", end_ms=T0 + 6060)
    assert wait_until_idle(writer)
    writer.close()


def test_run_detail_builds_the_call_tree_and_totals(workspaces):
    _scope, directories = workspaces
    _record_sample_run(directories["ws-alpha"], "run_9c2e1a")
    located = views.locate_run(["ws-beta", "ws-alpha"], "run_9c2e1a", now_ms=T0 + DAY_MS, retention_days=30)

    detail = views.build_run_detail(*located)
    events = detail["events"]
    by_kind = {}
    for event in events:
        by_kind.setdefault(event["kind"], []).append(event)
    [root] = by_kind.get("run", [])
    [loop] = by_kind.get("loop", [])

    assert located[0] == "ws-alpha"
    assert (len(by_kind.get("iteration", [])), len(by_kind.get("tool", []))) == (2, 2)
    assert loop["parent_span_id"] == root["span_id"]
    assert not any(event["detached"] or event["nested"] for event in events)
    assert detail["llm_total"] == {"calls": 2, "tokens_input": 2400, "tokens_output": 660, "duration_ms": 3540}
    assert detail["run"]["breakdown"] == {"llm_ms": 3540, "tool_ms": 1800, "context_ms": 300, "other_ms": 420}
    assert [tool["tool_name"] for tool in detail["tools"]] == ["web_search", "business_data_search"]
    modeling = views.modeling_run_tools(*located)
    # Both tools start together; the one that ends first comes first.
    assert [tool["labels"]["tool_name"] for tool in modeling["tools"]] == ["business_data_search", "web_search"]
    assert set(modeling) == {"run_id", "session_id", "status", "tools"}


def test_run_detail_reattaches_orphans_and_flags_nested_tools(workspaces):
    _scope, directories = workspaces
    log_dir = directories["ws-alpha"]
    run = summary("run-orphan", start_ms=DAY0, duration_ms=500, status="error")
    write_summaries(log_dir, [run])
    common_keys = ("schema_version", "run_id", "session_id", "turn_id", "workspace_id", "user_id", "trace_id")
    base = {key: run[key] for key in common_keys}

    def tool(span_id, parent, name):
        return {**base, "record": "event", "event": "tool.ended", "span_id": span_id, "parent_span_id": parent,
                "start_ms": DAY0 + 10, "end_ms": DAY0 + 20, "duration_ms": 10, "status": "success",
                "attrs": {"tool_name": name}}

    from integration.observability.facts.store import EVENTS_LAYOUT
    from integration.observability.local_storage import IndexedPartitionStore

    log_dir.mkdir(parents=True, exist_ok=True)
    IndexedPartitionStore(log_dir, layout=EVENTS_LAYOUT).append_many([
        tool("a" * 16, "f" * 16, "business_data_search"),
        tool("b" * 16, "a" * 16, "hop_search"),
    ])

    detail = views.build_run_detail("ws-alpha", find_summary(log_dir, "run-orphan", ["2025-10-10"]))
    events = {event["span_id"]: event for event in detail["events"]}
    root = next(event for event in detail["events"] if event["kind"] == "run")

    assert root["status"] == "error"
    assert (events["a" * 16]["detached"], events["a" * 16]["parent_span_id"]) == (True, root["span_id"])
    assert (events["b" * 16]["nested"], events["b" * 16]["detached"]) == (True, False)
    assert [tool["labels"]["tool_name"] for tool in views.modeling_run_tools("ws-alpha", run)["tools"]] == [
        "business_data_search"
    ]


def test_a_run_that_asked_for_input_points_to_the_next_run_of_its_session(workspaces):
    _scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        summary("run-ask", start_ms=DAY0 + HOUR_MS, status="awaiting_input", turn_id=1),
        summary("run-elsewhere", start_ms=DAY0 + 2 * HOUR_MS, session_id="session-b", turn_id=2),
        # The user answers the next day; that answer is the session's next turn.
        summary("run-answer", start_ms=DAY0 + DAY_MS + HOUR_MS, turn_id=2),
        summary("run-later", start_ms=DAY0 + DAY_MS + 2 * HOUR_MS, turn_id=3),
        summary("run-unanswered", start_ms=DAY0 + HOUR_MS, session_id="session-c", status="awaiting_input"),
    ])
    days = ["2025-10-10", "2025-10-11"]
    asked = find_summary(directories["ws-alpha"], "run-ask", days)
    unanswered = find_summary(directories["ws-alpha"], "run-unanswered", days)
    now_ms = DAY0 + DAY_MS + 3 * HOUR_MS

    assert views.next_session_run("ws-alpha", asked, now_ms=now_ms) == {
        "run_id": "run-answer", "status": "success", "start_ms": DAY0 + DAY_MS + HOUR_MS,
    }
    assert views.next_session_run("ws-alpha", unanswered, now_ms=now_ms) is None


def test_runs_outside_the_retention_period_are_not_found(workspaces):
    _scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-old", start_ms=DAY0)])

    assert views.locate_run(["ws-alpha"], "run-old", now_ms=DAY0 + 40 * DAY_MS, retention_days=30) is None
    assert views.locate_run(["ws-alpha"], "run-old", now_ms=DAY0 + DAY_MS, retention_days=30) is not None


def test_window_contains_is_half_open():
    window = Window(id="1h", from_ms=10, to_ms=20, bucket_ms=5, day_aligned=False)

    assert (window.contains(10), window.contains(19), window.contains(20)) == (True, True, False)


def test_recent_runs_of_a_day_window_read_back_until_no_older_file_can_be_newer(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        # Started yesterday 22:00 and ended today, so it sits in today's file.
        summary("run-long", start_ms=DAY0 - 2 * HOUR_MS, duration_ms=4 * HOUR_MS),
        *(summary("run-today-{}".format(index), start_ms=DAY0 + (index + 3) * HOUR_MS) for index in range(4)),
        # Started and ended yesterday 23:00: newer than run-long, in an older file.
        summary("run-late", start_ms=DAY0 - HOUR_MS, duration_ms=1000),
    ])

    overview = views.build_overview(scope, _window("7d"), RunFilters(), today="2025-10-10")

    assert [row["run_id"] for row in overview["recent_runs"]] == [
        "run-today-3", "run-today-2", "run-today-1", "run-today-0", "run-late",
    ]


def test_next_run_never_crosses_users_sharing_a_session_id(workspaces):
    _scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        summary("run-alice", start_ms=DAY0 + HOUR_MS, user_id="alice", session_id="demo", status="awaiting_input"),
        summary("run-bob", start_ms=DAY0 + 2 * HOUR_MS, user_id="bob", session_id="demo", turn_id=2),
    ])
    asked = find_summary(directories["ws-alpha"], "run-alice", ["2025-10-10"])

    assert views.next_session_run("ws-alpha", asked, now_ms=NOW) is None


def test_rollups_of_an_older_format_are_rebuilt(workspaces, tmp_path):
    import json

    from integration.observability.query.reader import day_rollup

    _scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-1", start_ms=DAY0 + HOUR_MS)])
    [bucket] = day_rollup(directories["ws-alpha"], "2025-10-10")
    cache = directories["ws-alpha"] / "rollup-2025-10-10.json"
    stale = json.loads(cache.read_text(encoding="utf-8"))
    stale["rollup_version"] = 1
    stale["buckets"][0]["runs"] = 99
    cache.write_text(json.dumps(stale), encoding="utf-8")

    assert [item.runs for item in day_rollup(directories["ws-alpha"], "2025-10-10")] == [bucket.runs] == [1]


def test_a_run_newest_copy_decides_whether_it_is_a_recent_match(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        # A recovered copy said error yesterday; the real summary today says success.
        summary("run-x", start_ms=DAY0 - 2 * HOUR_MS, duration_ms=3 * HOUR_MS, status="error"),
    ])
    write_summaries(directories["ws-alpha"], [
        summary("run-x", start_ms=DAY0 - 2 * HOUR_MS, duration_ms=3 * HOUR_MS),
    ])
    write_summaries(directories["ws-alpha"], [
        summary("run-y", start_ms=DAY0 - 5 * HOUR_MS, duration_ms=HOUR_MS, status="error"),
    ])

    errors = views.build_overview(scope, _window("7d"), RunFilters(status="error"), today="2025-10-10")

    assert [row["run_id"] for row in errors["recent_runs"]] == ["run-y"]


def test_segment_averages_add_up_to_the_average_duration(workspaces):
    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [
        summary("run-a", start_ms=DAY0 + HOUR_MS, duration_ms=1001,
                breakdown={"llm_ms": 500, "tool_ms": 250, "context_ms": 250, "other_ms": 1}),
        summary("run-b", start_ms=DAY0 + 2 * HOUR_MS, duration_ms=1002,
                breakdown={"llm_ms": 501, "tool_ms": 250, "context_ms": 250, "other_ms": 1}),
    ])

    overview = views.build_overview(scope, _window("24h"), RunFilters(), today="2025-10-10")

    assert sum(overview["breakdown"].values()) == overview["summary"]["avg_duration_ms"] == 1002


def test_a_malformed_summary_line_is_skipped_not_fatal(workspaces):
    import json

    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-good")])
    bad_lines = [
        {**summary("run-bad-time"), "start_ms": "abc"},
        {**summary("run-bad-llm"), "llm": [1, 2]},
        {**summary("run-bad-tool"), "tools": {"calls": 1, "failures": 0, "by_name": {"web_search": [1]}}},
        {**summary("run-bad-user"), "user_id": 7},
    ]
    with (directories["ws-alpha"] / "runs-2025-10-10.jsonl").open("a", encoding="utf-8") as stream:
        stream.writelines(json.dumps(line) + "\n" for line in bad_lines)

    body = views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")
    rows = views.list_runs(scope, _window(), RunFilters())["runs"]

    assert body["summary"]["run_count"] == 1
    assert [row["run_id"] for row in rows] == ["run-good"]
    assert find_summary(directories["ws-alpha"], "run-bad-llm", ["2025-10-10"]) is None


def test_a_week_overview_lists_each_directory_once(workspaces, monkeypatch):
    from integration.observability.query import reader

    scope, directories = workspaces
    for day in range(7):
        write_summaries(directories["ws-alpha"], [summary("run-{}".format(day), start_ms=DAY0 - day * DAY_MS)])
        write_summaries(directories["ws-beta"], [summary("run-b{}".format(day), workspace_id="ws-beta",
                                                         start_ms=DAY0 - day * DAY_MS)])
    listings = []
    original = reader.partition_paths
    monkeypatch.setattr(reader, "partition_paths", lambda *args: listings.append(args[0]) or original(*args))

    body = views.build_overview(scope, _window("7d"), RunFilters(), today="2025-10-10")

    assert body["summary"]["run_count"] == 14
    # Once for the totals and once for the recent runs, not once per day.
    assert sorted(listings) == sorted([directories["ws-alpha"], directories["ws-beta"]] * 2)


def test_reads_leave_no_files_in_a_workspace_being_deleted(workspaces, monkeypatch):
    from integration.observability.query import reader

    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-1", start_ms=DAY0 - DAY_MS)])
    (directories["ws-alpha"] / ".lock").unlink(missing_ok=True)
    before = sorted(path.name for path in directories["ws-alpha"].iterdir())
    monkeypatch.setattr(reader, "log_dir_workspace_exists", lambda _log_dir: False)

    views.build_overview(scope, _window("7d"), RunFilters(), today="2025-10-10")

    assert find_summary(directories["ws-alpha"], "run-1", ["2025-10-09"]) is None
    assert sorted(path.name for path in directories["ws-alpha"].iterdir()) == before


def test_an_unreadable_workspace_directory_reads_as_empty(workspaces, monkeypatch):
    from pathlib import Path

    scope, directories = workspaces
    write_summaries(directories["ws-alpha"], [summary("run-a")])
    write_summaries(directories["ws-beta"], [summary("run-b", workspace_id="ws-beta")])
    original = Path.iterdir

    def iterdir(self):
        if self == directories["ws-beta"]:
            raise PermissionError(13, "Permission denied")
        return original(self)

    monkeypatch.setattr(Path, "iterdir", iterdir)

    assert views.build_overview(scope, _window(), RunFilters(), today="2025-10-10")["summary"]["run_count"] == 1
    assert [row["run_id"] for row in views.list_runs(scope, _window(), RunFilters())["runs"]] == ["run-a"]


def test_a_malformed_detail_line_costs_itself_not_the_run_detail(workspaces):
    import json

    _scope, directories = workspaces
    _record_sample_run(directories["ws-alpha"], "run_9c2e1a")
    good = views.build_run_detail(*views.locate_run(["ws-alpha"], "run_9c2e1a", now_ms=T0 + DAY_MS,
                                                    retention_days=30))
    [events_file] = directories["ws-alpha"].glob("events-*.jsonl")
    with events_file.open("a", encoding="utf-8") as stream:
        for bad in ({"attrs": "oops"}, {"start_ms": "abc"}, {"attrs": {"tokens_input": "many"}}):
            stream.write(json.dumps({"schema_version": 3, "record": "event", "event": "llm.ended",
                                     "run_id": "run_9c2e1a", "span_id": "f" * 16, "start_ms": T0,
                                     "end_ms": T0 + 1, "duration_ms": 1, **bad}) + "\n")

    detail = views.build_run_detail(*views.locate_run(["ws-alpha"], "run_9c2e1a", now_ms=T0 + DAY_MS,
                                                      retention_days=30))

    assert len(detail["events"]) == len(good["events"])
