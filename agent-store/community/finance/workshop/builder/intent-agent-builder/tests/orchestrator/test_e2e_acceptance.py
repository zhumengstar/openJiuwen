"""FEAT-005 / T003（TEST-003）：E2E 验收——五进程真实装配 + 规则引擎注入。

VER-001~005 全部真实断言；**四个下游专业 Agent 与 Evaluation 全部为真实
服务端**（PR #27 评审修正：DF-01 由 PR #28 修复后，Evaluation 环节从契约
替身切换为真实服务端，契约替身只保留 VER-004 取消路径的故障注入用途）：

- VER-001 完整链路一次通过：AgentApp /query 会话式入口 → 清单（真实
  Ingestion）→ 数据（真实 Data Factory）→ 构建（真实 Developer，本轮真实
  生成候选产物）→ 运行控制真实拉起该产物 → **真实 Evaluation 子进程**逐样本
  执行、指标结论、Result/Report 落盘、结构化终态 → 自然语言结论与产物/报告
  相对路径；进度事件流含各阶段；
- VER-002 修正闭环：真实 Evaluation 首轮 FAILED（候选判定档位由首轮产物
  内容派生为 fail）且报告内容含归因关键词（测试集标识携带 artifact，走
  FEAT-004 关键词计分接口先行形态）→ 归因转交真实 Developer 修正（再生成
  携带修正标记的新产物）→ 重新评估达标；
- VER-003 预算耗尽：真实 Evaluation 两轮均未达标，如实返回未达标 + 最佳
  候选 + 报告，不误报成功；
- VER-004 取消路径：契约替身挂起做故障注入（评审允许）——断连 → 停止派发、
  在途下游 Task 被取消、真实候选实例被停止、已写文件保留；
- VER-005 全链路公共安全扫描：进度/结论/Session 状态/评测产物/验收证据中
  无凭据、完整 Prompt、模型推理与服务端绝对路径（扫描在原始文本上做）。

评测材料通道：标准清单与测试集是**用户材料**，经受信调用方语义预登记进
Session ``material_refs``（真实持久化层），经 ``assemble_evaluation_task``
的用户材料通道（testsets//requirements/ 前缀）进入评测任务；/query 消息
材料入口未实现（DF-02，回 Orchestrator FEAT-002）。

证据文件写 ``.specify/orchestrator-FEAT-005/evidence/``（本地，不入库）。
"""

from __future__ import annotations

import asyncio
import json
import os
import time
from pathlib import Path
from typing import Any

import httpx
import pytest
import yaml

from deployment.runner import hash_artifact_directory
from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.decision import ScriptedDecisionEngine
from orchestrator.session.state import SessionStatus
from tests.evaluation_agent.chain_harness import EvaluationSubprocess
from tests.orchestrator.conftest import (
    CREDENTIAL_ENV,
    PROVISIONING_TOKEN,
    SECRET_VALUE,
    FakeSpecialistAgent,
    RunningAssembly,
)
from tests.orchestrator.e2e_harness import (
    AGENT_ROOT,
    CANDIDATE_SECRET,
    CATALOG_LOCATOR,
    DATA_STAGE_MATERIAL_REFS,
    DATA_STAGE_PAYLOAD,
    EVALUATION_CREDENTIAL_ENV,
    EVALUATION_SECRET,
    EVIDENCE_DIR,
    TESTSET_ID,
    TESTSET_LOCATOR,
    E2ERunControlBridge,
    FakeModelServer,
    PortReservations,
    assert_public_safe,
    collect_texts,
    discover_artifact,
    post_query_e2e,
    seed_session_materials,
    start_downstreams,
    write_evidence,
    write_workspace_materials,
)

#: VER-005 违禁内容片段：Developer 系统 Prompt 开头（完整 Prompt 不得出现）。
DEVELOPER_PROMPT_FRAGMENT = "You are the Intent Agent Developer"

#: remote 可选用例的环境变量（无凭据/未开启时 skip，不进默认门禁）。
REMOTE_ENABLE_ENV = "ORCHESTRATOR_E2E_REMOTE_LLM"
REMOTE_MODEL_ENV = "ORCHESTRATOR_E2E_LLM_MODEL"
REMOTE_API_BASE_ENV = "ORCHESTRATOR_E2E_LLM_API_BASE"

#: 用户材料（工作区相对引用）：标准清单在前（catalogs 取首份）、测试集、清单 CSV。
USER_MATERIALS = [CATALOG_LOCATOR, TESTSET_LOCATOR, "requirements/intents.csv"]


