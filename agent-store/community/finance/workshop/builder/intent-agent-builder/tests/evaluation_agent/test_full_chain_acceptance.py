"""FEAT-004 / T003（TEST-003）：全链路验收——真实 Evaluation 子进程（DF-01 反转）。

链路：Orchestrator（测试进程内真实装配 + 规则引擎注入，确定性）→ 评测派发
（携带 FEAT-002 ``evaluation_task`` 结构化输入，T002）→ 运行控制真实拉起
最小候选实例（确定性判定）→ **真实 Evaluation 服务端独立子进程**逐样本执行、
指标与验收结论、Result/Report 落盘、结构化终态（T001）→ Orchestrator 完成门禁
接受并解析三态结论。

本文件即 DF-01 缺口测试（test_e2e_real_evaluation_gap，orchestrator-FEAT-005
分支）的反转：同一真实 Evaluation 服务端形态下，完整链路一次通过、结构化终态
被门禁接受（不再 IncompleteResultError）。finance 分支上 FEAT-005 的
tests/orchestrator/test_e2e_acceptance.py 尚未合入（PR #27 评审中），反转测试
按任务约定落在 tests/evaluation_agent/。

- VER-001 完整链路：A2A 提交 → 拉起 → 逐样本 → 指标结论 → Result/Report →
  结构化终态 + 自然语言结论，门禁接受；
- VER-002 进度事件含实际测试集与样本进度（非仅最终 chunk）；
- VER-003 取消路径：停止派发、Evaluation 停止调度、候选实例停止、已写文件保留；
- VER-004 公共安全扫描：无凭据/完整 Prompt/服务端绝对路径。

证据写 ``.specify/evaluation-FEAT-004/evidence/``（本地，不入库）。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import time
from pathlib import Path
from typing import Any

from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.decision import ScriptedDecisionEngine
from orchestrator.session.state import SessionStatus
from tests.evaluation_agent.chain_harness import (
    ARTIFACT_LOCATOR,
    ARTIFACT_REF,
    CANDIDATE_SECRET,
    CATALOG_LOCATOR,
    EVIDENCE_DIR,
    TESTSET_ID,
    TESTSET_LOCATOR,
    ChainRunControlBridge,
    EvaluationSubprocess,
    PortReservations,
    assert_public_safe,
    collect_texts,
    run_chain_query,
    write_chain_workspace,
    write_evidence,
)
from tests.orchestrator.conftest import (
    CREDENTIAL_ENV,
    PROVISIONING_TOKEN,
    PROVISIONING_TOKEN_ENV,
    SECRET_VALUE,
    FakeSpecialistAgent,
    downstream_section,
)

EVAL_CREDENTIAL_ENV = "EVALUATION_CHAIN_LLM_API_KEY"
EVAL_SECRET = "__YOUR_TOKEN__"

_PASS_SAMPLES = [
    {"sample_id": "s1", "query": "MARK-A 查账单", "expected_intents": ["账单查询"]},
    {"sample_id": "s2", "query": "MARK-B 我要转账", "expected_intents": ["转账"]},
]
#: 取消窗口样本布局：1 快 + 4 慢（占满默认并发 4）+ 1 未调度。
_CANCEL_SAMPLES = [
    {"sample_id": "s1", "query": "MARK-A 查账单", "expected_intents": ["账单查询"]},
    *[
        {
            "sample_id": f"s{index}",
            "query": f"MARK-SLOW 转账 {index}",
            "expected_intents": ["转账"],
        }
        for index in range(2, 6)
    ],
    {"sample_id": "s6", "query": "MARK-F 查余额", "expected_intents": ["余额查询"]},
]


def _refs_script(locators: list[str]):
    """契约替身脚本：完成终态携带工作区相对引用（经真实写回链路入结果槽位）。"""

    def _script(payload):
        from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

        return [
            {
                "status": "completed",
                "artifacts": [
                    Artifact(
                        artifactId=f"ref-{index}",
                        name="result",
                        parts=[Part(url=locator)],
                    )
                    for index, locator in enumerate(locators)
                ],
            }
        ]

    return _script


class ChainContext:
    """一次全链路装配的全部句柄（供断言与证据采集）。"""

    workspace: Path
    reservations: PortReservations
    evaluation: EvaluationSubprocess
    downstreams: dict[str, FakeSpecialistAgent]
    bridge: ChainRunControlBridge
    engine: ScriptedDecisionEngine
    assembly: Any

    def forbidden(self, tmp_path: Path) -> list[str]:
        return [
            SECRET_VALUE,
            EVAL_SECRET,
            CANDIDATE_SECRET,
            PROVISIONING_TOKEN,
            str(tmp_path),
            str(self.workspace),
        ]


async def _assemble_chain(
    tmp_path: Path,
    monkeypatch,
    *,
    engine_script: list[Any],
    samples: list[dict[str, Any]],
) -> ChainContext:
    """三进程真实装配：真实 Evaluation 子进程 + 真实运行控制 + 进程内 Orchestrator。"""
    monkeypatch.setenv(CREDENTIAL_ENV, SECRET_VALUE)
    monkeypatch.setenv(PROVISIONING_TOKEN_ENV, PROVISIONING_TOKEN)
    ctx = ChainContext()
    ctx.workspace = tmp_path / "workspace"
    write_chain_workspace(ctx.workspace, samples)
    catalog_sha256 = hashlib.sha256((ctx.workspace / CATALOG_LOCATOR).read_bytes()).hexdigest()
    (ctx.workspace / "testsets" / "catalog_alignment_report.json").write_text(
        json.dumps(
            {
                "status": "aligned",
                "current_catalog": {
                    "locator": CATALOG_LOCATOR,
                    "sha256": catalog_sha256,
                },
            }
        ),
        encoding="utf-8",
    )
    ctx.reservations = PortReservations()
    ctx.downstreams = {
        "intent_ingestion": FakeSpecialistAgent(
            agent_id="intent-ingestion",
            port=ctx.reservations.take(),
            script=_refs_script([CATALOG_LOCATOR]),
        ),
        "data_factory": FakeSpecialistAgent(
            agent_id="data-factory",
            port=ctx.reservations.take(),
            script=_refs_script([TESTSET_LOCATOR]),
        ),
        "intent_agent_developer": FakeSpecialistAgent(agent_id="intent-agent-developer", port=ctx.reservations.take()),
    }
    ctx.evaluation = EvaluationSubprocess(
        workspace=ctx.workspace,
        state_root=tmp_path / "eval-state",
        port=ctx.reservations.take(with_next=True),
        credential_env=EVAL_CREDENTIAL_ENV,
        credential_value=EVAL_SECRET,
        log_path=tmp_path / "eval-state" / "evaluation-process.log",
    )
    ctx.evaluation.wait_ready()
    orch_port = ctx.reservations.take(with_next=True)
    config = OrchestratorDeploymentConfig.model_validate(
        {
            "agent": {"id": "orchestrator", "name": "orchestrator", "version": "0.1.1"},
            "listen": {"host": "127.0.0.1", "port": orch_port},
            "a2a": {"interface_url": f"http://127.0.0.1:{orch_port + 1}/a2a/jsonrpc/"},
            "persistence": {
                "state_root": str(tmp_path / "orch-state"),
                "checkpointer_type": "persistence",
                "db_type": "sqlite",
            },
            "workspace_root": str(tmp_path / "orch-workspace"),
            "credentials": {"llm_api_key": {"env": CREDENTIAL_ENV, "required": True}},
            "downstream_agents": {
                **downstream_section(ctx.downstreams),
                "evaluation": {"url": ctx.evaluation.a2a_url},
            },
        }
    )
    ctx.bridge = ChainRunControlBridge(state_root=tmp_path / "run-state", static_ports=ctx.reservations.all)
    ctx.engine = ScriptedDecisionEngine(engine_script)
    ctx.assembly = await assemble(
        config,
        instance_overrides={
            "decision_engine": ctx.engine,
            "run_control": ctx.bridge,
        },
    )
    return ctx


async def _teardown_chain(ctx: ChainContext) -> None:
    ctx.evaluation.stop()
    for controller in ctx.bridge.controllers.values():
        for handle in controller.active_handles:
            try:
                controller.stop(handle.handle_id)
            except Exception:  # noqa: BLE001 — 尽力清理
                pass


def _final(chunks: list[dict[str, Any]]) -> dict[str, Any]:
    final = chunks[-1]
    assert final.get("type") == "result", f"末帧不是结果块: {final}"
    return final


def _progress_text(chunks: list[dict[str, Any]], *, stage: str) -> str:
    return "\n".join(
        str(chunk.get("text") or "")
        for chunk in chunks
        if chunk.get("type") == "progress" and chunk.get("stage") == stage
    )


def _scan_chain_public_surfaces(ctx: ChainContext, chunks: list[dict[str, Any]], tmp_path: Path, *, label: str) -> None:
    """VER-004：进度流 + 最终结论 + Session 状态 + 产物 + 证据文件的公共安全扫描。

    扫描在原始字符串上做（``collect_texts``）：JSON 转义会把 Windows 路径
    反斜杠加倍，直接在序列化文本上扫描会漏掉绝对路径。进程日志只扫凭据值
    （服务端本地日志允许出现本机路径，不进入公共消息/产物）。
    """
    forbidden = ctx.forbidden(tmp_path)
    raw_chunks = "\n".join(collect_texts(chunks))
    assert_public_safe(raw_chunks, forbidden=forbidden, label=f"{label}/chunks")
    assert "C:\\" not in raw_chunks and "D:\\" not in raw_chunks, label
    assert str(Path.home()) not in raw_chunks, label
    for session in ctx.assembly.instance.sessions.values():
        raw_state = "\n".join(collect_texts(session.model_dump(mode="json")))
        assert_public_safe(raw_state, forbidden=forbidden, label=f"{label}/session")
    # 产物原文：Result/Report/快照/执行记录不含凭据与服务端绝对路径。
    for pattern in (
        "evaluations/*/result.jsonl",
        "evaluations/*/snapshot.json",
        "evaluations/*/execution-records.jsonl",
        "reports/*/report.md",
        "reports/*/summary.json",
    ):
        for path in ctx.workspace.glob(pattern):
            raw = path.read_text(encoding="utf-8")
            assert_public_safe(raw, forbidden=forbidden, label=f"{label}/{path.name}")
    # 进程日志：凭据值绝不出现。
    for secret in (SECRET_VALUE, EVAL_SECRET, CANDIDATE_SECRET, PROVISIONING_TOKEN):
        assert secret not in ctx.evaluation.log_tail(100000), f"{label}/process-log"
    if EVIDENCE_DIR.is_dir():
        for path in sorted(EVIDENCE_DIR.glob("*.json")):
            raw = "\n".join(collect_texts(json.loads(path.read_text(encoding="utf-8"))))
            assert_public_safe(raw, forbidden=forbidden, label=f"{label}/{path.name}")


# ------------------------------------------------------------------ VER-001/002


async def test_ver001_full_chain_passes_with_real_evaluation(tmp_path, monkeypatch):
    """VER-001/002 + DF-01 反转：完整链路一次通过，结构化终态被门禁接受。"""
    ctx = await _assemble_chain(
        tmp_path,
        monkeypatch,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "整理标准 Intent 清单",
                "reason": "清单阶段",
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": "生成评测测试集",
                "reason": "数据阶段",
            },
            {
                "kind": "launch_for_evaluation",
                "artifact_ref": ARTIFACT_REF,
                "reason": "评测阶段",
            },
        ],
        samples=_PASS_SAMPLES,
    )
    session_id = "bs-chain-ver001"
    try:
        async with (
            ctx.downstreams["intent_ingestion"],
            ctx.downstreams["data_factory"],
        ):
            chunks = await run_chain_query(
                ctx.assembly.instance,
                session_id,
                "构建并评测财报 Intent Agent",
                workspace=ctx.workspace,
                cancel_event=asyncio.Event(),
            )

        final = _final(chunks)
        # DF-01 反转：真实 Evaluation 完成一轮评测，结构化终态被完成门禁接受
        # （门禁拒绝即 DownstreamError，不可能走到"评测达标"）。
        assert final.get("evaluation_passed") is True, f"链路未达标: {final}"
        assert "评测达标" in final["text"]
        assert ARTIFACT_LOCATOR in final["text"]
        assert "reports/" in final["text"] and "summary.json" in final["text"]

        # VER-002：进度事件含实际测试集与样本进度（非仅最终 chunk）。
        progress = _progress_text(chunks, stage="decision:evaluate")
        assert TESTSET_ID in progress, f"进度缺少测试集标识: {progress}"
        assert "总进度 1/2" in progress and "总进度 2/2" in progress, progress

        # 运行控制真实拉起并恰好停止一次（候选实例为真实子进程）。
        records = ctx.bridge.run_records()
        assert len(records) == 1
        assert records[0]["pid"], "候选实例必须是真实子进程"
        assert records[0]["stopped"] is True
        assert records[0]["process_alive"] is False

        # Evaluation 真实执行：Result 两个样本均执行且判定正确；Report 摘要达标。
        result_docs = list(ctx.workspace.glob("evaluations/*/result.jsonl"))
        summary_docs = list(ctx.workspace.glob("reports/*/summary.json"))
        assert len(result_docs) == 1 and len(summary_docs) == 1
        lines = [json.loads(line) for line in result_docs[0].read_text(encoding="utf-8").splitlines() if line.strip()]
        sample_lines = [line for line in lines if line.get("kind") == "sample"]
        summary_line = next(line for line in lines if line.get("kind") == "summary")
        assert len(sample_lines) == 2
        assert all(line["matched"] is True for line in sample_lines)
        assert summary_line["conclusion"] == "passed"
        assert summary_line["completed"] is True
        summary = json.loads(summary_docs[0].read_text(encoding="utf-8"))
        assert summary["conclusion"] == "passed"

        run_id = summary["run_id"]
        write_evidence(
            "ver001-full-chain.json",
            {
                "ver": "VER-001",
                "df01": "反转：真实 Evaluation 子进程完成一轮评测，结构化终态被门禁接受",
                "session_id": session_id,
                "progress_evaluate": _progress_text(chunks, stage="decision:evaluate").splitlines(),
                "final_text": final["text"],
                "artifact_locator": ARTIFACT_LOCATOR,
                "evaluation_run_id": run_id,
                "result_path": f"evaluations/{run_id}/result.jsonl",
                "report_path": f"reports/{run_id}/report.md",
                "report_summary_path": f"reports/{run_id}/summary.json",
                "run_records": records,
            },
        )
        write_evidence(
            "environment.json",
            {
                "assembly": "三进程真实装配（规则引擎注入，确定性）",
                "orchestrator": "测试进程内真实装配（assemble + ScriptedDecisionEngine）",
                "evaluation": "真实服务端独立子进程（python -m evaluation_agent）",
                "candidate": "运行控制真实拉起的最小候选实例（确定性判定，无 LLM）",
                "ingestion_data_factory": "FEAT-003 契约替身（真实 A2AServer，产出材料引用）",
                "note": "DF-01 缺口测试反转位置说明：finance 上无 test_e2e_acceptance.py"
                "（FEAT-005 PR #27 评审中），按任务约定落在 tests/evaluation_agent/",
            },
        )
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver001")
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ VER-003


async def test_ver003_cancel_stops_scheduling_instance_and_preserves_files(tmp_path, monkeypatch):
    """VER-003：执行中途取消——停止派发、Evaluation 停止调度、实例停止、文件保留。"""
    ctx = await _assemble_chain(
        tmp_path,
        monkeypatch,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "整理标准 Intent 清单",
                "reason": "清单阶段",
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": "生成评测测试集",
                "reason": "数据阶段",
            },
            {
                "kind": "launch_for_evaluation",
                "artifact_ref": ARTIFACT_REF,
                "reason": "评测阶段",
            },
        ],
        samples=_CANCEL_SAMPLES,
    )
    session_id = "bs-chain-ver003"
    cancel_event = asyncio.Event()

    def _cancel_when(chunk: dict[str, Any]) -> bool:
        return (
            chunk.get("type") == "progress"
            and chunk.get("stage") == "decision:evaluate"
            and "总进度 1/6" in str(chunk.get("text") or "")
        )

    try:
        async with (
            ctx.downstreams["intent_ingestion"],
            ctx.downstreams["data_factory"],
        ):
            chunks = await run_chain_query(
                ctx.assembly.instance,
                session_id,
                "构建后取消",
                workspace=ctx.workspace,
                cancel_event=cancel_event,
                cancel_when=_cancel_when,
            )
        assert cancel_event.is_set(), "取消窗口未出现（首个样本完成进度未到达）"

        final = _final(chunks)
        assert final.get("stopped_by_disconnect") is True, f"末帧未如实取消: {final}"
        # 停止派发新请求：脚本化决策只消费到评测动作为止（无新一轮决策）。
        assert [action.kind.value for action in ctx.engine.decided] == [
            "call_agent",
            "call_agent",
            "launch_for_evaluation",
        ]
        # Session 如实写回"已取消"。
        state = ctx.assembly.instance.sessions[session_id]
        assert state.status is SessionStatus.CANCELLED

        # 运行控制停止实例（真实子进程退出、端口释放）。
        records = ctx.bridge.run_records()
        assert len(records) == 1
        assert records[0]["stopped"] is True
        assert records[0]["process_alive"] is False

        # Evaluation 停止调度：等待其取消收尾落盘（取消后引擎如实完成收尾），
        # 执行记录中必有未执行样本（第 6 个样本未被调度）。
        deadline = time.monotonic() + 30.0
        result_docs: list[Path] = []
        while time.monotonic() < deadline:
            result_docs = list(ctx.workspace.glob("evaluations/*/result.jsonl"))
            if result_docs:
                break
            await asyncio.sleep(0.5)
        assert result_docs, "取消后 Evaluation 未完成收尾落盘（Result 缺失）"
        lines = [json.loads(line) for line in result_docs[0].read_text(encoding="utf-8").splitlines() if line.strip()]
        sample_lines = [line for line in lines if line.get("kind") == "sample"]
        not_executed = [line for line in sample_lines if line.get("category") == "not_executed"]
        assert not_executed, "取消未停止样本调度（无未执行样本记录）"
        assert any(line["sample_id"] == "s6" for line in not_executed)
        summary_line = next(line for line in lines if line.get("kind") == "summary")
        assert summary_line["cancelled"] is True
        assert summary_line["completed"] is False

        # 已写文件保留：输入材料、候选产物与已写评测产物原样保留。
        assert (ctx.workspace / TESTSET_LOCATOR).is_file()
        assert (ctx.workspace / CATALOG_LOCATOR).is_file()
        assert (ctx.workspace / ARTIFACT_LOCATOR / "artifact-manifest.yaml").is_file()
        assert list(ctx.workspace.glob("evaluations/*/execution-records.jsonl"))
        assert list(ctx.workspace.glob("reports/*/summary.json"))

        write_evidence(
            "ver003-cancel-path.json",
            {
                "ver": "VER-003",
                "session_id": session_id,
                "final_text": final["text"],
                "decisions": [action.kind.value for action in ctx.engine.decided],
                "session_status": state.status.value,
                "not_executed_samples": [line["sample_id"] for line in not_executed],
                "run_records": records,
                "files_retained": [
                    TESTSET_LOCATOR,
                    CATALOG_LOCATOR,
                    f"{ARTIFACT_LOCATOR}/artifact-manifest.yaml",
                ],
            },
        )
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver003")
    finally:
        await _teardown_chain(ctx)
