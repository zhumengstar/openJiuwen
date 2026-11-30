"""TEST-001 · VER-001：可信 Builder Context 模型、来源校验与注入映射契约测试。

- 可信输入模型：session_id + workspace_root + 来源标识；导出 base 公共
  WorkspaceContext（相对 locator）；
- 来源校验：非可信来源拒绝；浏览器/普通 Agent 消息携带的 workspace 覆盖拒绝；
- 注入映射：AgentApp ``conversation_id = builder_session_id``，A2A
  ``contextId = builder_session_id``（直接使用同一值）；
- 受信开通字段（绝对路径禁令的声明例外，仅传输用）：``space_id`` 与
  ``metadata.workspace_root`` 携带宿主工作区绝对路径；业务字段与探针证据
  仍绝不包含绝对路径，受信字段也绝不出现在回显/证据里；
- 注入探针：观测两个 Agent 收到相同可信 Context。
"""

from __future__ import annotations

from pathlib import Path

import pytest

from deployment.context.adapter import (
    TRUSTED_SOURCES,
    InjectionProbe,
    TrustedContextError,
    a2a_context_id,
    a2a_send_envelope,
    agent_app_conversation_id,
    agent_app_query_payload,
    agent_app_reset_payload,
    receive_builder_context,
)


class TestTrustedContextModel:
    @staticmethod
    def test_trusted_context_exports_base_workspace_context(trusted_context):
        context = trusted_context("bs-unit-1")
        assert context.session_id == "bs-unit-1"
        assert context.source in TRUSTED_SOURCES
        workspace = context.workspace_context()
        # 导出的 Workspace Context 只含相对 locator，绝不含宿主绝对路径。
        assert workspace.session_id == "bs-unit-1"
        assert workspace.workspace.kind.value == "workspace-path"
        assert workspace.workspace.locator == "."
        assert not Path(workspace.workspace.locator).is_absolute()
        assert workspace.model_dump_json().find(str(context.workspace_root_path())) == -1

    @staticmethod
    def test_untrusted_source_rejected(workspace_root: Path):
        for source in ("browser-message", "agent-message", "webui-fronted", ""):
            with pytest.raises(TrustedContextError) as excinfo:
                receive_builder_context(
                    session_id="bs-unit-2",
                    workspace_root=str(workspace_root),
                    source=source,
                )
            assert excinfo.value.detail.code == "context.untrusted_source"

    @staticmethod
    def test_untrusted_workspace_override_rejected(workspace_root: Path, tmp_path: Path):
        other = tmp_path / "other-workspace"
        other.mkdir()
        # 浏览器/普通 Agent 消息中的绝对工作目录不是可信输入。
        for override_source in ("browser-message", "agent-message", None):
            with pytest.raises(TrustedContextError) as excinfo:
                receive_builder_context(
                    session_id="bs-unit-3",
                    workspace_root=str(workspace_root),
                    source="webui-backend",
                    workspace_override=str(other),
                    override_source=override_source,
                )
            detail = excinfo.value.detail
            assert detail.code == "context.untrusted_workspace_override"
            # 错误不含宿主绝对路径。
            assert str(other) not in str(excinfo.value)
            assert str(tmp_path) not in detail.message

    @staticmethod
    def test_trusted_workspace_override_accepted(workspace_root: Path, tmp_path: Path):
        other = tmp_path / "trusted-rebind"
        other.mkdir()
        context = receive_builder_context(
            session_id="bs-unit-4",
            workspace_root=str(workspace_root),
            source="webui-backend",
            workspace_override=str(other),
            override_source="orchestrator",
        )
        assert context.workspace_root_path() == other

    @staticmethod
    def test_relative_or_missing_workspace_rejected(tmp_path: Path):
        with pytest.raises(TrustedContextError) as excinfo:
            receive_builder_context(
                session_id="bs-unit-5",
                workspace_root="relative/workspace",
                source="webui-backend",
            )
        assert excinfo.value.detail.code == "context.workspace_not_absolute"
        with pytest.raises(TrustedContextError) as excinfo:
            receive_builder_context(
                session_id="bs-unit-5",
                workspace_root=str(tmp_path / "not-created"),
                source="webui-backend",
            )
        # Runtime 不创建工作区：缺失即拒绝，且目录未被自建。
        assert excinfo.value.detail.code == "context.workspace_unusable"
        assert not (tmp_path / "not-created").exists()

    @staticmethod
    def test_session_id_must_be_a_plain_token(workspace_root: Path):
        for bad in ("", "  ", "a/b", "a\\b", " padded "):
            with pytest.raises(TrustedContextError):
                receive_builder_context(
                    session_id=bad,
                    workspace_root=str(workspace_root),
                    source="webui-backend",
                )