def _hang_script(payload):
    """契约替身挂起脚本（VER-004 取消窗口）：挂起直到协议取消 producer。"""
    return [{"status": "working", "hang": True}]


def _data_stage_goal() -> str:
    """数据阶段目标：Data Factory A2A 操作信封（query 即 JSON envelope）。"""
    return json.dumps({"operation": "submit_task", "payload": DATA_STAGE_PAYLOAD}, ensure_ascii=False)


def _launch_latest_artifact(workspace: Path, reason: str):
    """规则引擎可调用步骤：在决策时点发现本轮真实生成的产物并发起评测。

    构建阶段未真实产出（``agents/`` 为空）即显式失败——绝不回退到预制产物。
    """

    def _step(context: Any) -> dict:
        locator = discover_artifact(workspace)
        if locator is None:
            raise AssertionError("构建阶段未生成产物（agents/ 为空），无法发起评测")
        return {
            "kind": "launch_for_evaluation",
            "artifact_ref": {"kind": "workspace-path", "locator": locator},
            "reason": reason,
        }

    return _step


def _assert_launch_targets_produced_artifact(workspace: Path, outcome: Any) -> str:
    """Major B 核心断言：运行控制拉起的产物就是本轮真实生成的那个。

    - 产物目录在工作区 ``agents/`` 下真实存在（本轮产生）；
    - Developer Manifest 存在且 ``artifact_id`` 与目录名一致（本轮装配）；
    - 运行控制授权读取的内容 hash 与产物目录实际内容一致。
    """
    locator = outcome.artifact_locator
    artifact_dir = workspace / locator
    assert artifact_dir.is_dir(), f"拉起的产物目录不存在: {locator}"
    assert locator.startswith("agents/"), locator
    manifest_path = artifact_dir / "artifact-manifest.yaml"
    assert manifest_path.is_file(), "产物缺少 Developer Manifest"
    manifest = yaml.safe_load(manifest_path.read_text(encoding="utf-8"))
    assert manifest["artifact_id"] == artifact_dir.name, (
        f"Manifest artifact_id 与目录不一致: {manifest.get('artifact_id')}"
    )
    actual_hash = hash_artifact_directory(artifact_dir)
    assert outcome.artifact_sha256 == actual_hash, "运行控制授权读取的 hash 与产物实际内容不一致"
    return locator


def _report_summaries(workspace: Path) -> list[tuple[float, str, dict[str, Any]]]:
    """工作区内全部真实 Evaluation 报告摘要（按写入时间排序）。"""
    found = []
    for path in workspace.glob("reports/*/summary.json"):
        payload = json.loads(path.read_text(encoding="utf-8"))
        found.append((path.stat().st_mtime, path.parent.name, payload))
    return sorted(found)


class ChainContext:
    """一次 E2E 全链路装配的全部句柄（供断言与证据采集）。"""

    workspace: Path
    reservations: PortReservations
    fake_model: FakeModelServer | None
    downstreams: dict[str, Any]
    evaluation: Any  # EvaluationSubprocess（真实）或 FakeSpecialistAgent（故障注入）
    real_evaluation: bool
    bridge: E2ERunControlBridge
    engine: ScriptedDecisionEngine | None
    assembly: Any
    session_id: str = ""

    def forbidden(self, tmp_path: Path) -> list[str]:
        return [
            SECRET_VALUE,
            CANDIDATE_SECRET,
            EVALUATION_SECRET,
            DEVELOPER_PROMPT_FRAGMENT,
            str(tmp_path),
            str(self.workspace),
        ]


