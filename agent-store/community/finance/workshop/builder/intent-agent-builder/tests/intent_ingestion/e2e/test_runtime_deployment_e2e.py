"""Real-process deployment E2E for Intent Ingestion Agent."""

from __future__ import annotations

import json
import os
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any, TextIO

import pytest
from finance_builder_base.runtime import spawn_process

E2E_ROOT = Path(__file__).resolve().parent
PROJECT_ROOT = E2E_ROOT.parents[2]
FIXTURES = E2E_ROOT / "fixtures"
SECRET = "__YOUR_API_KEY__"


def _dynamic_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def _request(
    url: str,
    *,
    payload: dict[str, Any] | None = None,
    timeout: float = 5,
) -> tuple[int, str]:
    data = None if payload is None else json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(
        url,
        data=data,
        headers={"Content-Type": "application/json"},
        method="GET" if payload is None else "POST",
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.status, response.read().decode("utf-8")
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode("utf-8")


def _wait_healthy(process: subprocess.Popen[str], url: str) -> None:
    deadline = time.monotonic() + 15
    last_error = "service did not answer"
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise AssertionError(f"service exited with {process.returncode} before becoming healthy")
        try:
            status, body = _request(url, timeout=0.5)
            if status == 200 and "healthy" in body:
                return
            last_error = f"health returned {status}: {body}"
        except OSError as exc:
            last_error = type(exc).__name__
        time.sleep(0.05)
    raise AssertionError(last_error)


def _runtime_query(port: int, message: str, data: dict[str, Any]) -> dict[str, Any]:
    body = json.dumps(
        {
            "messages": [{"role": "user", "content": message, "data": data}],
            "conversation_id": "deployment-e2e",
        }
    ).encode("utf-8")
    request = urllib.request.Request(
        f"http://127.0.0.1:{port}/query",
        data=body,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(request, timeout=15) as response:
        assert response.status == 200
        line = response.readline().decode("utf-8")
        while line:
            if not line.startswith("data: "):
                line = response.readline().decode("utf-8")
                continue
            event = json.loads(line.removeprefix("data: ").strip())
            if event.get("content"):
                return event["content"]
            line = response.readline().decode("utf-8")
    raise AssertionError("Runtime SSE stream ended without a data event")


@dataclass
class ManagedProcess:
    process: subprocess.Popen[str]
    shutdown_url: str
    log_path: Path
    log_handle: TextIO

    def stop(self) -> str:
        if self.process.poll() is None:
            try:
                _request(self.shutdown_url, payload={}, timeout=2)
            except OSError:
                pass
        try:
            self.process.wait(timeout=10)
        except subprocess.TimeoutExpired as exc:
            self.process.kill()
            self.process.wait(timeout=5)
            self.log_handle.close()
            raise AssertionError("background process did not stop cleanly") from exc
        self.log_handle.close()
        output = self.log_path.read_text(encoding="utf-8")
        assert self.process.returncode == 0, output
        return output


def _start_process(
    script: Path,
    env: dict[str, str],
    shutdown_url: str,
    log_path: Path,
) -> ManagedProcess:
    log_handle = log_path.open("w", encoding="utf-8")
    try:
        process = spawn_process(
            [sys.executable, str(script)],
            cwd=PROJECT_ROOT,
            env=env,
            stdout=log_handle,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
        )
    except Exception as exc:
        log_handle.close()
        raise RuntimeError(f"failed to start background process: {script.name}") from exc
    return ManagedProcess(process, shutdown_url, log_path, log_handle)


@pytest.fixture
def deployment(tmp_path: Path):
    mode_file = tmp_path / "model-mode"
    mode_file.write_text("normal", encoding="utf-8")
    model_port = _dynamic_port()
    runtime_port = _dynamic_port()
    env = os.environ.copy()
    source_path = str(PROJECT_ROOT / "src")
    env["PYTHONPATH"] = os.pathsep.join(value for value in (source_path, env.get("PYTHONPATH")) if value)
    env.update(
        {
            "PYTHONUTF8": "1",
            "PYTHONDONTWRITEBYTECODE": "1",
            # openJiuwen blocks loopback model endpoints by default. This is
            # disabled only inside the isolated deterministic test process.
            "SSRF_PROTECT_ENABLED": "false",
            "INTENT_E2E_MODEL_PORT": str(model_port),
            "INTENT_E2E_MODEL_MODE_FILE": str(mode_file),
            "INTENT_E2E_STORAGE_ROOT": str(tmp_path / "state"),
            "INTENT_E2E_MATERIAL_ROOT": str(tmp_path / "materials"),
            "INTENT_E2E_MODEL_API_BASE": f"http://127.0.0.1:{model_port}/v1",
            "INTENT_E2E_MODEL_API_KEY": SECRET,
            "INTENT_E2E_RUNTIME_PORT": str(runtime_port),
        }
    )
    materials = Path(env["INTENT_E2E_MATERIAL_ROOT"])
    materials.mkdir()
    for source in FIXTURES.iterdir():
        (materials / source.name).write_bytes(source.read_bytes())

    model = _start_process(
        E2E_ROOT / "fake_model_server.py",
        env,
        f"http://127.0.0.1:{model_port}/__e2e__/shutdown",
        tmp_path / "fake-model.log",
    )
    _wait_healthy(model.process, f"http://127.0.0.1:{model_port}/health")
    runtime = _start_process(
        E2E_ROOT / "runtime_server.py",
        env,
        f"http://127.0.0.1:{runtime_port}/__e2e__/shutdown",
        tmp_path / "runtime.log",
    )
    _wait_healthy(runtime.process, f"http://127.0.0.1:{runtime_port}/health")
    active = {"model": model, "runtime": runtime}
    try:
        yield {
            "env": env,
            "mode_file": mode_file,
            "materials": materials,
            "model_port": model_port,
            "runtime_port": runtime_port,
            "active": active,
        }
    finally:
        for name in ("runtime", "model"):
            process = active.get(name)
            if process is not None:
                logs = process.stop()
                assert SECRET not in logs
                assert "must-not-leak" not in logs


def test_first_acceptance_reports_conflict_over_real_tcp(deployment) -> None:
    materials = deployment["materials"]
    response = _runtime_query(
        deployment["runtime_port"],
        "请验收这份已经分层的 Intent 清单",
        {"intent_list": str(materials / "initial-intents.csv")},
    )

    assert response["ok"]
    assert response["status"] == "not_accepted"
    feedback = response["result"]["feedback"]["items"]
    assert len(feedback) == 1
    assert feedback[0]["evidence"]
    assert feedback[0]["suggestion"]["action"]
    assert response["result"]["acceptance"]["formal_result"] is None


def test_revision_can_pass_and_deliver_over_runtime(deployment) -> None:
    materials = deployment["materials"]
    accepted = _runtime_query(
        deployment["runtime_port"],
        "请验收这份已经分层的 Intent 清单",
        {"intent_list": str(materials / "initial-intents.csv")},
    )
    revised = _runtime_query(
        deployment["runtime_port"],
        "我已经修订完整清单，请重新验收",
        {
            "operation": "continue",
            "work_id": accepted["work_id"],
            "intent_list": str(materials / "revised-intents.csv"),
        },
    )
    result = _runtime_query(
        deployment["runtime_port"],
        "取得正式验收结果",
        {
            "operation": "result",
            "work_id": accepted["work_id"],
            "include_report": True,
        },
    )

    assert revised["status"] == "passed"
    assert revised["result"]["task"]["current_input_version"] == 2
    assert revised["result"]["structure"]["passed"]
    assert revised["result"]["semantic"]["status"] == "completed"
    assert result["status"] == "passed"
    assert result["result"]["formal_result"]
    assert result["result"]["formal_result"]["report"]


def test_runtime_restart_restores_task_and_continues_revision(deployment) -> None:
    materials = deployment["materials"]
    accepted = _runtime_query(
        deployment["runtime_port"],
        "请验收这份已经分层的 Intent 清单",
        {"intent_list": str(materials / "initial-intents.csv")},
    )
    finding_id = accepted["result"]["feedback"]["items"][0]["finding_id"]
    decided = _runtime_query(
        deployment["runtime_port"],
        "确认这是一个意图冲突",
        {
            "operation": "continue",
            "work_id": accepted["work_id"],
            "decision": "confirm",
            "finding_id": finding_id,
        },
    )
    assert decided["ok"]

    old_runtime = deployment["active"].pop("runtime")
    runtime_log = old_runtime.stop()
    assert SECRET not in runtime_log
    restarted = _start_process(
        E2E_ROOT / "runtime_server.py",
        deployment["env"],
        (f"http://127.0.0.1:{deployment['runtime_port']}/__e2e__/shutdown"),
        materials.parent / "runtime-restarted.log",
    )
    deployment["active"]["runtime"] = restarted
    _wait_healthy(
        restarted.process,
        f"http://127.0.0.1:{deployment['runtime_port']}/health",
    )

    restored = _runtime_query(
        deployment["runtime_port"],
        "查询原任务",
        {"operation": "query", "work_id": accepted["work_id"]},
    )
    assert len(restored["result"]["input_versions"]) == 1
    assert restored["result"]["review_round_count"] == 1
    assert restored["result"]["review_rounds"] == []
    assert restored["result"]["latest_review_round"]["round_number"] == 1
    assert restored["result"]["decisions"][-1]["decision"] == "confirm"
    assert restored["result"]["decisions"][-1]["finding_id"] == finding_id

    revised = _runtime_query(
        deployment["runtime_port"],
        "提交修订清单并重新验收",
        {
            "operation": "continue",
            "work_id": accepted["work_id"],
            "intent_list": str(materials / "revised-intents.csv"),
        },
    )
    assert revised["status"] == "passed"
    assert revised["result"]["task"]["current_input_version"] == 2


def test_dependency_and_input_errors_never_forge_success(deployment, tmp_path) -> None:
    materials = deployment["materials"]
    runtime_port = deployment["runtime_port"]
    outside = tmp_path / "outside.csv"
    outside.write_text((materials / "initial-intents.csv").read_text(encoding="utf-8"))

    invalid_cases = (
        {
            "intent_list": str(materials / "missing.csv"),
        },
        {
            "intent_list": str(outside),
        },
        {
            "intent_list": str(materials / "initial-intents.csv"),
            "layer_principles": str(materials / "invalid-layer-principles.md"),
        },
    )
    for data in invalid_cases:
        response = _runtime_query(runtime_port, "请验收这份清单", data)
        serialized = json.dumps(response, ensure_ascii=False)
        assert response["status"] == "input_required"
        assert not response["ok"]
        assert str(tmp_path) not in serialized
        assert response.get("result") is None

    for mode in ("invalid_json", "http_500"):
        deployment["mode_file"].write_text(mode, encoding="utf-8")
        response = _runtime_query(
            runtime_port,
            "请验收这份清单",
            {"intent_list": str(materials / "initial-intents.csv")},
        )
        serialized = json.dumps(response, ensure_ascii=False)
        assert response["status"] != "passed"
        assert response["result"]["acceptance"]["formal_result"] is None
        assert SECRET not in serialized
        assert "must-not-leak" not in serialized

    model = deployment["active"].pop("model")
    model_log = model.stop()
    assert SECRET not in model_log
    unavailable = _runtime_query(
        runtime_port,
        "请验收这份清单",
        {"intent_list": str(materials / "initial-intents.csv")},
    )
    serialized = json.dumps(unavailable, ensure_ascii=False)
    assert unavailable["status"] != "passed"
    assert unavailable["result"]["acceptance"]["formal_result"] is None
    assert SECRET not in serialized
