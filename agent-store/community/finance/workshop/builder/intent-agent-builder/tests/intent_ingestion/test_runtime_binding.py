from __future__ import annotations

import asyncio
import csv
import json
from dataclasses import dataclass
from pathlib import Path

import pytest

from intent_ingestion import IntentIngestionService
from intent_ingestion.runtime import (
    AgentResponse,
    IntentIngestionAgent,
    RuntimeBindingError,
    create_runtime_app,
)


class FakeAgentApp:
    def __init__(self, **metadata):
        self.metadata = metadata
        self.agent = None
        self.query_hook = None

    def query(self, function):
        self.query_hook = function
        return function


class StubOnlineAgent:
    def __init__(self):
        self.calls = []

    async def handle(
        self,
        message,
        attachments=None,
        data=None,
        *,
        conversation_id=None,
    ):
        self.calls.append((message, attachments, data, conversation_id))
        return AgentResponse(
            True,
            "query",
            "1" * 32,
            "active",
            result={"source": "same-instance"},
        )


@dataclass
class Request:
    data: dict
    conversation_id: str | None = None

    def model_dump(self):
        return {
            "data": self.data,
            "conversation_id": self.conversation_id,
        }


def test_runtime_registers_and_queries_the_same_online_agent_instance() -> None:
    online = StubOnlineAgent()
    app = create_runtime_app(online, agent_app_cls=FakeAgentApp)  # type: ignore[arg-type]

    async def invoke():
        items = []
        async for item in app.query_hook(
            [
                {
                    "role": "user",
                    "content": "查询任务",
                    "data": {"message_option": "kept"},
                }
            ],
            Request({"operation": "query", "work_id": "1" * 32}),
        ):
            items.append(item)
        return items

    items = asyncio.run(invoke())

    assert app.agent is online
    assert online.calls == [
        (
            "查询任务",
            [],
            {
                "message_option": "kept",
                "operation": "query",
                "work_id": "1" * 32,
            },
            None,
        )
    ]
    assert items[0][0]["content"]["result"]["source"] == "same-instance"
    assert items[0][1] is True


def test_runtime_registration_error_is_safe() -> None:

    class BrokenApp:
        def __init__(self, **metadata):
            raise RuntimeError("api_key=do-not-leak")

    with pytest.raises(RuntimeBindingError) as captured:
        create_runtime_app(StubOnlineAgent(), agent_app_cls=BrokenApp)  # type: ignore[arg-type]

    assert captured.value.stage == "runtime_registration"
    assert captured.value.reason == "RuntimeError"
    assert "api_key" not in str(captured.value)


def test_real_openjiuwen_agent_app_registers_the_same_query_contract() -> None:
    pytest.importorskip("openjiuwen_runtime")
    from openjiuwen_runtime.service import AgentApp

    class TestAgentApp(AgentApp):
        def invoke_query_hook(self, messages, request):
            return self._query_hook(messages, request)

    online = StubOnlineAgent()
    app = create_runtime_app(online, agent_app_cls=TestAgentApp)  # type: ignore[arg-type]

    async def invoke():
        items = []
        async for item in app.invoke_query_hook(
            [{"role": "user", "content": "查询任务"}],
            Request({"operation": "query", "work_id": "1" * 32}),
        ):
            items.append(item)
        return items

    items = asyncio.run(invoke())

    assert app.agent is online
    assert items[0][0]["content"]["operation"] == "query"


def test_real_runtime_query_endpoint_forwards_standard_message_data() -> None:
    pytest.importorskip("openjiuwen_runtime")
    from fastapi.testclient import TestClient

    online = StubOnlineAgent()
    app = create_runtime_app(online)  # type: ignore[arg-type]

    response = TestClient(app.app).post(
        "/query",
        json={
            "messages": [
                {
                    "role": "user",
                    "content": "查询任务",
                    "data": {"operation": "query", "work_id": "1" * 32},
                }
            ],
            "conversation_id": "runtime-test",
        },
    )

    assert response.status_code == 200
    assert '"source": "same-instance"' in response.text
    assert online.calls[-1][2] == {
        "operation": "query",
        "work_id": "1" * 32,
    }
    assert online.calls[-1][3] == "runtime-test"


