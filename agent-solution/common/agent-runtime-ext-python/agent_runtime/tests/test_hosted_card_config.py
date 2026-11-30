# coding: utf-8

"""托管实例 Card 配置与严格段绑定的判据（Feat-Func-037b §6.2／§6.3；T93–T100）。

## 判什么

1. `a2a.agents.<实例>` 的字段逐项绑定（agent-name／description／version／
   skills／模态／streaming／push／局部 remote-agents）；
2. 严格段（DFX-003b §4.3.1 机制，本篇先落地）：本段出现未声明键（拼错字段、
   放不支持的覆盖项）→ 启动失败，错误含完整键路径；嵌套条目（skills）内的
   未知键同样失败；
3. 其余旧段保持宽松绑定：未知键只告警、不拒绝（T99）；
4. agent-name 显式空白非法、缺省为 `None`（取注册 ID 是装配期行为，T94）；
5. 模态列表整体替换语义：空列表或含空白项非法（T95）；
6. 局部 remote-agents 键名绑定与重名拒收（T100）；
7. 环境变量的连字符键与文件同名键合并、下划线键另立条目（T98）。

## 期望值来源

`Feat-Func-037b` §6.2 配置属性表（逐项字段名与继承规则）、§6.3 加载与校验时机
（`a2a.agents` 是严格段；其余段保持未知键只告警）、§12 T93–T100；
严格段机制条款出自 `Feat-DFX-003b` §4.3.1（「配置数据类声明一个类级标记表示
'严格段'，加载器绑定该段时把未知键（含嵌套数据类与映射值内部的未知键）改为
抛 ConfigError，消息含完整键路径」）。
"""

from __future__ import annotations

import json
import os
import tempfile
from typing import Any

import pytest

from agent_runtime.bootstrap.config.loader import (
    ConfigError,
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import (
    AgentSkillConfig,
    RuntimeConfig,
)


def _load(
    document: dict, *, monkey: Any = None, env: dict[str, str] | None = None
) -> RuntimeConfig:
    """把一份配置文档经**真加载器**绑定（不直接构造配置对象：测不到加载链路）。"""
    with tempfile.TemporaryDirectory() as directory:
        path = os.path.join(directory, "runtime.json")
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(document, handle)
        if env:
            for key, value in env.items():
                monkey.setenv(key, value)
        return ConfigLoader().load(
            RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=path)]
        )


def test_agent_card_fields_bind_per_config_table() -> None:
    """T94／T100：字段名即属性路径；局部 remote-agents 键名照上游实例级键。"""
    config = _load(
        {
            "a2a": {
                "agents": {
                    "code-assistant": {
                        "agent-name": "代码助手",
                        "agent-description": "写代码",
                        "version": "2.0.0",
                        "streaming": False,
                        "push-notifications": False,
                        "skills": [{"name": "code", "description": "写代码"}],
                        "default-input-modes": ["text/plain"],
                        "remote-agents": [{"agent-id": "reviewer", "url": "https://r"}],
                    }
                }
            }
        }
    )
    card = config.a2a.agents["code-assistant"]
    assert card.agent_name == "代码助手"
    assert card.agent_description == "写代码"
    assert card.version == "2.0.0"
    assert card.streaming is False
    assert card.push_notifications is False
    assert card.default_input_modes == ("text/plain",)
    assert card.default_output_modes is None  # 未写：装配期取全局
    skill: AgentSkillConfig = card.skills[0]
    assert skill.name == "code"
    assert card.remote_agents[0].agent_id == "reviewer"
    assert card.remote_agents[0].url == "https://r"


def test_undeclared_field_fails_with_full_key_path() -> None:
    """T93：不支持的覆盖项（agent-threads）或拼错字段 → 启动失败、定位配置路径。"""
    with pytest.raises(ConfigError) as exc:
        _load({"a2a": {"agents": {"a": {"agent-threads": 8}}}})
    message = str(exc.value)
    assert "a2a.agents.a.agent-threads" in message
    with pytest.raises(ConfigError) as exc:
        _load({"a2a": {"agents": {"a": {"agent_nam": "x"}}}})
    assert "a2a.agents.a.agent_nam" in str(exc.value)


def test_unknown_key_inside_nested_skill_entry_also_fails() -> None:
    """严格性穿过映射值进入嵌套数据类与列表元素（DFX-003b §4.3.1「含嵌套……内部」）。"""
    with pytest.raises(ConfigError) as exc:
        _load({"a2a": {"agents": {"a": {"skills": [{"name": "s", "descripton": "x"}]}}}})
    assert "agents.a.skills[0].descripton" in str(exc.value)


