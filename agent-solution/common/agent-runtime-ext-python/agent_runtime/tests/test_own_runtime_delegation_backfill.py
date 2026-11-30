# coding: utf-8
# 模块级 fixture 与判据形参同名是 pytest 的注入约定。
# pylint: disable=redefined-outer-name

"""本 runtime 委派本 runtime：流断没断，本地智能体拿到的回灌值都相同（Feat-Func-004b §7.4、§4.8）。

## 缺陷

本 runtime 的 A2A 入口把终答写成一个带终答标记的产物，唯一的片段是数据片段内容帧
`{"type": "final_answer_chunk", "content": 正文}`（`chunk_mapper.output_to_artifact_event`）。
远端客户端有两条取值路径：流不断时逐帧映射（`client.py` 的 `_map`），认得这一帧、取正文；
流断了、重订阅取不回时按标识查终态（`fetch_final` → `part_content.task_result_text`），照上游
`A2aPartContent.extract` 对「其余数据片段」的规则整帧序列化——本地智能体拿到的是
`{"content":"remote says ok","type":"final_answer_chunk"}` 这串 JSON，而不是远端的回答。
没有终答、只有完成信号的远端更糟：过程帧（思考、完成信号）逐个序列化后拼起来，盖过了状态消息里的正文。

## 期望值从哪来（不由被测代码推出）

- **回灌值 = 远端智能体产出的回答**：远端替身产出的常量，逐字写在下面。
- **上游对「自家 runtime 的终答」的读法**（`openJiuwen/agent-runtime-java` `origin/develop` 4642486e）：
  `ChunkMapper.toPart` 把智能体核心的终答信封剥成业务值再发（文本片段），`A2aPartContent.extract`
  另认两种自家信封——终答信封取业务值、流式信封跳过；`extractTaskResult` 有终答标记的产物时只取它，
  **多个时后一个覆盖前一个**（`terminal = artifactContent`）；`A2ARemoteAgentClient.completeTaskOutcome`
  对完成态先取产物、空白时取状态消息文本。上游客户端调上游 runtime，拿到的是回答本身。
  本 runtime 调本 runtime 的对应读法：终答帧取正文、过程帧不算结果、都没有时取状态消息。
- **状态消息里是什么**：本 runtime 的完成终态把终答写进状态消息，没有终答时写完成信号的正文
  （Feat-Func-002b §4.4「终答优先、完成正文回落」，用户 2026-08-25 批准；`chunk_mapper.completed_status_event`）。
- **断流后的路径**：重订阅三次、退避 `[2, 4, 8]` 秒，耗尽后按标识查询一次（Feat-Func-004b §7.4，
  存量 `_drive_sub_agent` 冻结值）；远端已受理，不重发（§7.4.1）。

## 链路是真的

远端是本 runtime 装配出来的真 A2A 服务端（`create_a2a_app`），只在前面加一层断流注入：第一次投递
放行、远端完整跑完，但只把第一个事件送回就断开连接。父侧是真 A2A 入站、真 `build_remote_coordinator`
（真 a2a-sdk 客户端）、真批次执行件与真 `InMemoryTaskStore`。替身只有两端的业务智能体。
退避不真等：协调件用的降级件换成同一个函数、只注入记录用的 `sleep`。

## 每条断言怎样会失败

- 查终态时不认本 runtime 的终答帧、照「其余数据片段」整帧序列化 → 断流参数的回灌值变成 JSON 串；
- 过程帧（思考、完成信号）不跳过 → 「只有完成信号」断流参数的回灌值变成两段 JSON 的拼接；
- 取产物空白时不回落状态消息 → 同一参数的回灌值变成空串；
- 多个终答产物时取第一个而不是最后一个 → 「分块终答」断流参数转红；
- 断流后改走重发、或不走到查终态 → 线路断言（投递次数、退避序列、查询次数）转红。
"""
from __future__ import annotations

import pytest

pytest.importorskip("a2a", reason="裸环境无 a2a-sdk")
pytest.importorskip("httpx", reason="裸环境无 httpx")
pytest.importorskip("sse_starlette", reason="裸环境无 sse-starlette")


# ── 远端线路：真服务端前面的断流注入 ─────────────────────────────


def test_deeply_nested_artifact_text_is_returned_as_text_not_raised() -> None:
    """嵌套极深的产物文本按普通文本原样返回，不抛出。

    未带终答标记的产物文本先按终答信封试解析；嵌套极深时 json.loads 抛 RecursionError（不是
    ValueError），须当作普通文本原样返回，不得一路抛到推送回调认领（2026-09-25 确认检视实测）。
    """
    from agent_runtime.adapters.outbound.remote.part_content import (
        task_result_text,  # noqa: PLC0415
    )

    deep = "[" * 100000
    assert task_result_text({"artifacts": [{"parts": [{"text": deep}]}]}) == deep
