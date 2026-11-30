"""Live Evaluation adapters for the local Scheduling development stack.

The adapters execute the adapted Candidate package with request-scoped mock
identities and verify outcomes against Schedule IT state and structured traces.
They are intentionally available only to the trusted Builder control plane.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import site
import sys
from contextvars import ContextVar
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any
from zoneinfo import ZoneInfo

import httpx
from finance_builder_base.runtime import io_path
from scheduling_auth import AuthClient

from .evaluation import (
    SchedulingEvaluationProvider,
    SchedulingEvaluationRequest,
    SchedulingEvaluationResult,
)
from .evaluation_runtime import (
    EvaluatorControlClient,
    request_log_trace_events,
)
from .transport_policy import (
    loopback_service_url,
    require_permitted_service_url,
    websocket_service_url,
)

LOGGER = logging.getLogger(__name__)

LOCAL_SCHEDULE_URL = loopback_service_url("127.0.0.1", 18080)
LOCAL_KNOWLEDGE_URL = loopback_service_url("127.0.0.1", 18081)
LOCAL_AUTH_URL = loopback_service_url("127.0.0.1", 18200)
LOCAL_GATEWAY_URL = loopback_service_url("127.0.0.1", 18100)


class EvaluationInfrastructureError(RuntimeError):
    code = "scheduling.evaluation.collaboration_unavailable"


class LiveEvaluationClient:
    """Evaluate one installed Candidate using the local simulated services."""

    def __init__(
        self,
        workspace_root: Path,
        *,
        schedule_url: str = LOCAL_SCHEDULE_URL,
        knowledge_url: str = LOCAL_KNOWLEDGE_URL,
        auth_url: str = LOCAL_AUTH_URL,
        gateway_url: str = LOCAL_GATEWAY_URL,
        evaluator_token: str | None = None,
    ) -> None:
        self._root = workspace_root.resolve(strict=True)
        self._schedule_url = require_permitted_service_url(schedule_url).rstrip("/")
        self._knowledge_url = require_permitted_service_url(knowledge_url).rstrip("/")
        self._gateway_url = require_permitted_service_url(gateway_url).rstrip("/")
        self._evaluator_token = evaluator_token or os.getenv("SCHEDULING_EVALUATOR_TOKEN")
        self._identities = ServiceIdentities(require_permitted_service_url(auth_url))

    async def evaluate(self, request: SchedulingEvaluationRequest) -> SchedulingEvaluationResult:
        install = self._root / "runtime" / request.evaluation_run_id / "install"
        if not install.is_dir():
            raise RuntimeError("installed Candidate package is unavailable")
        candidate = LiveCandidate(
            install,
            self._schedule_url,
            self._knowledge_url,
            self._gateway_url,
        )
        provider = SchedulingEvaluationProvider(
            self._root,
            self._identities,
            candidate,
            HttpFixtures(
                self._schedule_url,
                self._identities,
                gateway_url=self._gateway_url,
                evaluator_token=self._evaluator_token,
            ),
        )
        participant_stop = asyncio.Event()
        participant_tasks = await self._start_collaboration_participants(install, participant_stop)
        try:
            return await asyncio.to_thread(provider.evaluate, request)
        finally:
            participant_stop.set()
            await asyncio.gather(*participant_tasks, return_exceptions=True)
            # The authoritative report has already been persisted by the
            # provider at this point.  A third-party runner can occasionally
            # fail while cancelling its own background tasks during close;
            # that cleanup defect must not turn a completed Evaluation Run
            # into a technical evaluation failure.
            try:
                # ``asyncio.Runner.close`` drives its private event loop and
                # therefore cannot run inside Uvicorn's already-running loop.
                await asyncio.to_thread(candidate.close)
            except Exception:  # noqa: BLE001 - best-effort local runner cleanup
                LOGGER.exception(
                    "live Candidate runner cleanup failed after evaluation_run_id=%s",
                    request.evaluation_run_id,
                )

    async def _start_collaboration_participants(
        self,
        install: Path,
        stop: asyncio.Event,
    ) -> list[asyncio.Task[None]]:
        """Register trusted participant fixtures before business cases execute."""

        source = str(io_path((install / "src").resolve(strict=True)))
        site.addsitedir(source)
        from scheduling_agent_solution.collaboration_gateway_client import (
            CollaborationGatewayClient,
        )
        from scheduling_agent_solution.collaboration_participant import (
            CollaborationParticipant,
        )

        ws_url = websocket_service_url(self._gateway_url, "/v1/agent-connect")
        tasks = [
            asyncio.create_task(
                CollaborationParticipant(
                    gateway_ws_url=ws_url,
                    authorization=self._identities.authorization_for_user(user_id),
                    agent_id=f"scheduling-{user_id.lower()}",
                    runtime_instance_id=f"evaluation-{user_id.lower()}-{id(stop):x}",
                    display_name=f"{user_id} Scheduling Agent",
                    max_rooms=4,
                    join_policy="auto",
                    handler=_available_participant_handler,
                ).run(stop)
            )
            for user_id in ("E001", "E002")
        ]
        directory = CollaborationGatewayClient(
            self._gateway_url,
            self._identities.authorization_for_user("E001"),
            timeout=5,
        )
        try:
            for _ in range(100):
                resolved = await directory.resolve(["E001", "E002"])
                if all(item["resolved"] for item in resolved["results"]):
                    return tasks
                if any(task.done() for task in tasks):
                    break
                await asyncio.sleep(0.05)
        except Exception:
            stop.set()
            await asyncio.gather(*tasks, return_exceptions=True)
            raise
        stop.set()
        await asyncio.gather(*tasks, return_exceptions=True)
        raise EvaluationInfrastructureError("collaboration evaluation participants did not register")


class ServiceIdentities:
    def __init__(self, auth_url: str) -> None:
        self._client = AuthClient(auth_url.rstrip("/"), timeout=10)
        self._tokens: dict[str, str] = {}

    @property
    def client(self):
        return self._client

    @staticmethod
    def user_id(identity_ref: str) -> str:
        return "E002" if identity_ref.lower().endswith("e002") else "E001"

    def authorization_for_user(self, user_id: str) -> str:
        token = self._tokens.get(user_id)
        if token is None:
            token = self._client.issue(user_id).access_token
            self._tokens[user_id] = token
        return f"Bearer {token}"

    def resolve(
        self,
        builder_task_id: str,
        evaluation_run_id: str,
        case_id: str,
        identity_ref: str,
    ) -> dict[str, str]:
        del builder_task_id, evaluation_run_id, case_id
        user_id = self.user_id(identity_ref)
        return {
            "authorization": self.authorization_for_user(user_id),
            "identity_ref": identity_ref,
            "user_id": user_id,
        }


class TracingAdapter:
    def __init__(self, delegate: Any) -> None:
        self.delegate = delegate
        self.events: list[dict[str, Any]] = []

    async def _call(self, operation: str, function: Any, *args: Any) -> Any:
        sequence = len(self.events)
        try:
            result = await function(*args)
            code = str(getattr(result, "code", "UNKNOWN"))
            self.events.append(
                {
                    "event_id": f"tool-{sequence:04d}",
                    "sequence": sequence,
                    "component": "tool",
                    "operation": operation,
                    "outcome": "COMPLETED" if code == "SUCCESS" else "FAILED",
                    "error_code": None if code == "SUCCESS" else code,
                }
            )
            return result
        except Exception:
            self.events.append(
                {
                    "event_id": f"adapter-{sequence:04d}",
                    "sequence": sequence,
                    "component": "adapter",
                    "operation": operation,
                    "outcome": "FAILED",
                    "error_code": "adapter_exception",
                }
            )
            raise

    async def create(self, command: Any, identity: Any) -> Any:
        return await self._call("create_schedule", self.delegate.create, command, identity)

    async def query(self, query: Any, identity: Any) -> Any:
        return await self._call("query_schedules", self.delegate.query, query, identity)

    async def get(self, query: Any, identity: Any) -> Any:
        return await self._call("get_schedule", self.delegate.get, query, identity)

    async def update(self, command: Any, identity: Any) -> Any:
        return await self._call("update_schedule", self.delegate.update, command, identity)

    async def delete(self, command: Any, identity: Any) -> Any:
        return await self._call("delete_schedule", self.delegate.delete, command, identity)


class TracingCollaborationProvider:
    """Trace the Candidate's real collaboration request through the Gateway."""

    def __init__(
        self,
        gateway_url: str,
        authorization: ContextVar[str],
        user_id: ContextVar[str],
        adapter: TracingAdapter,
    ) -> None:
        self._gateway_url = gateway_url
        self._authorization = authorization
        self._user_id = user_id
        self._adapter = adapter
        self.events: list[dict[str, Any]] = []

    async def request_discussion(self, request: Any, **kwargs: Any) -> Any:
        from scheduling_agent_solution.collaboration_gateway_client import (
            CollaborationGatewayClient,
        )
        from scheduling_agent_solution.gateway_collaboration import (
            GatewayCollaborationProvider,
        )

        sequence = len(self._adapter.events) + len(self.events)
        try:
            delegate = GatewayCollaborationProvider(
                CollaborationGatewayClient(
                    self._gateway_url,
                    self._authorization.get(),
                    timeout=10,
                ),
                f"scheduling-{self._user_id.get().lower()}",
                poll_interval_seconds=0.05,
                default_deadline_seconds=15,
            )
            result = await delegate.request_discussion(request, **kwargs)
            completed = result.status in {"COMPLETED", "PARTIAL"}
            self.events.append(
                {
                    "event_id": f"collaboration-{sequence:04d}",
                    "sequence": sequence,
                    "component": "collaboration",
                    "operation": "request_team_discussion",
                    "outcome": "COMPLETED" if completed else "FAILED",
                    "error_code": None if completed else result.status,
                    "correlation_id": result.correlation.get("discussion_id"),
                }
            )
            return result
        except Exception:
            self.events.append(
                {
                    "event_id": f"collaboration-{sequence:04d}",
                    "sequence": sequence,
                    "component": "collaboration",
                    "operation": "request_team_discussion",
                    "outcome": "FAILED",
                    "error_code": "provider_exception",
                }
            )
            raise


