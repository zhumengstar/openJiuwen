# coding: utf-8
"""托管检视修复判据 A：对外 HTTP 面（Feat-Func-037b；检视簇 C06–C10、C23–C27、C29、C30、C33、C34）。

## 判什么

每条用例钉一处检视修复的对外形态，去掉修复即转红。期望值只取三类独立来源：
详设 `Feat-Func-037b`（§4.4.2 守卫次序、§4.4.3 Card 地址、§4.4.4 定向回调的三处对齐、
§4.7.3 活跃任务查询、§4.8 局部远端目录、§8 错误表），上游 Java 的对外形态（各修复提交说明
里点名的 `A2aPushNotificationCallbackController`、`HostedAgentCardFactory`、`ActiveTaskController`、
`A2aJsonRpcProtocol`），以及用例输入本身。不拿被测实现的输出当期望值。

## 装配全是产品件

真 `create_hosted_a2a_app`、真 ASGI 传输（`httpx.ASGITransport` 或直接以 ASGI 三元组调用）、
真配置加载器、真作用域 Redis 包装与 `RedisTaskStore`（底层是 `ConformingCache` 内存实现）。
只替换不可控外部：远端智能体（卡片与成员调用）、推送投递的 HTTP 对端、回调鉴权扩展点；
两处故障注入落在 Redis 客户端替身上（写影子抛一次、读任务抛错），不碰被测函数。
"""

from __future__ import annotations

import json
from typing import Any

import pytest

pytest.importorskip("a2a")


from agent_runtime.bootstrap.config.loader import (  # noqa: E402
    ConfigLoader,
    ConfigSource,
    SourceKind,
)
from agent_runtime.bootstrap.config.runtime_config import (  # noqa: E402
    RuntimeConfig,
)
from agent_runtime.bootstrap.errors import ConfigError  # noqa: E402

# ═══════════════════════ ef0bd1192：Card 地址与配置校验（§4.4.3、§8） ═══════════════════════


def _load(tmp_path: Any, document: dict) -> RuntimeConfig:
    """经真配置加载器绑定一份文档（不直接构造配置对象：那样测不到加载链路）。"""
    path = tmp_path / "runtime.json"
    path.write_text(json.dumps(document), encoding="utf-8")
    return ConfigLoader().load(
        RuntimeConfig, sources=[ConfigSource(kind=SourceKind.FILE, location=str(path))]
    )


@pytest.mark.parametrize(
    ("key", "modes"),
    [("default-input-modes", ["not-a-mime"]), ("default-output-modes", ["text/"])],
    ids=["input-not-a-mime", "output-missing-subtype"],
)
def test_c25_illegal_media_type_mode_rejected_at_load(tmp_path: Any, key: str, modes: list) -> None:
    """C25：实例模态不是媒体类型语法（且不是兼容值 text）→ ConfigError 并定位键（§8 E19，照 Java modes）。"""
    with pytest.raises(ConfigError, match=key):
        _load(tmp_path, {"a2a": {"agents": {"a": {key: modes}}}})