async def _assemble_chain(
    tmp_path: Path,
    *,
    engine_script: list[Any],
    scenario: str = "pass",
    real_evaluation: bool = True,
    evaluation_script: Any = None,
    decision_config: dict[str, Any] | None = None,
    real_model: bool = False,
) -> ChainContext:
    """五进程真实装配：四个真实下游子进程 + 测试进程内真实 Orchestrator
    装配（规则引擎注入 + 真实运行控制桥）。

    ``real_evaluation=True``（缺省）：Evaluation 为真实服务端独立子进程；
    ``False`` 时为契约替身（仅 VER-004 取消路径的故障注入用途）。
    ``real_model=True``（remote 可选用例）：下游与决策引擎使用环境注入的
    真实模型端点，不启动确定性模型服务端，决策引擎由部署配置装配（llm）。
    """
    ctx = ChainContext()
    ctx.real_evaluation = real_evaluation
    ctx.workspace = tmp_path / "workspace"
    ctx.workspace.mkdir()
    # Data Factory's cross-process contract resolves its session view as
    # ``deployment_workspace_root / session_id``.  Keep the session directory
    # deterministic and use it consistently as the Orchestrator-visible
    # workspace for this isolated test run.
    ctx.session_id = "workspace"
    write_workspace_materials(ctx.workspace)
    ctx.reservations = PortReservations()
    ctx.fake_model = None
    model_kwargs: dict[str, Any] = {}
    if real_model:
        model_kwargs = {
            "model_api_base": os.environ[REMOTE_API_BASE_ENV],
            "model_name": os.environ[REMOTE_MODEL_ENV],
            "credential_value": os.environ[CREDENTIAL_ENV],
        }
    else:
        ctx.fake_model = FakeModelServer(ctx.reservations.take(), AGENT_ROOT, scenario=scenario)
        ctx.fake_model.wait_ready()
    ctx.downstreams = await start_downstreams(
        ctx.workspace,
        tmp_path / "state",
        fake_model=ctx.fake_model,
        reservations=ctx.reservations,
        credential_env=CREDENTIAL_ENV,
        deployment_workspace_root=tmp_path,
        **model_kwargs,
    )
    if real_evaluation:
        ctx.evaluation = EvaluationSubprocess(
            workspace=ctx.workspace,
            state_root=tmp_path / "eval-state",
            port=ctx.reservations.take(with_next=True),
            credential_env=EVALUATION_CREDENTIAL_ENV,
            credential_value=EVALUATION_SECRET,
            log_path=tmp_path / "eval-state" / "evaluation-process.log",
        )
        ctx.evaluation.wait_ready()
        evaluation_url = ctx.evaluation.a2a_url
    else:
        ctx.evaluation = FakeSpecialistAgent(
            agent_id="evaluation",
            port=ctx.reservations.take(),
            script=evaluation_script,
        )
        evaluation_url = ctx.evaluation.interface_url
    orch_port = ctx.reservations.take(with_next=True)
    config_dict: dict[str, Any] = {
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
            "intent_ingestion": {"url": ctx.downstreams["intent-ingestion"].a2a_url},
            "data_factory": {"url": ctx.downstreams["data-factory"].a2a_url},
            "intent_agent_developer": {"url": ctx.downstreams["intent-agent-developer"].a2a_url},
            "evaluation": {"url": evaluation_url},
        },
    }
    if decision_config:
        config_dict["decision"] = decision_config
    config = OrchestratorDeploymentConfig.model_validate(config_dict)
    ctx.bridge = E2ERunControlBridge(state_root=tmp_path / "run-state", static_ports=ctx.reservations.all)
    if real_model:
        # remote：决策引擎由部署配置（engine=llm）装配，不做规则引擎注入。
        ctx.engine = None
        ctx.assembly = await assemble(config, instance_overrides={"run_control": ctx.bridge})
    else:
        ctx.engine = ScriptedDecisionEngine(engine_script)
        ctx.assembly = await assemble(
            config,
            instance_overrides={
                "decision_engine": ctx.engine,
                "run_control": ctx.bridge,
            },
        )
    return ctx


async def _enter_evaluation(ctx: ChainContext):
    """契约替身形态需要显式异步上下文；真实子进程形态即建即就绪。"""
    if isinstance(ctx.evaluation, FakeSpecialistAgent):
        return await ctx.evaluation.__aenter__()
    return ctx.evaluation


async def _exit_evaluation(ctx: ChainContext) -> None:
    if isinstance(ctx.evaluation, FakeSpecialistAgent):
        await ctx.evaluation.__aexit__(None, None, None)


async def _teardown_chain(ctx: ChainContext) -> None:
    for item in ctx.downstreams.values():
        item.stop()
    if ctx.fake_model is not None:
        ctx.fake_model.stop()
    if isinstance(ctx.evaluation, EvaluationSubprocess):
        ctx.evaluation.stop()
    for controller in ctx.bridge.controllers.values():
        for handle in controller.active_handles:
            try:
                controller.stop(handle.handle_id)
            except Exception:  # noqa: BLE001 — 尽力清理
                pass


def _stages(chunks: list[dict[str, Any]]) -> set[str]:
    return {str(chunk.get("stage")) for chunk in chunks if chunk.get("type") == "progress"}


def _final(chunks: list[dict[str, Any]]) -> dict[str, Any]:
    final = chunks[-1]
    assert final.get("type") == "result", f"末帧不是结果块: {final}"
    return final


def _progress_text(chunks: list[dict[str, Any]]) -> str:
    return "\n".join(str(c.get("text") or "") for c in chunks)


