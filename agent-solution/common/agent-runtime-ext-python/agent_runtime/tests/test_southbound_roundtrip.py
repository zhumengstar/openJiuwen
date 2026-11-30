# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long,redefined-outer-name


"""南向出站的真实往返判据（对外兼容）。

## 这组判据防的是什么

本仓对南向出站此前只有两种手段，**它们有同一个盲区**：

1. 进程内判据 + 变异验证——帧由我们自己的替身产出
2. 差分比对——两侧都用确定性替身

**替身产什么帧，是写替身的人决定的**。写替身时照的是被测代码自己认识的那些键与事件名，
于是「远端会发一个我们没认识的形态」这件事，那套输入永远打不出来。

**实测代价三条，全是同一个盲区的产物**：

| 形态 | 修前行为 | 谁抓到的 |
|---|---|---|
| `{"event":"error","data":{"message":…}}` | 只认 `exception`，该帧当普通帧走完、文本又取不到 → 静默丢弃 | 外部测试打真远端 |
| `{"type":"finish"/"runCompleted"/"dialogId"}` | 三类都不认识，当普通帧投给客户端；前两类还不算结束信号 | 补读存量判据 |
| `{"type":"text","data":{"content":…}}` | 载荷键 `content` 不被取，文本恒空 → **内容帧静默丢弃** | **本装置**（`deploy/southbound_probe.py`） |

第三条是三种旧手段都没抓到的——它证明这一层不可省。

## 帧集与期望值的来源

**全部取自存量测试里的真实样例与断言**，不是本文件构造的：

- `.legacy-oracle/applications/versatile_adapter/tests/test_runner_stream.py:224-228`
  五行样例，`:238` 断言「5 帧输入 → **2 帧透传**（rawData + text）」
- 同目录 `test_versatile_proxy.py:230`、`:243` 两个错误事件名，载荷键都是 `message`
- 同目录 `test_versatile_proxy.py:390-395` 三类控制帧全吞、前两类标记完成

## 每条判据怎样会失败

- 内容帧的载荷键不再被取 → 第一条读到透传帧数不足
- 控制帧重新出帧 → 第一条读到多余的帧
- 解析路径被破坏 → 第四条读到结构化帧落进原始行兜底

**帧集覆盖存量出现过的每一种形态**那一条在 `test_southbound_frames_vs_legacy.py`——它要读存量
v0.1.1 的测试源码，存量不可得时整份跳过；本文件其余各条不读存量，任何环境都判
（2026-09-24 拆开，此前同在一份，存量不可得时整份一起跳过）。

**本组不锚「两个错误事件名各自都被识别」**：往返里 `exception` 帧在 `error` 帧之前，
第一个抛出后流即结束——只认 `exception` 时本组仍全绿（变异验证实测）。
那一条由 `agent_runtime/tests/test_versatile_error_event_names.py` 的参数化判据锚住，
它逐个事件名单独驱动。**分工写在这里，免得后人以为本组覆盖了它。**
"""
from __future__ import annotations

import asyncio
import re

import pytest

from agent_runtime.adapters.outbound.versatile.stream_adapter import VersatileRemoteError
from deploy.southbound_probe import REAL_FRAMES, drive_once


def test_the_frame_set_carries_its_provenance() -> None:
    """帧集里每一条都带出处。

    **这一条不是形式检查**：帧集若由本装置的作者凭理解构造，它就退回成了
    另一个「我以为的世界」，只是换了个进程边界——而那正是这套装置要消除的东西。

    **这条判据能失败**：新增一条不带出处的帧立刻转红。

    出处要指到**具体位置**，不能只给文件名。两种形态都算：
    `x.py:226`（旧的行号锚定）与 `x.py 的 some_test`（符号名锚定）。

    首版只认 `".py:"` 这个字面。那是拿**形式**代理**语义**：
    2026-08-24 把代码行号锚点迁成符号名后，出处全部变成 `x.py 的 sym`，
    这条判据整批转红——而每一条出处都还在、还是真的。
    代理指标会在被代理的那个东西改变形态时失效，且失效方向是**误报**。
    """
    assert REAL_FRAMES, "帧集为空"
    located = re.compile(r"\.py(?::\d+| 的 \S)")
    for payload, origin in REAL_FRAMES:
        assert payload.strip().startswith("{"), f"帧不是 JSON 对象：{payload}"
        assert located.search(origin), f"帧的出处没指到具体位置：{payload} ← {origin!r}"


def test_a_real_roundtrip_yields_exactly_the_content_frames() -> None:
    """经**真 HTTP + 真 SSE** 往返一次，本仓只看到那两个内容帧。

    存量断言逐字：「5 帧输入 → **2 帧透传**（rawData + text）」
    （`test_runner_stream.py:238`）。三类控制帧被吞、结果节点帧不产内容块。

    **这条判据能失败**：内容帧的载荷键不再被取（透传数变少）、
    或控制帧重新出帧（透传数变多），都转红。
    """
    seen = asyncio.run(drive_once())

    chunks = [item for item in seen if not isinstance(item, Exception)]
    contents = [chunk.content for chunk in chunks]

    assert contents == ["x", "hello", "thinking...", "分析", "工作流答案"], (
        f"透传的内容帧与预期不符：{contents}"
    )


def test_a_real_roundtrip_surfaces_the_remote_error() -> None:
    """错误帧经真实往返后以异常表达，且带着远端那句话。

    **失败由异常驱动**——只发一个错误块就继续消费会让失败静默丢失。

    **本条不区分是哪个事件名触发的**：往返里 `exception` 帧在前，第一个抛出后流即结束。
    「两个事件名各自都被识别」由 `test_versatile_error_event_names.py` 的参数化判据锚住。

    **这条判据能失败**：错误帧完全不以异常表达（被当普通帧走完）时转红。
    """
    seen = asyncio.run(drive_once())

    errors = [item for item in seen if isinstance(item, Exception)]
    assert errors, "错误帧没有以异常表达——它被当普通帧走完了"
    assert isinstance(errors[0], VersatileRemoteError)
    assert "err" in str(errors[0])


@pytest.mark.parametrize("payload", [p for p, _ in REAL_FRAMES])
def test_every_real_frame_is_understood(payload: str) -> None:
    """帧集里每一条都被**认识**——不落进「非 JSON 行」的兜底分支。

    落进兜底意味着本仓把一个结构化帧当成了原始文本行往外投，
    那是形态失配的另一种表现，且不会报错。

    **这条判据能失败**：解析路径被破坏时，帧会以原始行形态出现。
    """
    import json  # noqa: PLC0415

    from agent_runtime.adapters.outbound.versatile.config import (  # noqa: PLC0415
        VersatileConfig,
    )
    from agent_runtime.adapters.outbound.versatile.stream_adapter import (  # noqa: PLC0415
        VersatileFrameTranslator,
        VersatileStreamState,
    )

    translator = VersatileFrameTranslator(VersatileConfig(url_template="https://h/"))
    frame = json.loads(payload)

    try:
        chunk = translator.translate(frame, VersatileStreamState())
    except VersatileRemoteError:
        return  # 错误帧以异常表达，属被认识

    if chunk is not None:
        assert chunk.event_type != "versatile_raw", (
            f"结构化帧落进了原始行兜底：{payload}"
        )
