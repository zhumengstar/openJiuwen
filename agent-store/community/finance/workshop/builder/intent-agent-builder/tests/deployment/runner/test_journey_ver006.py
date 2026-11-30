"""TEST-004 · VER-006：完整评测旅程（真实替身，全阶段可区分证据）。

旅程：Builder 用户发起评测（FEAT-002 受信 Context）→ Orchestrator 请求运行
控制 → 实例启动并通过健康检查 → 入口转交 Evaluation 调用探针 → 探针取得
有效 Agent 响应 → Run 完成并停止实例。旅程结束后不存在属于该 Run 的活动
候选进程，常驻 Agent 替身仍健康。
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx

from deployment.context.adapter import receive_builder_context
from deployment.runner import (
    SOURCE_DEVELOPER,
    RunController,
    StopReason,
)
from tests.deployment.runner.conftest import (
    SECRET_VALUE,
    UNAUTHORIZED_VALUE,
    a2a_send,
    evaluation_config,
    extract_instance_token,
    make_artifact,
    make_request,
    port_accepts_connection,
    standing_agent_healthy,
)


def test_full_evaluation_journey(controller: RunController, workspace: Path, tmp_path: Path, standing_agent) -> None:
    evidence: dict[str, Any] = {}

    # 阶段 1：Builder 用户发起评测（FEAT-002 受信 Builder Context，S1 工作区）。
    context = receive_builder_context(session_id="S1", workspace_root=str(workspace), source="orchestrator")
    evidence["1_context"] = {
        "session_id": context.session_id,
        "workspace_locator": context.workspace_context().workspace.locator,
    }

    # 阶段 2：Orchestrator 请求运行控制（受信请求：Run + agents/ 相对产物路径）。
    artifact = make_artifact(workspace, "a1")
    request = make_request(artifact, "R1", evaluation_config(), session_id=context.session_id)
    evidence["2_request"] = {
        "evaluation_run_id": request.evaluation_run_id,
        "artifact_path": request.artifact_path,
        "authorized_scope": request.authorized_scope,
        "source": request.source,
    }

    # 阶段 3：实例启动并通过健康检查（健康通过前不返回句柄与入口）。
    handle = controller.start(request)
    evidence["3_started"] = {
        "handle_id": handle.handle_id,
        "pid": handle.pid,
        "identity_source": handle.artifact.source,
        "identity_sha256": handle.artifact.sha256,
        "agent_card_url": handle.entry.agent_card_url,
    }
    assert handle.artifact.source == SOURCE_DEVELOPER
    card = httpx.get(handle.entry.agent_card_url, timeout=5.0)
    assert card.status_code == 200 and card.json()["name"] == "candidate-a1"
    health = httpx.get(f"{handle.entry.app_base_url}/health", timeout=5.0)
    assert health.json()["status"] == "healthy"

    # 阶段 4：入口转交 Evaluation 调用探针（contextId = Builder Session）。
    app_port = int(handle.entry.app_base_url.rsplit(":", 1)[1])
    a2a_port = app_port + 1
    response_t1 = a2a_send(handle.entry.a2a_rpc_url, "旅程测试集 T1", context.session_id)
    evidence["4_call"] = {
        "state": response_t1["result"]["status"]["state"],
        "context_echo": response_t1["result"]["contextId"],
    }

    # 阶段 5：探针取得有效 Agent 响应（同 Run 第二测试集仍命中同一实例）。
    token_t1 = extract_instance_token(response_t1)
    response_t2 = a2a_send(handle.entry.a2a_rpc_url, "旅程测试集 T2", context.session_id)
    token_t2 = extract_instance_token(response_t2)
    assert response_t1["result"]["status"]["state"] == "completed"
    assert response_t1["result"]["contextId"] == "S1"
    assert token_t1 is not None and token_t1 == token_t2
    artifacts_text = json.dumps(response_t1["result"].get("artifacts", []), ensure_ascii=False)
    assert "已装配并就绪" in artifacts_text
    evidence["5_response"] = {"instance_token": token_t1, "same_instance": True}

    # 阶段 6：Run 完成并停止实例（同一进程范围内的最小清理）。
    stop_result = controller.stop(handle.handle_id, reason=StopReason.COMPLETED)
    evidence["6_stopped"] = {
        "reason": stop_result.reason,
        "stopped": stop_result.stopped,
        "actions": list(stop_result.actions),
    }
    assert stop_result.stopped is True

    # 旅程结束：不存在属于 R1 的活动候选进程；端口释放；常驻替身仍健康。
    assert controller.active_handles == ()
    assert controller.allocated_ports == ()
    records = controller.records
    assert len(records) == 1
    assert records[0]["process_alive"] is False and records[0]["stopped"] is True
    assert not port_accepts_connection(app_port)
    assert not port_accepts_connection(a2a_port)
    assert standing_agent_healthy(standing_agent)
    evidence["7_final"] = {
        "active_handles": 0,
        "instance_process_alive": False,
        "standing_agents_healthy": True,
    }

    # 全旅程证据与实例日志不含凭据明文（测试输出仅落在 basetemp，不入库）。
    rendered = json.dumps(evidence, ensure_ascii=False)
    assert SECRET_VALUE not in rendered
    assert UNAUTHORIZED_VALUE not in rendered
    log_text = (tmp_path / "state" / "runner" / "R1" / "logs" / "process.log").read_text(
        encoding="utf-8", errors="replace"
    )
    assert SECRET_VALUE not in log_text