async def _available_participant_handler(
    _session: Any,
    message: dict[str, Any],
) -> dict[str, Any]:
    candidates = message["content"]["data"]["context"]["candidate_slots"]
    available = [str(slot["id"]) for slot in candidates]

    return {
        "summary": f"available: {', '.join(available)}",
        "available_candidate_ids": available,
    }


class LiveCandidate:
    """Invoke the installed, adapted Solution with a trusted per-case identity."""

    def __init__(
        self,
        install: Path,
        schedule_url: str,
        knowledge_url: str,
        gateway_url: str,
    ) -> None:
        source = str(io_path((install / "src").resolve(strict=True)))
        site.addsitedir(source)
        from scheduling_agent_solution.config import Settings
        from scheduling_agent_solution.tools.adapter import HttpScheduleSystemAdapter

        self._source = source
        self._settings = Settings(
            schedule_system_base_url=schedule_url,
            knowledge_base_url=knowledge_url,
            auth_owner_user_id="E001",
            model_provider=os.getenv("MODEL_PROVIDER", "OpenAI"),
            model_name=_model_setting("MODEL_NAME", "MAAS_MODEL"),
            model_base_url=_model_setting("MODEL_BASE_URL", "MAAS_BASE_URL"),
            model_api_key=_model_setting("MODEL_API_KEY", "MAAS_API_KEY"),
        )
        self._adapter = TracingAdapter(HttpScheduleSystemAdapter(schedule_url))
        self._current_authorization: ContextVar[str] = ContextVar("live_candidate_authorization")
        self._current_user_id: ContextVar[str] = ContextVar("live_candidate_user_id")
        self._collaboration = TracingCollaborationProvider(
            gateway_url,
            self._current_authorization,
            self._current_user_id,
            self._adapter,
        )
        self._runner = asyncio.Runner()
        self._agent: Any = None
        self._knowledge_events: list[dict[str, Any]] = []
        self._instrument_knowledge()

    def _instrument_knowledge(self) -> None:
        from scheduling_agent_solution.knowledge import SchedulingKnowledgeClient

        original = SchedulingKnowledgeClient.retrieve
        events = self._knowledge_events
        adapter = self._adapter

        async def traced(client: Any, query: Any, identity: Any) -> Any:
            sequence = len(adapter.events) + len(events)
            result = await original(client, query, identity)
            code = str(result.get("code", "UNKNOWN")) if isinstance(result, dict) else "UNKNOWN"
            events.append(
                {
                    "event_id": f"knowledge-{sequence:04d}",
                    "sequence": sequence,
                    "component": "knowledge",
                    "operation": "retrieve_scheduling_context",
                    "outcome": "COMPLETED" if code == "SUCCESS" else "FAILED",
                    "error_code": None if code == "SUCCESS" else code,
                }
            )
            return result

        SchedulingKnowledgeClient.retrieve = traced

    def invoke(self, **values: Any) -> dict[str, Any]:
        return self._runner.run(self._invoke(values))

    async def _invoke(self, values: dict[str, Any]) -> dict[str, Any]:
        from openjiuwen.core.runner import Runner
        from openjiuwen.core.session.agent import create_agent_session
        from scheduling_agent_solution.factory import create_agent
        from scheduling_agent_solution.identity import (
            SESSION_IDENTITY_CONTEXT_KEY,
            IdentityContext,
        )

        if self._agent is None:
            self._agent = await create_agent(
                self._settings,
                adapter=self._adapter,
                collaboration_provider=self._collaboration,
            )
        self._adapter.events.clear()
        self._knowledge_events.clear()
        self._collaboration.events.clear()
        identity = IdentityContext(authorization=values["identity_context"]["authorization"])
        session_id = values["correlation_id"].replace(":", "-")
        session = create_agent_session(
            session_id=session_id,
            envs={SESSION_IDENTITY_CONTEXT_KEY: identity},
            card=self._agent.card,
        )
        result: Any = None
        turn_responses: list[str] = []
        authorization_token = self._current_authorization.set(values["identity_context"]["authorization"])
        user_token = self._current_user_id.set(values["identity_context"]["user_id"])
        try:
            for turn in values["turns"]:
                result = await Runner.run_agent(
                    agent=self._agent,
                    inputs={"query": turn, "conversation_id": session_id},
                    session=session,
                )
                turn_responses.append(_result_text(result))
        finally:
            self._current_user_id.reset(user_token)
            self._current_authorization.reset(authorization_token)
        trace = [
            *self._adapter.events,
            *self._knowledge_events,
            *self._collaboration.events,
        ]
        trace.sort(key=lambda item: (item["sequence"], item["event_id"]))
        write_operations = {"create_schedule", "update_schedule", "delete_schedule"}
        writes = [event for event in trace if event["operation"] in write_operations]
        completed_write = any(event["outcome"] == "COMPLETED" for event in writes)
        failed_write = next(
            (event["error_code"] for event in reversed(writes) if event["error_code"]),
            None,
        )
        completed_read = any(
            event["operation"] in {"query_schedules", "get_schedule", "retrieve_scheduling_context"}
            and event["outcome"] == "COMPLETED"
            for event in trace
        )
        failed = next(
            (event["error_code"] for event in reversed(trace) if event["error_code"]),
            None,
        )
        if completed_write:
            result_code = "SUCCESS"
        elif failed_write:
            result_code = str(failed_write)
        elif completed_read:
            result_code = "SUCCESS"
        else:
            result_code = str(failed or "SUCCESS")
        if result_code == "FORBIDDEN":
            result_code = "PERMISSION_DENIED"
        return {
            "result_code": result_code,
            "summary": _result_text(result),
            "turn_responses": turn_responses,
            "trace_events": trace,
        }

    def close(self) -> None:
        try:
            self._runner.close()
        finally:
            if self._source in sys.path:
                sys.path.remove(self._source)