def test_legacy_sections_still_warn_only() -> None:
    """T99：旧段（非严格段）未知键仍只告警、不失败。"""
    with tempfile.TemporaryDirectory() as directory:
        path = os.path.join(directory, "runtime.json")
        document = {"lifecycle": {"shutdown-timeout-s": 30, "not-a-real-key": True}}
        with open(path, "w", encoding="utf-8") as handle:
            json.dump(document, handle)
        config = ConfigLoader().load(
            RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=path)]
        )
    assert config.lifecycle.shutdown_timeout_s == 30.0


def test_agent_name_explicit_blank_rejected() -> None:
    """T94：agent-name 显式空白非法；整项不写则是缺省（`None`，装配期取注册 ID）。"""
    with pytest.raises(ConfigError, match="agent-name"):
        _load({"a2a": {"agents": {"a": {"agent-name": "   "}}}})
    config = _load({"a2a": {"agents": {"a": {"agent-description": "x"}}}})
    assert config.a2a.agents["a"].agent_name is None


def test_modality_lists_reject_empty_and_blank_items() -> None:
    """T95：模态列表整体替换——空列表或含空白项非法。"""
    with pytest.raises(ConfigError, match="default-input-modes"):
        _load({"a2a": {"agents": {"a": {"default-input-modes": []}}}})
    with pytest.raises(ConfigError, match="default-output-modes"):
        _load({"a2a": {"agents": {"a": {"default-output-modes": ["text/plain", "  "]}}}})
    config = _load({"a2a": {"agents": {"a": {"default-output-modes": ["application/json"]}}}})
    assert config.a2a.agents["a"].default_output_modes == ("application/json",)


def test_local_remote_agents_duplicate_names_rejected() -> None:
    """T100：局部远端目录重名拒收（静默覆盖比拒绝启动难查得多）。"""
    with pytest.raises(ConfigError, match="reviewer"):
        _load(
            {
                "a2a": {
                    "agents": {
                        "a": {
                            "remote-agents": [
                                {"agent-id": "reviewer", "url": "https://r1"},
                                {"agent-id": "reviewer", "url": "https://r2"},
                            ]
                        }
                    }
                }
            }
        )


def test_env_hyphen_key_merges_with_file_key(monkeypatch: Any) -> None:
    """T98：环境变量键段保留连字符，与文件同名键合并（蛇形拼法另立条目）。"""
    config = _load(
        {"a2a": {"agents": {"code-assistant": {"agent-name": "文件里的名字"}}}},
        monkey=monkeypatch,
        env={"OPENJIUWEN__SERVICE__A2A__AGENTS__code-assistant__AGENT_NAME": "环境里的名字"},
    )
    card = config.a2a.agents["code-assistant"]
    assert card.agent_name == "环境里的名字"  # 环境变量覆盖文件
    assert len(config.a2a.agents) == 1  # 连字符键与文件键合并成一条目

    underscore = _load(
        {"a2a": {"agents": {"code-assistant": {}}}},
        monkey=monkeypatch,
        env={"OPENJIUWEN__SERVICE__A2A__AGENTS__code_assistant__AGENT_NAME": "x"},
    )
    assert set(underscore.a2a.agents) == {"code-assistant", "code_assistant"}
    # 下划线条目自身的严格段同样生效（未知键失败，不因「像拼错」而放过）。
    with pytest.raises(ConfigError):
        _load(
            {},
            monkey=monkeypatch,
            env={"OPENJIUWEN__SERVICE__A2A__AGENTS__code_assistant__AGENT_NAM": "x"},
        )


def test_streaming_and_push_only_accept_tristate() -> None:
    """streaming／push-notifications 是可空布尔：写了才谈得上「只能关」。"""
    config = _load(
        {
            "a2a": {
                "agents": {
                    "a": {"streaming": False, "push-notifications": True},
                    "b": {},
                }
            }
        }
    )
    assert config.a2a.agents["a"].streaming is False
    assert config.a2a.agents["a"].push_notifications is True
    assert config.a2a.agents["b"].streaming is None
    assert config.a2a.agents["b"].push_notifications is None


def test_agents_section_defaults_to_empty() -> None:
    """未声明 agents 段：空映射，单实例装配不读它（T97 的配置侧）。"""
    config = _load({})
    assert config.a2a.agents == {}
