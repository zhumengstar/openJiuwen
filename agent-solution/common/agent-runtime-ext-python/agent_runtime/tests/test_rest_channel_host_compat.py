# coding: utf-8

"""按接入指南写的宿主通道在 multipart 接入之后照常装配、照常受理（FEAT-022 通道端口，FEAT-036 R-RT-4）。

## 缺陷

multipart 接入的初版给通道端口的解析方法加了 `files`、`form_fields` 两个关键字形参。装配期的
契约核对按端口的调用形态核对注入的通道，于是照接入指南 `doc/guides/custom-rest-integration.md`
写的 `MyChannel` 在装配时即被拒（`ContractViolation … unexpected keyword argument 'files'`），
只补了 `files` 的通道同样被拒，报 `form_fields`。宿主一行没改、升级即起不来。

## 期望值来源（不由被测代码推出）

- 端口签名：目标分支 `common` 上 multipart 接入之前的端口（提交 fe471e9b9）的解析方法签名，
  下面逐字写成字面量。
- 旧签名的通道在 multipart 请求上拿到什么：照上游 Java `CustomRestAutoConfiguration` 的
  `CustomRestHandler.handle`——multipart 请求的 `Context.body` 是普通表单字段，每个取值经
  `parseJsonOrPlainText`（能按 JSON 解析的取解析结果，否则原文）；文件在 `Context.files`
  （字段名、文件名、内容类型、原始字节），不进 `body`。名为 `query` 的主输入归一进 `input.query`
  取自详设 §4.9。下面的期望字面量按这两条手算。
- 不读文件的通道，执行上下文里没有片段：上游适配件的方法只收 `Context`，不读 `files()` 的
  适配件不会把文件转成片段。

## 出口

经真 HTTP 打进 `create_rest_app` 装出来的应用：响应体是宿主通道投影出的信封；
处理器收到的执行上下文是交给智能体的输入。
"""
from __future__ import annotations

import importlib.util
import inspect
import re
from pathlib import Path

from agent_runtime.adapters.inbound.rest.channel import (
    RestChannel,
)
from agent_runtime.bootstrap.rest_app import create_rest_app
from agent_runtime.ports.contract import satisfies
from agent_runtime.tests.doubles import ConformingHandler

_GUIDE = Path(__file__).resolve().parents[2] / "doc" / "guides" / "custom-rest-integration.md"

#: multipart 接入之前端口的解析方法签名（目标分支 `common`，提交 fe471e9b9），逐字抄写。
_PRE_MULTIPART_SIGNATURE = "(self, body, *, path_params, headers=None, params=None)"


def _guide_channel_class(tmp_path: Path) -> type:
    """把接入指南里 `MyChannel` 那段示例代码**原样**落成一个模块再导入。

    **读文档而不是抄一份进测试**：示例一改，本组判据跟着判新写法；
    抄进测试的副本会与文档分叉，判的就不再是宿主照着写的那一份。
    """
    blocks = re.findall(r"```python\n(.*?)```", _GUIDE.read_text(encoding="utf-8"), re.S)
    source = next(block for block in blocks if "class MyChannel" in block)
    module_path = tmp_path / "guide_channel.py"
    module_path.write_text(source, encoding="utf-8")
    spec = importlib.util.spec_from_file_location("guide_channel", module_path)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module.MyChannel


def test_the_channel_written_per_the_guide_assembles(tmp_path):
    """接入指南里的 `MyChannel` 原样拿来，**装配照常通过**，解析方法仍是接入 multipart 之前的签名。

    怎样才会失败：端口的解析方法再加形参（哪怕带默认值），装配期按端口的调用形态核对，
    本条在装配处抛契约违例、转红；指南把示例签名改成带 multipart 形参，签名那一行转红。
    """
    guide_channel = _guide_channel_class(tmp_path)
    assert str(inspect.signature(guide_channel.parse_request)) == _PRE_MULTIPART_SIGNATURE
    assert satisfies(guide_channel(), RestChannel)
    create_rest_app(ConformingHandler(), channel=guide_channel())
