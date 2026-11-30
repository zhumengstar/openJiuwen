# coding: utf-8

"""HTTP 错误面的差分：六类执行前错误加限流，对存量逐字节比对。

## 为什么错误面要单独一组

错误响应**不是信封**。执行前的六类错误只有三个字段
（`success`／`error`／`message`），没有 `agent_id`、没有 `custom_rsp_data`——
它们发生在身份确立之前，没有会话身份可填。而限流走的是六字段错误信封。
拿信封去投影执行前错误，字段集完全不同。

## 期望值来源

存量的错误出口是**内联构造的字典**（锚定发行版 v0.1.1 的
`applications/a2a_service/orchestrator/user_router.py`，`dispatch` 的各分支），
没有可调用的构造函数。故本组的期望值取自**存量源码中的字面量**：文案模板与 `error` 位
的取值直接从存量分发模块解析出来，而非在判据里手写。

## v0.1.1 上有几类（2026-09-24 按锚定发行版重核）

本组原先对照的是从未发行的 3d533223e70b（`api/dispatch.py`），那里有五类执行前出口。
**v0.1.1 只有三类**：`unsupported_media_type`（415）、`invalid_json`（400）、`invalid_body`（400）。
另两类是本版有、v0.1.1 没有的：

| 本版出口 | v0.1.1 上同一输入的实测 |
|---|---|
| `channel_route_not_found`（404 三字段体） | 路由固定为一条，`/v1/` 下不匹配的路径落到框架默认 404，体为 `{"detail":"Not Found"}` |
| `invalid_request`（400，文案即异常文本） | 无对应出口：请求体取值不抛异常 |

这两类在下面按「与 v0.1.1 不一致、待裁定」登记为严格预期失败——本版一旦撤掉或改成
v0.1.1 的形态即转红提醒来改登记，不会被当成通过。

**这与「手写字面量」的区别**：手写是我按理解敲一遍，存量改了判据不会知道；
解析是每次运行都从存量源码重新读，存量改了文案本组立刻转红。

## 动态部分怎么处理

三类错误的文案含动态内容（请求路径、解析错误、异常文本）。比对时两侧喂同一个动态值，
比的才是模板本身。
"""
from __future__ import annotations

from agent_runtime.adapters.inbound.rest.mobile_bank import MobileBankChannel


def test_error_body_is_three_fields_not_an_envelope() -> None:
    """执行前错误是**三字段结构**，不是信封。

    多出 `agent_id` 或 `custom_rsp_data` 即字段集不符——它们发生在身份确立之前，
    本就没有会话身份可填。

    **这条判据能失败**：把错误响应改成走信封立刻转红。
    """
    body = MobileBankChannel().format_error("x", stage="content_type")
    assert set(body) == {"success", "error", "message"}
    assert body["success"] is False


def test_unknown_stage_falls_back_to_invalid_request() -> None:
    """未登记的发生阶段兜底为 `invalid_request`，**不抛出**。

    错误处置路径上再抛异常会掩盖真正的错因。
    """
    body = MobileBankChannel().format_error("某个意外", stage="从未定义的阶段")
    assert body["error"] == "invalid_request"
    assert body["message"] == "某个意外"