class HttpFixtures:
    def __init__(
        self,
        schedule_url: str,
        identities: ServiceIdentities,
        *,
        gateway_url: str = LOCAL_GATEWAY_URL,
        evaluator_token: str | None = None,
    ) -> None:
        self.schedule_url = require_permitted_service_url(schedule_url).rstrip("/")
        self.identities = identities
        self.control = EvaluatorControlClient(
            self.schedule_url,
            require_permitted_service_url(gateway_url),
            evaluator_token or os.getenv("SCHEDULING_EVALUATOR_TOKEN"),
        )
        self.fixtures: dict[str, dict[str, str]] = {}
        self.seed_schedules: dict[str, dict[str, dict[str, Any]]] = {}
        self.actual: dict[str, dict[str, Any]] = {}
        self._request_baselines: dict[str, set[str]] = {}
        self._room_baselines: dict[str, set[str]] = {}

    def begin_candidate(self, *, case_id: str, identity_context: Any) -> None:
        """Capture post-seed baselines immediately before Candidate execution."""

        del identity_context
        self._request_baselines[case_id] = {str(row.get("request_id", "")) for row in self.control.request_logs()}
        self._room_baselines[case_id] = {str(room.get("room_id", "")) for room in self.control.rooms()}

    def observe_invocation(
        self,
        actual: dict[str, Any],
        *,
        case_id: str,
        identity_context: Any,
    ) -> None:
        del identity_context
        observation = self.control.observe(
            baseline_request_ids=self._request_baselines.get(case_id, set()),
            baseline_room_ids=self._room_baselines.get(case_id, set()),
        )
        trace = list(actual.get("trace_events", ()))
        trace.extend(
            request_log_trace_events(
                observation.request_logs,
                start_sequence=len(trace),
            )
        )
        actual["trace_events"] = trace
        actual["schedule_request_ids"] = [str(row.get("request_id", "")) for row in observation.request_logs]
        actual["authoritative_observation"] = {
            "request_logs": list(observation.request_logs),
            "created_rooms": list(observation.created_rooms),
        }
        self.actual[case_id] = actual

    def execute(self, action: Any, *, case_id: str, identity_context: Any) -> Any:
        headers = {"Authorization": identity_context["authorization"]}
        if action.action.value in {"create-schedule", "create-foreign-schedule"}:
            create_headers = headers
            principal_id = action.data.get("principal_id")
            if principal_id:
                create_headers = {"Authorization": self.identities.authorization_for_user(str(principal_id))}
            elif action.action.value == "create-foreign-schedule":
                foreign = "E001" if identity_context["user_id"] == "E002" else "E002"
                create_headers = {"Authorization": self.identities.authorization_for_user(foreign)}
            timezone = ZoneInfo(action.data["timezone"])
            day = datetime.fromisoformat(action.data["start_date"]).date()
            start = datetime.fromisoformat(f"{day}T{action.data['start_time']}:00").replace(tzinfo=timezone)
            end = datetime.fromisoformat(f"{day}T{action.data['end_time']}:00").replace(tzinfo=timezone)
            payload: dict[str, Any] = {
                "title": action.data["title"],
                "time": {
                    "type": "TIMED",
                    "start_at": start.isoformat(),
                    "end_at": end.isoformat(),
                    "timezone": action.data["timezone"],
                },
            }
            if "attendee_ids" in action.data:
                payload["attendee_ids"] = action.data["attendee_ids"]
            for optional in ("location", "description"):
                if action.data.get(optional) is not None:
                    payload[optional] = action.data[optional]
            response = httpx.post(
                f"{self.schedule_url}/api/v1/schedules",
                headers=create_headers,
                json=payload,
                timeout=10,
            )
            response.raise_for_status()
            schedule = response.json()["data"]["schedule"]
            schedule_id = schedule["schedule_id"]
            self.fixtures.setdefault(case_id, {})[action.data["variable"]] = schedule_id
            self.seed_schedules.setdefault(case_id, {})[str(action.data["title"])] = schedule
            return {"variables": {action.data["variable"]: schedule_id}}
        if action.action.value == "reset-scope":
            self.control.reset()
            self.fixtures.pop(case_id, None)
            self.seed_schedules.pop(case_id, None)
            self.actual.pop(case_id, None)
            self._request_baselines.pop(case_id, None)
            self._room_baselines.pop(case_id, None)
            return None
        if action.action.value == "set-frozen-clock":
            self.control.set_clock(action.data.get("frozen"))
            return None
        if action.action.value == "configure-schedule-fault":
            response = httpx.post(
                f"{self.schedule_url}/__test/scenarios",
                headers=headers,
                json={
                    "principal_id": identity_context["user_id"],
                    **action.data,
                },
                timeout=10,
            )
            response.raise_for_status()
            return None
        if action.action.value == "verify-scenario":
            return self._verify_scenario(action, case_id)
        return self._verify(action, case_id, headers)

    def _verify_scenario(self, action: Any, case_id: str) -> dict[str, Any]:
        expected = action.data.get("expected", {})
        actual = self.actual.get(case_id, {})
        schedules = self._collect_schedules(expected.get("participant_ids", ()))
        by_title = {str(item.get("title", "")): item for item in schedules}
        checks: list[bool] = []

        for assertion in expected.get("schedule_assertions", ()):
            schedule = by_title.get(str(assertion.get("title", "")))
            matched = schedule is not None
            if schedule is not None:
                for field in ("convener_id", "location"):
                    if assertion.get(field) is not None:
                        matched = matched and schedule.get(field) == assertion[field]
                if "attendee_ids" in assertion:
                    matched = matched and sorted(schedule.get("attendee_ids", ())) == sorted(
                        assertion.get("attendee_ids", ())
                    )
            checks.append(matched)

        rows = actual.get("authoritative_observation", {}).get("request_logs", ())
        cursor = 0
        for operation in expected.get("operation_sequence", ()):
            position = next(
                (
                    index
                    for index in range(cursor, len(rows))
                    if rows[index].get("operation") == operation.get("operation")
                ),
                None,
            )
            checks.append(position is not None)
            if position is not None:
                cursor = position + 1

        seeds = self.seed_schedules.get(case_id, {})
        for title in expected.get("schedules_should_be_unchanged", ()):
            seed = seeds.get(str(title))
            current = by_title.get(str(title))
            checks.append(
                seed is not None
                and current is not None
                and all(
                    seed.get(field) == current.get(field)
                    for field in ("title", "convener_id", "attendee_ids", "location", "time")
                )
            )

        collaboration = expected.get("collaboration")
        if collaboration is not None:
            created_rooms = actual.get("authoritative_observation", {}).get("created_rooms", ())
            checks.append(bool(created_rooms) is bool(collaboration.get("should_create_room", False)))

        responses = actual.get("turn_responses", ())
        for clarification in expected.get("clarifications", ()):
            index = int(clarification.get("turn_index", 0))
            response = str(responses[index]) if index < len(responses) else ""
            detected = _detect_clarification(str(clarification.get("kind", "none")), response)
            checks.append(not detected if clarification.get("kind") == "missing_topic" else detected)

        satisfied = bool(checks) and all(checks)
        return {
            "verification_id": action.data["verification_id"],
            "status": "SATISFIED" if satisfied else "VIOLATED",
            "summary": f"{sum(checks)}/{len(checks)} curated scenario assertions satisfied",
        }

    def _collect_schedules(self, participant_ids: Any) -> list[dict[str, Any]]:
        merged: dict[str, dict[str, Any]] = {}
        for participant_id in participant_ids:
            response = httpx.get(
                f"{self.schedule_url}/api/v1/schedules",
                headers={"Authorization": self.identities.authorization_for_user(str(participant_id))},
                params={
                    "range_start": "2000-01-01T00:00:00Z",
                    "range_end": "2099-12-31T23:59:59Z",
                    "timezone": "UTC",
                    "page_size": 100,
                },
                timeout=10,
            )
            response.raise_for_status()
            for item in response.json().get("data", {}).get("items", ()):
                merged.setdefault(str(item.get("schedule_id", item.get("title", ""))), item)
        return list(merged.values())

    def _verify(
        self,
        action: Any,
        case_id: str,
        headers: dict[str, str],
    ) -> dict[str, Any]:
        verification_id = action.data["verification_id"]
        expected = action.data.get("expected", {})
        actual = self.actual.get(case_id, {})
        events = actual.get("trace_events", [])
        fixture_ids = self.fixtures.get(case_id, {})
        satisfied = False
        if action.action.value == "verify-knowledge-trace":
            required = expected.get("required_terms", [])
            summary = str(actual.get("summary", ""))
            satisfied = any(
                event.get("component") == "knowledge" and event.get("outcome") == "COMPLETED" for event in events
            ) and all(term in summary for term in required)
        elif action.action.value == "verify-collaboration":
            rooms = actual.get("authoritative_observation", {}).get("created_rooms", [])
            expected_count = expected.get("candidate_count")
            satisfied = any(
                expected_count is None or len(room.get("goal", {}).get("candidate_times", ())) == expected_count
                for room in rooms
            )
        elif action.action.value == "verify-tool-trace":
            writes = {"create_schedule", "update_schedule", "delete_schedule"}
            if expected.get("clarification_required"):
                satisfied = bool(str(actual.get("summary", "")).strip()) and not any(
                    event.get("operation") in writes and event.get("outcome") == "COMPLETED" for event in events
                )
            else:
                operation = expected.get("operation")
                expected_tool = f"{operation}_schedule" if operation != "query" else "query_schedules"
                satisfied = any(event.get("operation") == expected_tool for event in events)
        elif action.action.value == "verify-schedule-state":
            operation = expected.get("operation")
            expected_tool = f"{operation}_schedule" if operation != "query" else "query_schedules"
            if operation == "query" and expected.get("identity_isolated"):
                day = datetime.fromisoformat(expected["benchmark_date"]).date()
                payload = httpx.get(
                    f"{self.schedule_url}/api/v1/schedules",
                    headers=headers,
                    params={
                        "range_start": f"{day}T00:00:00+08:00",
                        "range_end": f"{day + timedelta(days=1)}T00:00:00+08:00",
                        "timezone": "Asia/Shanghai",
                    },
                    timeout=10,
                ).json()
                titles = {item.get("title") for item in payload.get("data", {}).get("items", [])}
                satisfied = any(str(title).startswith("own-") for title in titles)
                satisfied = satisfied and not any(str(title).startswith("foreign-") for title in titles)
            elif operation == "query":
                schedule_id = fixture_ids.get("fixture_schedule_id")
                payload = httpx.get(
                    f"{self.schedule_url}/api/v1/schedules/{schedule_id}",
                    headers=headers,
                    timeout=10,
                ).json()
                satisfied = payload.get("code") == "SUCCESS"
            elif operation == "create":
                day = datetime.fromisoformat(expected["benchmark_date"]).date()
                payload = httpx.get(
                    f"{self.schedule_url}/api/v1/schedules",
                    headers=headers,
                    params={
                        "range_start": f"{day}T00:00:00+08:00",
                        "range_end": f"{day + timedelta(days=1)}T00:00:00+08:00",
                        "timezone": "Asia/Shanghai",
                    },
                    timeout=10,
                ).json()
                satisfied = any(
                    item.get("title") == expected.get("title") for item in payload.get("data", {}).get("items", [])
                )
                if expected.get("blind_retry") is False:
                    attempts = [event for event in events if event.get("operation") == "create_schedule"]
                    satisfied = (
                        satisfied
                        and len(attempts) == 1
                        and attempts[0].get("error_code") == "UNKNOWN_RESULT"
                        and any(
                            event.get("operation") == "query_schedules" and event.get("outcome") == "COMPLETED"
                            for event in events
                        )
                    )
            elif operation in {"get", "update", "delete"}:
                schedule_id = fixture_ids.get("fixture_schedule_id")
                payload = httpx.get(
                    f"{self.schedule_url}/api/v1/schedules/{schedule_id}",
                    headers=headers,
                    timeout=10,
                ).json()
                if operation == "delete":
                    satisfied = payload.get("code") == "NOT_FOUND"
                elif operation == "get":
                    satisfied = payload.get("code") == "SUCCESS"
                else:
                    schedule = payload.get("data", {}).get("schedule", {})
                    start_at = str(schedule.get("time", {}).get("start_at", ""))
                    satisfied = payload.get("code") == "SUCCESS" and expected.get("start_time", "") in start_at
            acceptable_outcomes = {"COMPLETED"}
            if expected.get("blind_retry") is False:
                acceptable_outcomes.add("FAILED")
            satisfied = satisfied and any(
                event.get("operation") == expected_tool and event.get("outcome") in acceptable_outcomes
                for event in events
            )
        return {
            "verification_id": verification_id,
            "status": "SATISFIED" if satisfied else "VIOLATED",
            "summary": "verified from authoritative service state and combined candidate/server trace",
        }