def test_runtime_conversation_remembers_the_current_work_id(
    tmp_path: Path,
) -> None:
    online = IntentIngestionAgent(
        IntentIngestionService(tmp_path / "state"),
        allowed_material_roots=(tmp_path,),
    )
    source = tmp_path / "intents.csv"
    with source.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.writer(handle)
        writer.writerow(("intent_name", "intent_description", "layer"))
        writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))

    started = asyncio.run(
        online.handle(
            "开始任务",
            data={"operation": "start", "intent_list": str(source)},
            conversation_id="conversation-1",
        )
    )
    resumed = asyncio.run(
        online.handle(
            "查询任务",
            data={"operation": "query"},
            conversation_id="conversation-1",
        )
    )

    assert started.ok
    assert resumed.ok
    assert resumed.work_id == started.work_id


def test_runtime_agent_rejects_paths_outside_material_root_and_hides_paths(
    tmp_path: Path,
) -> None:
    uploads = tmp_path / "uploads"
    uploads.mkdir()
    inside = uploads / "intents.csv"
    outside = tmp_path / "outside.csv"
    malformed = uploads / "malformed.csv"
    for source in (inside, outside):
        with source.open("w", encoding="utf-8-sig", newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(("intent_name", "intent_description", "layer"))
            writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))
    online = IntentIngestionAgent(
        IntentIngestionService(tmp_path / "state"),
        allowed_material_roots=(uploads,),
    )

    accepted = asyncio.run(
        online.handle(
            "开始任务",
            data={"operation": "start", "intent_list": str(inside)},
        )
    )
    rejected = asyncio.run(
        online.handle(
            "开始任务",
            data={"operation": "start", "intent_list": str(outside)},
        )
    )
    malformed.write_text("wrong,headers\nvalue,value\n", encoding="utf-8")
    malformed_response = asyncio.run(
        online.handle(
            "开始任务",
            data={"operation": "start", "intent_list": str(malformed)},
        )
    )

    assert accepted.ok
    assert str(inside) not in str(accepted.to_dict())
    assert not rejected.ok
    assert rejected.status == "input_required"
    assert str(outside) not in str(rejected.to_dict())
    assert not malformed_response.ok
    assert malformed_response.status == "input_required"
    assert str(malformed) not in str(malformed_response.to_dict())


def test_python_and_real_runtime_start_share_business_semantics(
    tmp_path: Path,
) -> None:
    pytest.importorskip("openjiuwen_runtime")
    from fastapi.testclient import TestClient

    def source(path: Path) -> str:
        with path.open("w", encoding="utf-8-sig", newline="") as handle:
            writer = csv.writer(handle)
            writer.writerow(("intent_name", "intent_description", "layer"))
            writer.writerow(("卡业务", "银行卡相关服务", "卡业务"))
        return str(path)

    online = IntentIngestionAgent(
        IntentIngestionService(tmp_path / "state"),
        allowed_material_roots=(tmp_path,),
    )
    direct = asyncio.run(
        online.handle(
            "创建任务",
            data={"operation": "start", "intent_list": source(tmp_path / "a.csv")},
        )
    )
    app = create_runtime_app(online)
    response = TestClient(app.app).post(
        "/query",
        json={
            "messages": [
                {
                    "role": "user",
                    "content": "创建任务",
                    "data": {
                        "operation": "start",
                        "intent_list": source(tmp_path / "b.csv"),
                    },
                }
            ],
            "conversation_id": "runtime-domain-test",
        },
    )
    event = response.text.split("data: ", maxsplit=1)[1].strip()
    runtime = json.loads(event)["content"]

    assert response.status_code == 200
    assert direct.ok and runtime["ok"]
    assert direct.operation == runtime["operation"] == "start"
    assert direct.status == runtime["status"] == "created"