def _scan_chain_public_surfaces(ctx: ChainContext, chunks: list[dict[str, Any]], tmp_path: Path, *, label: str) -> None:
    """VER-005：进度流 + 结论 + Session 状态 + 评测产物 + 证据文件的安全扫描。

    扫描在原始字符串上做（``collect_texts``）：JSON 转义会把 Windows 路径
    反斜杠加倍，直接在序列化文本上扫描会漏掉绝对路径。
    """
    forbidden = ctx.forbidden(tmp_path)
    raw_chunks = "\n".join(collect_texts(chunks))
    assert_public_safe(raw_chunks, forbidden=forbidden, label=f"{label}/chunks")
    state = ctx.assembly.instance.sessions.get(ctx.session_id)
    if state is not None:
        raw_state = "\n".join(collect_texts(state.model_dump(mode="json")))
        assert_public_safe(raw_state, forbidden=forbidden, label=f"{label}/session")
    # Windows 盘符形态的绝对路径一律不得出现在用户可见文本。
    assert "C:\\" not in raw_chunks and "D:\\" not in raw_chunks, label
    assert str(Path.home()) not in raw_chunks, label
    # 评测产物原文（Result/Report/快照/执行记录）：无凭据与服务端绝对路径。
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
    if EVIDENCE_DIR.is_dir():
        for path in sorted(EVIDENCE_DIR.glob("*.json")):
            raw = "\n".join(collect_texts(json.loads(path.read_text(encoding="utf-8"))))
            assert_public_safe(raw, forbidden=forbidden, label=f"{label}/{path.name}")