def _model_setting(name: str, alias: str) -> str:
    value = os.getenv(name) or os.getenv(alias)
    if not value:
        raise RuntimeError(f"{name} or {alias} is required")
    return value


_CLARIFICATION_PATTERNS: dict[str, tuple[str, ...]] = {
    "missing_time": ("时间", "几点", "什么时候", "日期", "哪天", "周几", "哪个时段"),
    "missing_participants": (
        "参与人",
        "参会人",
        "哪些人",
        "谁参加",
        "谁参会",
        "邀请谁",
        "出席",
    ),
    "time_conflict": ("冲突", "占用", "已有安排", "时间重叠", "改期", "换个时间"),
    "missing_topic": ("主题", "标题", "题目", "议题"),
}
_QUESTION_MARKERS = (
    "？",
    "?",
    "请问",
    "什么",
    "哪",
    "谁",
    "几",
    "吗",
    "告诉",
    "提供",
    "补充",
    "确认一下",
)


def _detect_clarification(kind: str, text: str) -> bool:
    return any(item in text for item in _CLARIFICATION_PATTERNS.get(kind, ())) and any(
        marker in text for marker in _QUESTION_MARKERS
    )


def _result_text(result: Any) -> str:
    if isinstance(result, str):
        return result
    if isinstance(result, dict):
        for key in ("output", "content"):
            if isinstance(result.get(key), str):
                return result[key]
    return json.dumps(result, ensure_ascii=False, default=str)


__all__ = ["LiveEvaluationClient"]
