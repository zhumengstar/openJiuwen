# coding: utf-8
"""装饰占位不出站：Java 字面替换后 URI.create 拒绝，不可由 httpx 隐式编码后请求成功。"""
from __future__ import annotations

import pytest

from agent_runtime.adapters.outbound.versatile import VersatileConfig

pytestmark = pytest.mark.anyio


@pytest.fixture
def anyio_backend():
    return "asyncio"


def test_static_template_ignores_illegal_chars_in_agent_id():
    """模板不含 {agent_id} 时，agent_id 带非法字符不应拒绝。"""
    cfg = VersatileConfig(url_template="https://r/static/{conversation_id}")
    url = cfg.build_url(conversation_id="c42", agent_id="has space")
    assert url == "https://r/static/c42"


@pytest.mark.parametrize("agent_id", [
    "a%zz",
    "a\u0085b",
    "a b",
    "a\u2028b",
    "a[0]",
    "a]b",
])
def test_java_uri_rejected_chars_do_not_build_url(agent_id):
    """Java URI.create 拒绝的字符在 build_url 阶段即拒收：无效百分号编码、C1 控制字符、Unicode 空格。"""
    cfg = VersatileConfig(url_template="https://r/{agent_id}/{conversation_id}")
    with pytest.raises(ValueError, match="Java URI.create"):
        cfg.build_url(conversation_id="c42", agent_id=agent_id)