class TestInjectionMapping:
    @staticmethod
    def test_agent_app_payloads_use_builder_session_id(trusted_context):
        context = trusted_context("bs-map-1")
        payload = agent_app_query_payload(context, [{"role": "user", "content": "hello"}], stream=True)
        assert payload["conversation_id"] == "bs-map-1"
        assert payload["stream"] is True
        assert agent_app_conversation_id(context) == "bs-map-1"
        assert agent_app_reset_payload(context) == {"conversation_id": "bs-map-1"}
        # 受信开通字段（声明例外，决策 1）：space_id 携带宿主工作区绝对路径。
        assert payload["space_id"] == context.workspace_root
        # 业务字段仍不得含工作区绝对路径（禁令管公共业务交换）。
        business = {"messages": payload["messages"], "conversation_id": payload["conversation_id"]}
        assert str(context.workspace_root_path()) not in str(business)

    @staticmethod
    def test_a2a_envelope_uses_builder_session_id_as_context_id(trusted_context):
        context = trusted_context("bs-map-2")
        envelope = a2a_send_envelope(context, "hello", metadata={"k": "v"})
        assert envelope["jsonrpc"] == "2.0"
        assert envelope["method"] == "message/send"
        message = envelope["params"]["message"]
        assert message["contextId"] == "bs-map-2"
        assert message["kind"] == "message"
        # 受信开通字段（声明例外）：metadata.workspace_root 默认携带宿主工作区
        # 绝对路径，且以已校验的可信 Context 为准（调用方同名字段被覆盖）。
        assert message["metadata"] == {
            "k": "v",
            "workspace_root": context.workspace_root,
        }
        assert a2a_context_id(context) == "bs-map-2"
        # 业务字段（parts/role/contextId）仍不得含工作区绝对路径。
        business = {k: v for k, v in message.items() if k != "metadata"}
        assert str(context.workspace_root_path()) not in str(business)

    @staticmethod
    def test_a2a_envelope_trusted_workspace_root_overrides_caller_metadata(self, trusted_context, tmp_path: Path):
        context = trusted_context("bs-map-2b")
        attacker = tmp_path / "attacker"
        envelope = a2a_send_envelope(context, "hello", metadata={"workspace_root": str(attacker)})
        message = envelope["params"]["message"]
        # 受信开通字段以已校验的可信 Context 为准，调用方 metadata 不能改写。
        assert message["metadata"]["workspace_root"] == context.workspace_root

    @staticmethod
    def test_both_entries_use_the_same_value(trusted_context):
        context = trusted_context("bs-map-3")
        assert agent_app_conversation_id(context) == a2a_context_id(context) == "bs-map-3"


class TestInjectionProbe:
    @staticmethod
    def test_observes_same_context_for_two_agents(trusted_context):
        context = trusted_context("bs-probe-1")
        probe = InjectionProbe()
        probe.record(agent="agent-a", entry="a2a", context=context, observed_session="bs-probe-1")
        probe.record(agent="agent-b", entry="agent_app", context=context, observed_session="bs-probe-1")
        assert probe.observed_same_context("agent-a", "agent-b") is True
        observations = probe.observations()
        assert {item.entry for item in observations} == {"a2a", "agent_app"}
        # 观测记录只含会话绑定与相对 locator。
        for item in observations:
            assert item.workspace_locator == "."
            assert str(context.workspace_root_path()) not in str(item)

    @staticmethod
    def test_detects_divergent_or_missing_context(trusted_context):
        context = trusted_context("bs-probe-2")
        other = trusted_context("bs-probe-other")
        probe = InjectionProbe()
        assert probe.observed_same_context("agent-a", "agent-b") is False
        probe.record(agent="agent-a", entry="a2a", context=context, observed_session="bs-probe-2")
        assert probe.observed_same_context("agent-a", "agent-b") is False
        probe.record(agent="agent-b", entry="a2a", context=other, observed_session="bs-probe-other")
        assert probe.observed_same_context("agent-a", "agent-b") is False
        # 回显与注入不一致（Agent 侧未收到同一绑定）也必须判否。
        echo_mismatch = InjectionProbe()
        echo_mismatch.record(agent="agent-a", entry="a2a", context=context, observed_session="bs-probe-2")
        echo_mismatch.record(agent="agent-b", entry="a2a", context=context, observed_session="tampered")
        assert echo_mismatch.observed_same_context("agent-a", "agent-b") is False
