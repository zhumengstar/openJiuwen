"""TEST-001 · VER-001（+VER-002 前段）：受信请求、路径授权硬门禁、产物身份固定。

- 越界/未授权路径在创建候选进程前失败（具体阶段 + 安全错误），且不分配
  活动端口、运行句柄或子进程（controller 核验面 + 常驻替身存活证明）；
- 普通自然语言消息与非受信来源不能触发实例管理；受信请求不能指定任意
  服务端绝对路径；
- Manifest 缺失或 hash 与 Developer 记录不一致（用户修改版）不得拒绝运行，
  运行身份记录实际 hash 并标注来源。
"""

from __future__ import annotations

from pathlib import Path

import pytest
import yaml
from pydantic import ValidationError

from deployment.runner import (
    PHASE_AUTHORIZATION,
    SOURCE_DEVELOPER,
    SOURCE_USER_MODIFIED,
    RunController,
    RunnerError,
)
from tests.deployment.runner.conftest import (
    AUTHORIZED_ENV,
    SECRET_VALUE,
    UNAUTHORIZED_VALUE,
    a2a_send,
    evaluation_config,
    fixture_config,
    make_artifact,
    make_request,
    standing_agent_healthy,
)


def _assert_no_allocations(controller: RunController) -> None:
    assert controller.active_handles == ()
    assert controller.allocated_ports == ()
    assert controller.records == ()


class TestVer001AuthorizationGate:
    @staticmethod
    def test_outside_authorized_scope_fails_before_any_allocation(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        (workspace / "requirements" / "spec").mkdir(parents=True)
        request = make_request("requirements/spec", "R-denied", fixture_config())
        with pytest.raises(RunnerError) as captured:
            controller.start(request)
        error = captured.value
        assert error.phase == PHASE_AUTHORIZATION
        assert error.detail.code == "runner.outside_authorized_scope"
        assert error.detail.field == "artifact_path"
        _assert_no_allocations(controller)
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_missing_artifact_fails_before_any_allocation(
        self, controller: RunController, workspace: Path, standing_agent
    ) -> None:
        request = make_request("agents/ghost", "R-denied", fixture_config())
        with pytest.raises(RunnerError) as captured:
            controller.start(request)
        error = captured.value
        assert error.phase == PHASE_AUTHORIZATION
        assert error.detail.code == "workspace.path_missing"
        _assert_no_allocations(controller)
        assert standing_agent_healthy(standing_agent)

    @staticmethod
    def test_scope_itself_is_not_an_artifact(self, controller: RunController, workspace: Path) -> None:
        request = make_request("agents", "R-denied", fixture_config())
        with pytest.raises(RunnerError) as captured:
            controller.start(request)
        assert captured.value.detail.code == "runner.outside_authorized_scope"
        _assert_no_allocations(controller)

    @staticmethod
    def test_error_messages_are_public_safe(self, controller: RunController, workspace: Path, tmp_path: Path) -> None:
        request = make_request("requirements/spec", "R-denied", fixture_config())
        with pytest.raises(RunnerError) as captured:
            controller.start(request)
        rendered = yaml.safe_dump(captured.value.to_dict(), allow_unicode=True)
        assert SECRET_VALUE not in rendered
        assert UNAUTHORIZED_VALUE not in rendered
        assert str(tmp_path) not in rendered

    @staticmethod
    def test_plain_natural_language_message_cannot_trigger(self, controller: RunController) -> None:
        with pytest.raises(RunnerError) as captured:
            controller.start("帮我启动 agents/a1 这个候选")  # type: ignore[arg-type]
        assert captured.value.phase == PHASE_AUTHORIZATION
        assert captured.value.detail.code == "runner.untrusted_request"
        _assert_no_allocations(controller)

    @staticmethod
    def test_untrusted_source_is_rejected_at_model_validation(self, workspace: Path) -> None:
        with pytest.raises(ValidationError):
            make_request("agents/a1", "R-denied", fixture_config(), source="user-message")

    @staticmethod
    @pytest.mark.parametrize(
        "artifact_path",
        ["../outside", "agents/../../etc", "D:/absolute/artifact", "/abs/artifact"],
    )
    def test_absolute_or_escaping_paths_are_rejected_at_model_validation(self, artifact_path: str) -> None:
        with pytest.raises(ValidationError):
            make_request(artifact_path, "R-denied", fixture_config())


class TestVer001IdentityPinning:
    @staticmethod
    def test_developer_artifact_is_marked_developer(self, controller: RunController, workspace: Path) -> None:
        artifact = make_artifact(workspace, "a1")
        handle = controller.start(make_request(artifact, "R-dev", fixture_config()))
        try:
            identity = handle.artifact
            assert identity.source == SOURCE_DEVELOPER
            assert identity.manifest_present is True
            assert identity.note is None
            assert identity.artifact.sha256 == identity.sha256
            assert identity.artifact.locator == artifact
        finally:
            controller.stop(handle.handle_id)

    @staticmethod
    def test_missing_manifest_does_not_reject_but_marks_user_modified(
        self, controller: RunController, workspace: Path
    ) -> None:
        artifact = make_artifact(workspace, "a2", manifest=False)
        handle = controller.start(make_request(artifact, "R-nomani", fixture_config()))
        try:
            identity = handle.artifact
            assert identity.source == SOURCE_USER_MODIFIED
            assert identity.manifest_present is False
            assert identity.note is not None and "manifest is missing" in identity.note
            assert len(identity.sha256) == 64
            # 未拒绝运行：实例真实启动并可调用。
            response = a2a_send(
                handle.entry.a2a_rpc_url,
                "身份探针",
                "S1",
                metadata={"env_probe": [AUTHORIZED_ENV]},
            )
            assert response["result"]["status"]["state"] == "completed"
        finally:
            controller.stop(handle.handle_id)

    @staticmethod
    def test_hash_mismatch_does_not_reject_but_marks_user_modified(
        self, controller: RunController, workspace: Path
    ) -> None:
        artifact = make_artifact(workspace, "a3")
        manifest_path = workspace / artifact / "artifact-manifest.yaml"
        recorded = yaml.safe_load(manifest_path.read_text(encoding="utf-8"))["content_sha256"]
        # 用户在工作区手动修改产物内容。
        (workspace / artifact / "config" / "intent-agent.yaml").write_text(
            "schema_version: '1.0'\nname: candidate-edited-by-user\n", encoding="utf-8"
        )
        handle = controller.start(make_request(artifact, "R-mod", fixture_config()))
        try:
            identity = handle.artifact
            assert identity.source == SOURCE_USER_MODIFIED
            assert identity.manifest_present is True
            assert identity.note is not None and "differs from the developer record" in identity.note
            assert identity.sha256 != recorded
            response = a2a_send(handle.entry.a2a_rpc_url, "修改版探针", "S1")
            assert response["result"]["status"]["state"] == "completed"
        finally:
            controller.stop(handle.handle_id)

    @staticmethod
    def test_real_substitute_runs_user_modified_version(self, controller: RunController, workspace: Path) -> None:
        """VER-002 前段（真实替身）：用户修改版照常拉起 evaluation_agent 实例。"""
        artifact = make_artifact(workspace, "a4", manifest=False)
        handle = controller.start(make_request(artifact, "R-real-mod", evaluation_config()))
        try:
            assert handle.artifact.source == SOURCE_USER_MODIFIED
            response = a2a_send(handle.entry.a2a_rpc_url, "真实替身修改版", "S1")
            assert "error" not in response
            assert response["result"]["status"]["state"] == "completed"
        finally:
            controller.stop(handle.handle_id)
