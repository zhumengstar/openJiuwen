"""VER-005 后段：AgentApp 断连取消传播到编排执行过程的契约测试。

接线依据（openjiuwen-runtime-service==0.1.0 源码核验）：/query 端点在客户端
断连时 set 传入 query 钩子的 cancel_event；空壳编排执行观察到信号即停止，
已写入的工作区文件保留。
"""

from __future__ import annotations

import asyncio
import json

import httpx

from orchestrator.agent import SHELL_PROGRESS_PATH
from orchestrator.assembly import assemble
from tests.orchestrator.conftest import RunningAssembly, trusted_headers


async def test_ver_005_disconnect_stops_execution_and_preserves_files(
    deployment_config, injected_credentials, workspace_factory
):
    """VER-005：/query 流式连接断开后编排执行停止，已写入文件保留。"""
    workspace = workspace_factory("w-disconnect")
    assembly = await assemble(
        deployment_config,
        instance_overrides={"execution_steps": 400, "step_delay_seconds": 0.05},
    )
    instance = assembly.instance
    session_id = "bs-disconnect"
    workspace_file = workspace / SHELL_PROGRESS_PATH
    received: list[dict] = []

    async with RunningAssembly(assembly) as running:
        async with httpx.AsyncClient() as client:
            async with client.stream(
                "POST",
                f"{running.app_base}/query",
                json={
                    "messages": [{"role": "user", "content": "执行一个长时间编排"}],
                    "conversation_id": session_id,
                    "space_id": str(workspace),
                },
                headers=trusted_headers(),
                timeout=httpx.Timeout(20.0, read=20.0),
            ) as response:
                assert response.status_code == 200
                async for line in response.aiter_lines():
                    if line.startswith("data:"):
                        received.append(json.loads(line[5:].strip()))
                    # 等执行真正开始且已写入工作区进度文件后主动断连
                    if instance.executions_for_session(session_id) and workspace_file.is_file():
                        break
        # 流已关闭（断连）；等服务端察觉断连并把取消信号传播到执行过程
        for _ in range(300):
            records = instance.executions_for_session(session_id)
            if records and records[0]["stopped_by_cancel"]:
                break
            await asyncio.sleep(0.05)

    assert received, "断连前应已收到流式消息块"
    assert all(chunk.get("instance_token") == instance.instance_token for chunk in received)
    records = instance.executions_for_session(session_id)
    assert len(records) == 1
    execution = records[0]
    assert execution["started"] is True
    assert execution["stopped_by_cancel"] is True, "断连取消信号未传播到编排执行过程"
    assert execution["completed"] is False, "断连后执行不应继续跑完"
    assert workspace_file.is_file(), "断连取消了已写入的工作区文件"


async def test_ver_005_query_completes_without_disconnect(running_assembly, workspace_factory):
    """VER-005 对照：未断连的 /query 正常完成，执行记录如实标记完成。"""
    from tests.orchestrator.conftest import post_query

    workspace = workspace_factory("w-normal")
    instance = running_assembly.assembly.instance
    chunks = await post_query(running_assembly.app_base, "bs-normal", "正常编排探针", workspace=workspace)
    assert chunks[-1]["stopped_by_disconnect"] is False
    assert "已装配并就绪" in chunks[-1]["text"]
    records = instance.executions_for_session("bs-normal")
    assert len(records) == 1
    execution = records[0]
    assert execution["completed"] is True
    assert execution["stopped_by_cancel"] is False
