"""Card 地址的路径取值与「配置不激活托管」（§4.1.3／§4.2.2；用例 T96、T97）。

两条事实：

- **T96**：`json-rpc-path` 取 `/a2a` 与 `/a2a/` 得到同一地址，路径段里不会出现
  `//`；不认的取值在构造期被拒（`/x` 那一支已在 `test_hosted_card.py` 钉过，
  此处补的是两个合法取值下的实际取值）。
- **T97**：配置里写了合法的 `a2a.agents` 不激活托管——激活的是入口函数。
  单实例应用照旧：根 Card 用旧算法组装，实例清单与实例 Card 路径不存在。
"""

from __future__ import annotations

import pytest

from agent_runtime.adapters.inbound.a2a.hosted_card import HostedCardFactory
from agent_runtime.bootstrap.config.hosted_card_settings import hosted_card_settings
from agent_runtime.bootstrap.config.runtime_config import (
    A2AAccessConfig,
    A2AConfig,
    AgentCardCapabilitiesConfig,
    RuntimeConfig,
)
from agent_runtime.ports.hosting import HostedAgentDefinitions, HostedAgentEntry
from agent_runtime.tests.doubles import ConformingHandler

_PUBLIC = "https://h.example"


def _hosted_config(json_rpc_path: str) -> RuntimeConfig:
    return RuntimeConfig(
        a2a_access=A2AAccessConfig(
            public_url=_PUBLIC,
            json_rpc_path=json_rpc_path,
            version="1.0.0",
            capabilities=AgentCardCapabilitiesConfig(streaming=True),
            default_input_modes=("text",),
            default_output_modes=("text",),
        ),
        a2a=A2AConfig(),
    )


def _hosted_factory(json_rpc_path: str) -> HostedCardFactory:
    handler = ConformingHandler()
    handler.agent_id = "a"
    definitions = HostedAgentDefinitions(
        entries=(HostedAgentEntry("a", handler),), default_agent_id="a"
    )
    return HostedCardFactory(
        definitions, hosted_card_settings(_hosted_config(json_rpc_path)), lambda _agent: False
    )


def _default_entry_url(json_rpc_path: str) -> str:
    card = _hosted_factory(json_rpc_path).card(
        "a", "https://request.example", is_default_entry=True
    )
    return card.supported_interfaces[0].url


# —— T96：两种合法 json-rpc-path 取值得到同一地址 ——


def test_t96_trailing_slash_normalizes_to_one_path_segment() -> None:
    assert _default_entry_url("/a2a") == "https://h.example/a2a/"
    assert _default_entry_url("/a2a/") == "https://h.example/a2a/"
    assert "//" not in _default_entry_url("/a2a/").replace("https://", "")


def test_t96_only_the_two_legal_values_construct() -> None:
    """合法取值只有 `/a2a` 与 `/a2a/`；其余（含根、含别的路径）在构造期即被拒。"""
    for rejected in ("/", "", "/x", "/a2a/v1"):
        with pytest.raises(ValueError, match="must be /a2a"):
            _hosted_factory(rejected)