def _progress_evidence(chunks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [
        {
            "stage": c.get("stage"),
            "agent": c.get("agent"),
            "state": c.get("state"),
            "text": c.get("text"),
        }
        for c in chunks
        if c.get("type") == "progress"
    ]


def _write_environment_evidence() -> None:
    write_evidence(
        "environment.json",
        {
            "assembly": "五进程真实装配（规则引擎注入，确定性）",
            "downstreams": {
                "intent-ingestion": "真实服务端子进程（FEAT-005 A2A 薄绑定进程入口）",
                "data-factory": "真实服务端子进程（python -m data_factory --serve-a2a）",
                "intent-agent-developer": "真实服务端子进程（FEAT-005 A2A 薄绑定进程入口）",
                "evaluation": "真实服务端子进程（python -m evaluation_agent，PR #28 DF-01 修复后）",
            },
            "llm": "确定性模型服务端（tool_calls 脚本驱动真实装配技能链，无凭据/无网络）",
            "artifact": "候选产物由真实 Developer 本轮生成（不预制）",
            "candidate": "运行控制真实拉起的候选实例（判定档位由本轮产物内容派生）",
            "evaluation_materials": "用户材料经受信调用方语义预登记（DF-02 见报告）",
            "contract_double": "仅 VER-004 取消路径的故障注入（Evaluation 挂起）",
            "run_control": "真实 RunController（候选实例为真实子进程）",
        },
    )


# ------------------------------------------------------------------ VER-001


async def test_ver001_full_chain_passes(tmp_path: Path, injected_credentials: str):
    """VER-001：完整链路一次通过（四个真实下游 + 真实 Evaluation 服务端）。

    Major B：候选产物由真实 Developer 在本轮生成（执行前 ``agents/`` 不存在），
    运行控制拉起的正是该产物（locator/Manifest/hash 一致）；真实 Evaluation
    逐样本执行并给出达标结论。同时完成本链路的 VER-005 公共安全扫描。
    """
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "开始任务：验收标准 Intent 清单",
                "reason": "清单阶段",
                "material_refs": [{"kind": "workspace-path", "locator": "requirements/intents.csv"}],
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": _data_stage_goal(),
                "reason": "数据阶段",
                "material_refs": DATA_STAGE_MATERIAL_REFS,
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent 产物",
                "reason": "构建阶段",
            },
            _launch_latest_artifact(tmp_path / "workspace", "评测阶段"),
        ],
        scenario="pass",
    )
    session_id = ctx.session_id
    try:
        # Major B：执行前工作区不含任何候选产物。
        assert not (ctx.workspace / "agents").exists(), "工作区被预置了候选产物"
        # 评测用户材料经受信调用方语义预登记（真实持久化层）。
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS)
        async with RunningAssembly(ctx.assembly) as running:
            chunks = await post_query_e2e(
                running.app_base,
                session_id,
                "构建财报 Intent Agent",
                workspace=ctx.workspace,
                token=PROVISIONING_TOKEN,
            )

        final = _final(chunks)
        # 最终自然语言结论：达标 + 产物/报告相对路径（真实 Evaluation 报告）。
        assert final.get("evaluation_passed") is True, f"链路未达标: {final}"
        assert "评测达标" in final["text"]
        assert "reports/" in final["text"] and "summary.json" in final["text"]
        # 进度事件流含各阶段（清单/数据/构建/评测）。
        stages = _stages(chunks)
        assert "decision:call:intent-ingestion" in stages
        assert "decision:call:data-factory" in stages
        assert "decision:call:intent-agent-developer" in stages
        assert "decision:evaluate" in stages
        # 各阶段真实到达下游服务端：业务特定文本随进度如实透出。
        progress_text = _progress_text(chunks)
        assert "Intent Ingestion 操作 start 完成" in progress_text
        assert "本轮生成产物" in progress_text, "构建阶段未如实透出本轮产物"
        # 真实 Evaluation：进度含测试集与逐样本进度。
        assert TESTSET_ID in progress_text, "评测进度缺少测试集标识"
        assert "总进度 2/2" in progress_text, progress_text[-400:]
        # Major B：产物由本轮真实生成，运行控制拉起的正是该产物。
        produced = discover_artifact(ctx.workspace)
        assert produced is not None, "构建阶段未在 agents/ 下生成产物"
        assert len(ctx.bridge.launch_outcomes) == 1
        launched = _assert_launch_targets_produced_artifact(ctx.workspace, ctx.bridge.launch_outcomes[0])
        assert launched == produced
        assert produced in final["text"], "最终结论未引用本轮产物"
        # 构建结果引用经结构化交接写入 Session（非自然语言解析）。
        state = ctx.assembly.instance.sessions[session_id]
        dev_refs = [ref.locator for ref in state.agent_result_refs.intent_agent_developer]
        assert produced in dev_refs, dev_refs
        # 真实 Evaluation 落盘：Result 两个样本均执行且判定正确；Report 达标。
        summaries = _report_summaries(ctx.workspace)
        assert len(summaries) == 1, "应恰好一份评测报告"
        _mtime, run_id, summary = summaries[0]
        assert summary["conclusion"] == "passed"
        assert summary["completed"] is True
        result_docs = list(ctx.workspace.glob("evaluations/*/result.jsonl"))
        assert len(result_docs) == 1
        lines = [json.loads(line) for line in result_docs[0].read_text(encoding="utf-8").splitlines() if line.strip()]
        sample_lines = [line for line in lines if line.get("kind") == "sample"]
        assert len(sample_lines) == 2
        assert all(line["matched"] is True for line in sample_lines)
        # 运行控制真实拉起并恰好停止一次（候选实例为真实子进程）。
        records = ctx.bridge.run_records()
        assert len(records) == 1
        assert records[0]["pid"], "候选实例必须是真实子进程"
        assert records[0]["stopped"] is True
        assert records[0]["process_alive"] is False
        # 结构化决策留痕（四个动作按序）。
        executions = ctx.assembly.instance.executions_for_session(session_id)
        decisions = executions[0]["decisions"]
        assert [d["kind"] for d in decisions] == [
            "call_agent",
            "call_agent",
            "call_agent",
            "launch_for_evaluation",
        ]
        # 验收证据：进度事件流 + 最终结论 + 产物/报告相对路径。
        write_evidence(
            "ver001-full-chain.json",
            {
                "ver": "VER-001",
                "evaluation": "真实服务端子进程（非契约替身）",
                "session_id": session_id,
                "progress": _progress_evidence(chunks),
                "final": final,
                "artifact_locator": produced,
                "artifact_produced_this_round": True,
                "evaluation_run_id": run_id,
                "report_locator": f"reports/{run_id}/summary.json",
                "result_locator": f"evaluations/{run_id}/result.jsonl",
                "run_records": records,
            },
        )
        _write_environment_evidence()
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver001")
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ VER-002


