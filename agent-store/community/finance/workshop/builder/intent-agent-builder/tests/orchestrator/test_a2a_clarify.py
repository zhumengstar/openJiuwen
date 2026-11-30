"""VER-002：反问转达与答轮路由契约（fake A2A server + 真实 Session 写回/恢复）。

链路：下游 INPUT_REQUIRED → 时点二正式入口写回（待答问题 + 路由表随 Session
持久化）→ 重启恢复 → 用户答轮（handle_query）路由回原 Agent 同一 A2A Task。
"""

from __future__ import annotations

from typing import Any

import pytest

from orchestrator.a2a import SpecialistA2AClient
from orchestrator.agent import DispatchSuppressedError, OrchestratorAgent
from orchestrator.assembly import assemble
from orchestrator.config import OrchestratorDeploymentConfig
from orchestrator.session.state import (
    AGENT_ID_EVALUATION,
    ClarifyRoute,
    PendingQuestion,
    SessionStatus,
)

QUESTION_TEXT = "请提供评测所需的测试集材料"


def _make_script():
    """状态化脚本：首次调用反问（INPUT_REQUIRED）；续答（同一 taskId 再现）推进后完成。

    服务端为每个新 Task 生成独立 taskId 并始终填入业务载荷，因此以"taskId 是否
    已出现"判别续答；答轮回原 Task 的协议级证据是对记录载荷的 task_id 断言。
    """
    from openjiuwen.core.single_agent.schema.agent_result import Artifact, Part

    seen: set[str] = set()

    def script(payload: dict[str, Any]) -> list[dict[str, Any]]:
        task_id = str(payload.get("task_id") or "")
        if task_id and task_id in seen:
            return [
                {"status": "working", "text": "收到补充材料，继续评测"},
                {
                    "status": "completed",
                    "artifacts": [
                        Artifact(
                            artifactId="result",
                            name="result",
                            parts=[Part(text="评测完成，达标")],
                        ),
                        Artifact(
                            artifactId="artifact-report",
                            name="report",
                            parts=[Part(url="agents/a1/out/eval-report.json")],
                        ),
                    ],
                },
            ]
        seen.add(task_id)
        return [{"status": "input-required", "text": QUESTION_TEXT}]

    return script


def _config_with_evaluation(deployment_dict: dict[str, Any], fake: Any) -> OrchestratorDeploymentConfig:
    raw = dict(deployment_dict)
    raw["downstream_agents"] = {"evaluation": {"url": fake.interface_url}}
    return OrchestratorDeploymentConfig.model_validate(raw)


def _client(config: OrchestratorDeploymentConfig) -> SpecialistA2AClient:
    return SpecialistA2AClient.from_config(config)


async def _collect(agen: Any) -> list[tuple[dict[str, Any], bool]]:
    return [item async for item in agen]


