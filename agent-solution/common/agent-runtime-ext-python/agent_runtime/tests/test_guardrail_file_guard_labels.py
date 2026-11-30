# coding: utf-8

"""`file-guard` 的映射键是标签，不是路径（Feat-DFX-003b §4.3 / T25c）。

**期望值只从详设取**（§12.2 的 T25c 行）：「以路径作映射键（键本身是路径，条目缺 `path`）→
启动失败：有标签的条目缺 `path`，不会出现守着一个被改名路径的静默错绑」。

**为什么这条要紧**：作者面把 `file-guard` 写成映射，键是**标签**（给人读、给分层覆盖按条
替换用），路径放在条目的 `path` 字段里。设计明确不给「键即路径」的简写形式，理由写在
§4.3.4 的映射表行里：路径作键时 `path` 字段为空，条目守着一个谁也不认识的路径，规则
永不命中——拒绝失效或护栏形同虚设，而启动一切正常。所以「键是路径」必须启动即失败，
而不是被当成标签收下。

**这组判据必须能红**：让条目缺 `path` 时补默认值（例如把键当路径回落），前两条转红。
"""
from __future__ import annotations

import os
from pathlib import Path

import pytest

from agent_runtime.bootstrap.config.loader import (
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """加载器始终读环境变量：清掉同名前缀，判据只认本条写下的文件来源。"""
    for name in list(os.environ):
        if name.startswith(("OPENJIUWEN__", "RUNTIME__")):
            monkeypatch.delenv(name)


def _load(tmp_path: Path, body: str) -> RuntimeConfig:
    path = tmp_path / "runtime.yaml"
    path.write_text(body, encoding="utf-8")
    return ConfigLoader().load(RuntimeConfig, sources=(ConfigSource(SourceKind.FILE, str(path)),))


def _config(file_guard_yaml: str) -> str:
    return (
        "openjiuwen:\n"
        "  service:\n"
        "    guardrail:\n"
        "      enabled: true\n"
        "      workspace-root: /tmp/ws\n"
        "      file-guard:\n" + file_guard_yaml
    )


def test_a_path_used_as_the_mapping_key_fails_to_start(tmp_path: Path) -> None:
    """键写成路径、条目又没给 `path` → 启动失败（T25c 本体）。"""
    text = _config(
        '        "/tmp/ws/a.txt":\n'
        "          read: allow\n"
    )

    with pytest.raises(Exception) as caught:  # noqa: PT011 - 断言消息，不在类型上做文章
        _load(tmp_path, text)

    message = str(caught.value)
    assert "缺 path" in message, f"没有报「条目缺 path」：{message}"
    assert "file_guard" in message, f"错误不含完整键路径：{message}"
    assert "/tmp/ws/a.txt" in message, f"错误没点名是哪一条（标签就是那个键）：{message}"


def test_a_label_key_without_path_fails_to_start(tmp_path: Path) -> None:
    """对照：标签键缺 `path` 同样失败——失败的理由是「缺 path」，不是「键看起来像路径」。

    这条与上一条一起钉住失败原因：如果实现改成「键像路径就回落到路径」，上一条会绿、
    这一条会红，说明判据抓的确实是 `path` 必填，而不是键的形状。
    """
    text = _config(
        "        shadow-file:\n"
        "          read: deny\n"
    )

    with pytest.raises(Exception) as caught:  # noqa: PT011
        _load(tmp_path, text)

    assert "缺 path" in str(caught.value), f"标签键缺 path 没被拒：{caught.value}"


def test_a_label_key_with_path_loads(tmp_path: Path) -> None:
    """正路：标签作键 + 条目给 `path` → 正常加载，条目带的是 `path` 字段。

    这是「不会出现守着一个被改名路径的静默错绑」的正面表述：路径只从 `path` 来。
    """
    text = _config(
        "        shadow-file:\n"
        "          path: /etc/shadow\n"
        "          read: deny\n"
        "          write: deny\n"
    )

    config = _load(tmp_path, text)

    assert config.guardrail is not None, "护栏段没绑上"
    entry = config.guardrail.file_guard["shadow-file"]
    assert entry.path == "/etc/shadow", f"路径没来自 `path` 字段：{entry.path}"