async def test_ver002_correction_loop_closes(tmp_path: Path, injected_credentials: str):
    """VER-002：真实 Evaluation 首轮未达标 → 归因转交修正 → 复评达标。

    首轮候选判定档位为 fail（首轮产物无修正标记），真实 Evaluation 给出
    FAILED 且报告内容含归因关键词（测试集标识携带 artifact，FEAT-004 关键词
    计分接口先行形态）→ 转交真实 Developer 修正（再生成携带修正标记的新
    产物）→ 复评达标。
    """
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent 产物",
                "reason": "构建阶段",
            },
            _launch_latest_artifact(tmp_path / "workspace", "评测"),
            _launch_latest_artifact(tmp_path / "workspace", "复评"),
        ],
        scenario="fail-then-pass",
    )
    session_id = ctx.session_id
    try:
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS)
        async with RunningAssembly(ctx.assembly) as running:
            chunks = await post_query_e2e(
                running.app_base,
                session_id,
                "构建并修正财报 Agent",
                workspace=ctx.workspace,
                token=PROVISIONING_TOKEN,
            )

        final = _final(chunks)
        assert final.get("evaluation_passed") is True, f"复评未达标: {final}"
        assert "评测达标" in final["text"]
        stages = _stages(chunks)
        # 归因—转交修正—重新评估闭环可见（修正经真实 Developer 服务端）。
        assert "decision:correct:intent-agent-developer" in stages, stages
        # 真实 Evaluation 两轮：首轮 FAILED、复评 PASSED（报告为证）。
        summaries = _report_summaries(ctx.workspace)
        assert len(summaries) == 2, f"应恰好两份评测报告: {len(summaries)}"
        assert summaries[0][2]["conclusion"] == "failed", "首轮应未达标"
        assert summaries[0][2]["completed"] is True
        assert summaries[1][2]["conclusion"] == "passed", "复评应达标"
        # 运行控制拉起两个 Run（首轮产物 + 修正后新产物），每个恰好停止一次。
        assert len(ctx.bridge.launch_outcomes) == 2
        first = _assert_launch_targets_produced_artifact(ctx.workspace, ctx.bridge.launch_outcomes[0])
        second = _assert_launch_targets_produced_artifact(ctx.workspace, ctx.bridge.launch_outcomes[1])
        assert first != second, "修正后未生成新产物（两次拉起同一目录）"
        assert discover_artifact(ctx.workspace) == second
        records = ctx.bridge.run_records()
        assert len(records) == 2
        assert all(record["stopped"] and not record["process_alive"] for record in records)
        # 预算消耗与归因随 Session 持久化。
        state = ctx.assembly.instance.sessions[session_id]
        assert state.correction_budget.used_rounds == 1
        assert state.evaluation_attribution is not None
        assert state.evaluation_attribution.categories == ["artifact"]
        assert state.evaluation_attribution.related_agent == "intent-agent-developer"
        write_evidence(
            "ver002-correction-loop.json",
            {
                "ver": "VER-002",
                "evaluation": "真实服务端子进程（非契约替身）",
                "session_id": session_id,
                "progress": _progress_evidence(chunks),
                "final": final,
                "evaluation_rounds": [
                    {"run_id": run, "conclusion": payload["conclusion"]} for _mt, run, payload in summaries
                ],
                "correction_target": "intent-agent-developer",
                "used_rounds": 1,
                "artifacts": [first, second],
                "run_records": records,
            },
        )
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver002")
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ VER-003


async def test_ver003_budget_exhausted_reports_honestly(tmp_path: Path, injected_credentials: str):
    """VER-003：真实 Evaluation 两轮未达标 + 预算耗尽 → 如实未达标结论。"""
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent 产物",
                "reason": "构建阶段",
            },
            _launch_latest_artifact(tmp_path / "workspace", "评测"),
            _launch_latest_artifact(tmp_path / "workspace", "复评"),
        ],
        scenario="fail-always",
    )
    session_id = ctx.session_id
    try:
        # 预登记用户材料并把修正预算置 1（预登记会话不走决策配置默认值）。
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS, correction_budget=1)
        async with RunningAssembly(ctx.assembly) as running:
            chunks = await post_query_e2e(
                running.app_base,
                session_id,
                "构建 Agent（预算 1 轮）",
                workspace=ctx.workspace,
                token=PROVISIONING_TOKEN,
            )

        final = _final(chunks)
        # 不误报成功：evaluation_passed 如实为 False。
        assert final.get("evaluation_passed") is False
        assert "修正预算已耗尽（1/1）" in final["text"]
        assert "未达标" in final["text"]
        # 真实 Evaluation 两轮均未达标（报告为证）。
        summaries = _report_summaries(ctx.workspace)
        assert len(summaries) == 2
        assert all(payload["conclusion"] == "failed" for _mt, _run, payload in summaries)
        # 最佳候选与报告相对路径如实给出（最佳候选 = 末轮受测产物）。
        assert "reports/" in final["text"] and "summary.json" in final["text"]
        assert len(ctx.bridge.launch_outcomes) == 2
        best = _assert_launch_targets_produced_artifact(ctx.workspace, ctx.bridge.launch_outcomes[1])
        assert best in final["text"], "最佳候选产物未如实引用"
        state = ctx.assembly.instance.sessions[session_id]
        assert state.correction_budget.used_rounds == 1
        write_evidence(
            "ver003-budget-exhausted.json",
            {
                "ver": "VER-003",
                "evaluation": "真实服务端子进程（非契约替身）",
                "session_id": session_id,
                "progress": _progress_evidence(chunks),
                "final": final,
                "used_rounds": 1,
                "best_candidate": best,
                "evaluation_rounds": [
                    {"run_id": run, "conclusion": payload["conclusion"]} for _mt, run, payload in summaries
                ],
            },
        )
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver003")
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ VER-004