async def test_ver002_clarify_roundtrip_with_restart_recovery(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-002 主链路：反问转达 → 写回等待输入 → 重启恢复路由 → 答轮续答原 Task。"""
    workspace = workspace_factory("w-ver002")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-ver002"

        # 首轮：正常 query 建立 Session（空壳路径）。
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "帮我评测候选 Agent"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        # 决策层调用（FEAT-004 入口形态）：下游首次调用返回 INPUT_REQUIRED。
        terminal = await instance.dispatch_downstream(
            session_key=session_id,
            session_generation=instance.lifecycle.session_generation(session_id),
            agent_id=AGENT_ID_EVALUATION,
            goal="评测 agents/a1 候选",
            material_refs=["agents/a1"],
            workspace_root=str(workspace),
        )
        assert terminal.state.value == "waiting-input"

        # 反问已转达为待答问题并经正式入口持久化（内存与持久化一致）。
        state = instance.sessions[session_id]
        assert state.status is SessionStatus.WAITING_INPUT
        assert [q.question for q in state.pending_questions] == [QUESTION_TEXT]
        assert len(state.clarify_routes) == 1
        route = state.clarify_routes[0]
        assert route.agent_id == AGENT_ID_EVALUATION
        assert route.task_id == terminal.task_id
        persisted = await assembly.state_store.restore_or_raise(session_id)
        assert persisted.clarify_routes == state.clarify_routes
        assert [q.question_id for q in persisted.pending_questions] == [route.question_id]

        # 模拟重启：全新装配（内存清空）共享同一持久化存储。
        assembly2 = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance2 = assembly2.instance
        assert session_id not in instance2.sessions

        # 用户答轮：handle_query 路由回原 Agent 的同一 A2A Task。
        chunks = await _collect(
            instance2.handle_query(
                [{"role": "user", "content": "测试集在 materials/testset.jsonl"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        # 续答请求回到原 Task（fake 记录的真实业务载荷）。
        continuation = fake.received[-1]
        assert continuation["task_id"] == route.task_id, "答轮必须路由回原 Task"
        assert continuation["sessionId"] == session_id, "contextId 仍为 Builder Session"
        assert continuation["query"] == "测试集在 materials/testset.jsonl"
        # 进度透传（工作中→完成）+ 终态结果。
        progress_states = [c["state"] for c, last in chunks if c.get("type") == "progress"]
        assert "working" in progress_states and "completed" in progress_states
        final = chunks[-1][0]
        assert final["type"] == "result"
        assert final["stopped_by_disconnect"] is False
        assert "eval-report.json" in final["text"]
        # 已答问题与路由清除；结果引用写入对应 Agent 槽位。
        state2 = instance2.sessions[session_id]
        assert state2.pending_questions == []
        assert state2.clarify_routes == []
        refs = state2.agent_result_refs.evaluation
        assert [ref.locator for ref in refs] == ["agents/a1/out/eval-report.json"]
        persisted2 = await assembly2.state_store.restore_or_raise(session_id)
        assert persisted2 == state2


async def test_terminal_continuation_clears_entire_task_question_group(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """一个 A2A Task 完成后清除其全部问题，同时保留其他 Task 的反问。"""
    workspace = workspace_factory("w-clarify-group-completed")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-clarify-group-completed"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "建立会话"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        task_id = "shared-task"
        group_questions = [
            PendingQuestion(question=f"问题{index}", question_id=f"{task_id}-{index}") for index in range(3)
        ]
        group_routes = [
            ClarifyRoute(
                question_id=question.question_id,
                agent_id=AGENT_ID_EVALUATION,
                task_id=task_id,
                context_id=session_id,
            )
            for question in group_questions
        ]
        unrelated_question = PendingQuestion(question="另一任务的问题", question_id="other-task-0")
        unrelated_route = ClarifyRoute(
            question_id=unrelated_question.question_id,
            agent_id=AGENT_ID_EVALUATION,
            task_id="other-task",
            context_id=session_id,
        )
        state = instance.sessions[session_id]
        state.pending_questions = [*group_questions, unrelated_question]
        state.clarify_routes = [*group_routes, unrelated_route]
        instance.sessions[session_id] = await instance.state_store.save(session_id, state)

        written = await instance.write_back_answered(
            session_id,
            instance.lifecycle.session_generation(session_id),
            route=group_routes[0],
            reply="共享任务已完成",
        )
        assert written is True

        current = instance.sessions[session_id]
        assert [item.question_id for item in current.pending_questions] == [unrelated_question.question_id]
        assert [item.question_id for item in current.clarify_routes] == [unrelated_route.question_id]
        assert all(item.task_id != task_id for item in current.clarify_routes)


async def test_reclarification_replaces_routes_for_same_task(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """同一 Task 再次反问时以新问题集替换旧路由，不累积重复条目。"""
    workspace = workspace_factory("w-clarify-group-replaced")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-clarify-group-replaced"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "建立会话"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        task_id = "reclarify-task"
        old_questions = [
            PendingQuestion(question=f"旧问题{index}", question_id=f"{task_id}-{index}") for index in range(3)
        ]
        old_routes = [
            ClarifyRoute(
                question_id=question.question_id,
                agent_id=AGENT_ID_EVALUATION,
                task_id=task_id,
                context_id=session_id,
            )
            for question in old_questions
        ]
        await instance.request_user_input(session_id, old_questions, routes=old_routes, at_step="clarify-answer")
        assert len(instance.sessions[session_id].clarify_routes) == 3

        new_questions = [
            PendingQuestion(question=f"新问题{index}", question_id=f"{task_id}-{index}") for index in range(2)
        ]
        new_routes = [
            ClarifyRoute(
                question_id=question.question_id,
                agent_id=AGENT_ID_EVALUATION,
                task_id=task_id,
                context_id=session_id,
            )
            for question in new_questions
        ]
        await instance.request_user_input(session_id, new_questions, routes=new_routes, at_step="clarify-answer")

        current = instance.sessions[session_id]
        assert [item.question for item in current.pending_questions] == [
            "新问题0",
            "新问题1",
        ]
        assert len(current.clarify_routes) == 2
        assert len({item.question_id for item in current.clarify_routes}) == 2
        assert {item.task_id for item in current.clarify_routes} == {task_id}


async def test_ver002_missing_route_is_explicit_error_not_fake_continuation(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """VER-002 边界：路由缺失显式报错，绝不新开任务冒充续答。"""
    workspace = workspace_factory("w-ver002-missing")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance = assembly.instance
        session_id = "bs-ver002-missing"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "建立会话"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        # 模拟"路由表丢失"：有待答问题（下游来源）但无路由条目。
        await instance.request_user_input(
            session_id,
            [PendingQuestion(question=QUESTION_TEXT, question_id="orphan-q")],
        )
        chunks = await _collect(
            instance.handle_query(
                [{"role": "user", "content": "这是我的回答"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        final = chunks[-1][0]
        assert final["type"] == "result"
        assert final["downstream_error"] == "orchestrator.clarify_route_missing"
        assert "反问路由缺失" in final["text"]
        assert fake.received == [], "路由缺失时不得向 downstream 派发任何请求"


async def test_ver002_answer_continuation_carries_registered_materials(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """答轮续答必须携带 Session 已登记的材料引用（真实实验发现的缺口回归）。

    首轮派发提供的材料登记进 Session；答轮续答原 Task 时材料随载荷再次
    下发，下游不需要用户重新提交。
    """
    workspace = workspace_factory("w-ver002-materials")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-ver002-materials"

        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "帮我评测候选 Agent"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        terminal = await instance.dispatch_downstream(
            session_key=session_id,
            session_generation=instance.lifecycle.session_generation(session_id),
            agent_id=AGENT_ID_EVALUATION,
            goal="评测 agents/a1 候选",
            material_refs=["agents/a1"],
            workspace_root=str(workspace),
            register_materials=True,
        )
        assert terminal.state.value == "waiting-input"

        # 材料已登记进 Session（内存与持久化一致）。
        state = instance.sessions[session_id]
        assert [ref.locator for ref in state.material_refs] == ["agents/a1"]
        persisted = await assembly.state_store.restore_or_raise(session_id)
        assert [ref.locator for ref in persisted.material_refs] == ["agents/a1"]

        # 用户答轮：续答载荷携带已登记材料引用。
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "材料已提供，请继续"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        continuation = fake.received[-1]
        resumed_refs = continuation.get("material_refs") or []
        locators: list[Any] = []
        for item in resumed_refs:
            if isinstance(item, dict):
                locators.append(item.get("locator"))
            else:
                # 0.1.16 transformer 浅层解码：嵌套值仍是 protobuf 对象（既有核验）。
                from google.protobuf.json_format import MessageToDict

                locators.append(MessageToDict(item).get("locator"))
        assert "agents/a1" in locators, "答轮续答必须携带 Session 已登记的材料引用"


async def test_dispatch_without_registration_does_not_pollute_user_materials(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """评测/修正派发的内部产物引用不得登记为 Session 用户材料（评审 Major）。

    内部派生产物只进 agent_result_refs/artifact_refs；material_refs 保持
    用户提供材料的分工，assemble_evaluation_task 的用户材料来源不被污染。
    """
    workspace = workspace_factory("w-no-pollute")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-no-pollute"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "帮我评测候选 Agent"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        before = list(instance.sessions[session_id].material_refs)
        # 内部派发（评测/修正形态：产物引用，不带 register_materials）。
        await instance.dispatch_downstream(
            session_key=session_id,
            session_generation=instance.lifecycle.session_generation(session_id),
            agent_id=AGENT_ID_EVALUATION,
            goal="评测 agents/a1 候选",
            material_refs=["agents/a1"],
            workspace_root=str(workspace),
        )
        state = instance.sessions[session_id]
        assert [ref.locator for ref in state.material_refs] == [ref.locator for ref in before], (
            "内部派发不得污染用户材料"
        )
        persisted = await assembly.state_store.restore_or_raise(session_id)
        assert [ref.locator for ref in persisted.material_refs] == [ref.locator for ref in before]


async def test_call_agent_forwarding_derived_artifact_is_not_registered(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """普通 call_agent 转交既有派生产物时不登记为用户材料（复审边界）。

    LLM 的普通调用可能引用已有 agent_result_refs；登记按来源过滤——
    已在结果槽位/产物引用中的 ref 不进入 material_refs，新用户材料仍登记。
    """
    workspace = workspace_factory("w-derived-filter")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-derived-filter"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "帮我评测候选 Agent"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        # 预置：agents/a1 已是派生产物（结果槽位 + 产物引用）。
        state = instance.sessions[session_id]
        from finance_builder_base.contracts import ResourceRef

        derived_ref = ResourceRef.model_validate({"kind": "workspace-path", "locator": "agents/a1"})
        state.agent_result_refs.evaluation.append(derived_ref)
        state.artifact_refs.append(derived_ref)
        await instance.state_store.save(session_id, state)

        # call_agent 形态（register_materials=True）同时转交派生产物与新用户材料。
        await instance.dispatch_downstream(
            session_key=session_id,
            session_generation=instance.lifecycle.session_generation(session_id),
            agent_id=AGENT_ID_EVALUATION,
            goal="结合新材料复评",
            material_refs=["agents/a1", "testsets/new-samples.jsonl"],
            workspace_root=str(workspace),
            register_materials=True,
        )
        state = instance.sessions[session_id]
        locators = [ref.locator for ref in state.material_refs]
        assert "agents/a1" not in locators, "派生产物不得登记为用户材料"
        assert "testsets/new-samples.jsonl" in locators, "新用户材料仍应登记"


async def test_stale_generation_suppresses_dispatch_after_material_registration_rejected(
    deployment_dict, injected_credentials, workspace_factory, fake_agent_factory
):
    """Session 已清理时，旧代际材料登记失败后不得继续向下游派发。"""
    workspace = workspace_factory("w-stale-material-registration")
    fake = fake_agent_factory(AGENT_ID_EVALUATION, script=_make_script())
    async with fake:
        config = _config_with_evaluation(deployment_dict, fake)
        assembly = await assemble(config, instance_overrides={"downstream_client": _client(config)})
        instance: OrchestratorAgent = assembly.instance
        session_id = "bs-stale-material-registration"
        await _collect(
            instance.handle_query(
                [{"role": "user", "content": "帮我评测候选 Agent"}],
                session_id,
                workspace_root=str(workspace),
            )
        )
        stale_generation = instance.lifecycle.session_generation(session_id)
        await instance.clear_session(session_id)

        with pytest.raises(DispatchSuppressedError):
            await instance.dispatch_downstream(
                session_key=session_id,
                session_generation=stale_generation,
                agent_id=AGENT_ID_EVALUATION,
                goal="评测候选",
                material_refs=["agents/a1"],
                workspace_root=str(workspace),
                register_materials=True,
            )
        assert fake.received == [], "旧代际请求不得在清理后继续派发"