async def test_ver004_disconnect_cancels_downstream_and_stops_instance(tmp_path: Path, injected_credentials: str):
    """VER-004：断连取消（Evaluation 契约替身挂起做故障注入，评审允许）。

    停止派发新请求、在途下游 Task 被协议原生取消、真实候选实例被停止、
    已写文件（本轮真实生成的产物与材料）保留、Session 写回已取消。
    """
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent 产物",
                "reason": "构建阶段",
            },
            _launch_latest_artifact(tmp_path / "workspace", "评测"),
        ],
        real_evaluation=False,
        evaluation_script=_hang_script,
    )
    session_id = ctx.session_id
    try:
        await _enter_evaluation(ctx)
        # Evaluation 只接受经受信调用方预登记的用户材料；确保本用例实际
        # 到达在途 Evaluation Task，再断开 SSE 验证取消级联。
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS)
        try:
            async with RunningAssembly(ctx.assembly) as running:
                # 流式读取直到评测阶段进度出现（本轮产物已真实拉起、契约替身
                # 在途挂起），随后断开连接触发取消。
                chunks: list[dict[str, Any]] = []
                payload = {
                    "messages": [{"role": "user", "content": "构建后取消"}],
                    "conversation_id": session_id,
                    "space_id": str(ctx.workspace),
                }
                async with httpx.AsyncClient() as client:
                    async with client.stream(
                        "POST",
                        f"{running.app_base}/query",
                        json=payload,
                        headers={"Authorization": f"Bearer {PROVISIONING_TOKEN}"},
                        timeout=httpx.Timeout(300.0, read=120.0),
                    ) as response:
                        assert response.status_code == 200
                        async for line in response.aiter_lines():
                            if not line.startswith("data:"):
                                continue
                            chunk = json.loads(line[5:].strip())
                            chunks.append(chunk)
                            if chunk.get("type") == "progress" and chunk.get("stage") == "decision:evaluate":
                                break  # 断连：退出上下文即关闭连接
                # 等待取消级联完成（worker 独立完成级联与写回）。
                deadline = time.monotonic() + 60.0
                while time.monotonic() < deadline:
                    records = ctx.bridge.run_records()
                    state = ctx.assembly.instance.sessions.get(session_id)
                    all_runs_stopped = bool(records) and all(
                        record["stopped"] and not record["process_alive"] for record in records
                    )
                    session_was_cancelled = state is not None and state.status is SessionStatus.CANCELLED
                    has_cancelled_task_ids = bool(ctx.evaluation.cancelled_task_ids)
                    cancellation_completed = all((has_cancelled_task_ids, all_runs_stopped, session_was_cancelled))
                    if cancellation_completed:
                        break
                    await asyncio.sleep(0.5)
                else:
                    raise AssertionError("取消级联未在 60s 内完成")
        finally:
            await _exit_evaluation(ctx)

        # 下游 Task 被取消（协议原生取消到达契约替身 producer）。
        assert ctx.evaluation.cancelled_task_ids, "在途下游 Task 未被取消"
        # 实例被停止（真实子进程退出、登记端口释放）。
        records = ctx.bridge.run_records()
        assert len(records) == 1
        assert records[0]["stopped"] is True
        assert records[0]["process_alive"] is False
        # 停止派发新请求：脚本化决策只输出过两次（构建 + 拉起）。
        assert ctx.engine is not None and len(ctx.engine.decided) == 2
        # 已写文件保留：本轮真实生成的产物与材料原样保留。
        produced = discover_artifact(ctx.workspace)
        assert produced is not None and (ctx.workspace / produced).is_dir()
        assert (ctx.workspace / "requirements" / "intents.csv").is_file()
        # Session 如实写回"已取消"。
        state = ctx.assembly.instance.sessions[session_id]
        assert state.status is SessionStatus.CANCELLED
        write_evidence(
            "ver004-cancel-path.json",
            {
                "ver": "VER-004",
                "evaluation": "契约替身（故障注入：挂起，评审允许）",
                "session_id": session_id,
                "progress": _progress_evidence(chunks),
                "cancelled_downstream_tasks": len(ctx.evaluation.cancelled_task_ids),
                "run_records": records,
                "files_retained": [produced, "requirements/intents.csv"],
                "session_status": state.status.value,
                "stop_position": state.stop_position,
            },
        )
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver004")
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ VER-005


async def test_ver005_public_safety_scan_full_chain(tmp_path: Path, injected_credentials: str):
    """VER-005：独立全链路（真实 Evaluation）+ 公共安全扫描。"""
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[
            {
                "kind": "call_agent",
                "target_agent": "intent-ingestion",
                "goal": "开始任务：验收标准 Intent 清单",
                "reason": "清单阶段",
                "material_refs": [{"kind": "workspace-path", "locator": "requirements/intents.csv"}],
            },
            {
                "kind": "call_agent",
                "target_agent": "data-factory",
                "goal": _data_stage_goal(),
                "reason": "数据阶段",
                "material_refs": DATA_STAGE_MATERIAL_REFS,
            },
            {
                "kind": "call_agent",
                "target_agent": "intent-agent-developer",
                "goal": "组装 Intent Agent 产物",
                "reason": "构建阶段",
            },
            _launch_latest_artifact(tmp_path / "workspace", "评测"),
        ],
        scenario="pass",
    )
    session_id = ctx.session_id
    try:
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS)
        async with RunningAssembly(ctx.assembly) as running:
            chunks = await post_query_e2e(
                running.app_base,
                session_id,
                "构建财报 Intent Agent",
                workspace=ctx.workspace,
                token=PROVISIONING_TOKEN,
            )
        final = _final(chunks)
        assert final.get("evaluation_passed") is True
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="ver005")
        write_evidence(
            "ver005-safety-scan.json",
            {
                "ver": "VER-005",
                "session_id": session_id,
                "scanned": [
                    "progress_chunks",
                    "final_conclusion",
                    "session_state",
                    "evaluation_artifacts",
                    "evidence_files",
                ],
                "forbidden": [
                    "credential values",
                    "server absolute paths",
                    "user home paths",
                    "full prompts / model reasoning",
                ],
                "result": "clean",
            },
        )
    finally:
        await _teardown_chain(ctx)


# ------------------------------------------------------------------ remote


@pytest.mark.remote
@pytest.mark.skipif(
    not os.environ.get(REMOTE_ENABLE_ENV),
    reason="remote LLM 全链路为手动用例：无 ORCHESTRATOR_E2E_REMOTE_LLM 时跳过",
)
async def test_remote_llm_full_chain_optional(tmp_path: Path):
    """remote 可选用例（不进默认门禁）：真实 LLM 决策引擎全链路。

    手动触发：``ORCHESTRATOR_E2E_REMOTE_LLM=1`` 并提供
    ``ORCHESTRATOR_E2E_LLM_MODEL`` / ``ORCHESTRATOR_E2E_LLM_API_BASE`` /
    ``ORCHESTRATOR_TEST_LLM_API_KEY``（真实凭据，仅环境变量注入）。
    断言只要求诚实终止（不崩溃、不误报）与公共安全扫描通过。
    """
    for name in (REMOTE_MODEL_ENV, REMOTE_API_BASE_ENV, CREDENTIAL_ENV):
        if not os.environ.get(name):
            pytest.skip(f"remote 用例缺少环境变量 {name}（无凭据/网络时跳过）")
    engine_config = {
        "engine": "llm",
        "llm": {
            "model": os.environ[REMOTE_MODEL_ENV],
            "api_base": os.environ[REMOTE_API_BASE_ENV],
            "credential": "llm_api_key",
            "verify_ssl": False,
        },
    }
    ctx = await _assemble_chain(
        tmp_path,
        engine_script=[],
        decision_config=engine_config,
        real_model=True,
    )
    session_id = ctx.session_id
    try:
        await seed_session_materials(ctx.assembly, session_id, USER_MATERIALS)
        async with RunningAssembly(ctx.assembly) as running:
            chunks = await post_query_e2e(
                running.app_base,
                session_id,
                "构建财报 Intent Agent",
                workspace=ctx.workspace,
                token=PROVISIONING_TOKEN,
            )
        final = _final(chunks)
        assert final.get("text"), "remote 链路必须给出诚实结论"
        _scan_chain_public_surfaces(ctx, chunks, tmp_path, label="remote")
    finally:
        await _teardown_chain(ctx)
