# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""落到 wire 上的值的规范化（两条入站适配器共用）。

## 它解决什么

同一份处理器输出若不归一，三条路径遇到 `datetime` 各有命运：

- A2A（`chunk_mapper._data_part` → protobuf `Struct.update`）：抛 `ValueError`，
  **整个 Task 失败**，已入队的内容帧一并作废
- 自定义 REST（`json.dumps(..., default=str)`）：空格分隔，**不是 ISO-8601 的 `T` 分隔**
- 存量（`json.dumps(..., ensure_ascii=False)`，无兜底）：`TypeError`

这类值真实会出现：agent-core 输出可能在透传的 data 里带 datetime 等非 JSON 原生类型。

## 两条原则各要求了什么

- **生态融入**要求对外 wire 走语言中立的 A2A 形态。Python 的 `str()` 不是：
  `datetime` 渲染成空格分隔、任意对象渲染成 `<pkg.Cls object at 0x7f…>`（含内存地址）。
  Java 或 JS 客户端按时间戳解析那个字段会失败。
- **两条入口的执行与对外语义须归一**（`CL-637f381ea25c`）。一侧硬失败、另一侧兜底，
  是同一份输出在两条入口上的两种结果。

## 规则

1. `dict` / `list` / `tuple` 递归规范化；`tuple` 落为列表（JSON 无元组）
2. `str` / `bool` / `int` / `float` / `None` 原样返回，不做数值转换；类型元组的排列不改变 `True`
3. `datetime` / `date` / `time` → `isoformat()`。**这不是自造形态，是 ISO-8601**，
   与上游 Java 侧的时间序列化同一标准，Java 与 JS 都能直接解析
4. `Decimal` → `float`；`UUID`、`Path` → 字符串；`Enum` 递归规范化其 `value`，不保证为字符串
5. 其余 → `str()`，**并记一条告警**

## 非数与正负无穷：只在自定义 REST 的两个出口写成字符串

`rest_json_safe`（SSE 帧）在上面五条之外、`special_floats_as_text`（同步响应，不做其余
规范化）只把 `float` 的非数与正负无穷写成字符串 `"NaN"`、`"Infinity"`、`"-Infinity"`。
它们不是 JSON 数值：同步响应序列化时拒写（500），SSE 帧里写出不合法的字面量。上游自定义
REST 以 Spring 的 Jackson `ObjectMapper` 写这两个出口（`CustomRestAutoConfiguration.handle`、
`CustomRestSseTransport`），Jackson 缺省 `WRITE_NAN_AS_STRINGS`，写出的即这三个字符串。

**标准协议入口不这样做**：上游 A2A 以协议库 `JsonUtil`（Gson，未开
`serializeSpecialFloatingPointValues`）序列化，同一输入抛 `IllegalArgumentException`；
本侧 protobuf 的 JSON 映射对结构值里的非数同样拒写。两侧在这一入口上都是失败，
`json_safe` 保持原样。

## 第 5 条为什么记告警

上游对应位置用 `GSON.toJson(data)` 把任意对象反射成 JSON 对象
（`openJiuwen/agent-runtime-java/service/agent-service-app/src/main/java/
com/openjiuwen/service/app/controller/a2a/ChunkMapper.java` 的 `toPart`）。Python 侧没有对等物——
按 `__dict__` 反射会把对象的内部字段整个泄漏到 wire 上，那是比形态不中立更糟的事。

故此处退到 `str()`，但**不静默**：落到这一支意味着有一类值正在以 Python 的形态出现在
对外报文里，那是需要被看见并逐类补进上面规则表的事实，不是可以一直兜下去的常态。
沿革见台账 NAR-0208。
"""
from __future__ import annotations

import datetime
import decimal
import enum
import logging
import math
import pathlib
import uuid
from collections.abc import Mapping
from typing import Any

_logger = logging.getLogger(__name__)

#: 原样落地的 JSON 原生标量；这里只判断成员类型，不因 bool 也是 int 的子类而转换它。
_PASSTHROUGH = (str, bool, int, float)


def json_safe(value: Any) -> Any:
    """把任意值规范化为 JSON 原生结构，形态语言中立。

    对已经是原生结构的输入是恒等变换——正常路径上递归遍历并分配新容器（不改变值，但非原对象），
    也就不存在「为了兜底把好数据改坏」的风险。

    **递归遍历，与上游同形**（DP-5）：不带人为层数上限。超出解释器承载时在入口转成
    `WireNormalizationError`（`ValueError` 子类），请求显式失败，不吞、不静默。
    """
    try:
        return _json_safe_recursive(value)
    except RecursionError as _too_deep:
        raise WireNormalizationError(
            "wire 规范化无法完成：载荷带环或超出可处理深度"
        ) from _too_deep


def response_metadata_json_safe(value: Any) -> Any:
    """响应元数据的 wire 规范化：**嵌套映射也按映射导出**（与通用载荷的区别只有这一条）。

    响应元数据是按映射契约校验过的结构化附加结果（`validate_response_metadata`：
    入参必须映射、逐层展开）；`UserDict` 这类非 dict 的合法映射在元数据里应保持对象形态，
    退成 repr 字符串会丢嵌套结构（判据：
    `test_executor_exports_non_dict_mapping_as_mapping_not_string`）。
    通用业务载荷不走这里——那里必须与存量逐字节相同，存量把非 dict 映射当未知类型退到字符串。
    沿革见台账 NAR-0209。
    """
    try:
        return _json_safe_recursive(value, accept_mapping=True)
    except RecursionError as _too_deep:
        raise WireNormalizationError(
            "wire 规范化无法完成：载荷带环或超出可处理深度"
        ) from _too_deep


def _json_safe_recursive(value: Any, *, accept_mapping: bool = False) -> Any:
    if value is None or isinstance(value, _PASSTHROUGH):
        return value
    if isinstance(value, dict) or (accept_mapping and isinstance(value, Mapping)):
        # 键也要规范化：protobuf 的 Struct 只接受字符串键，非字符串键会在那里抛。
        # **通用载荷只认 `dict`，不认任意 `Mapping`**：存量把非 dict 的映射（如 `UserDict`）
        # 按未知类型退到字符串，放宽识别会改变 §1.2「未配置提供者时，对外线上形态与改前逐字节
        # 相同」承诺。元数据走 `response_metadata_json_safe`（`accept_mapping=True`），见该函数
        # 说明。沿革见台账 NAR-0210。
        return {
            _safe_key(key): _json_safe_recursive(item, accept_mapping=accept_mapping)
            for key, item in value.items()
        }
    if isinstance(value, (list, tuple)):
        return [_json_safe_recursive(item, accept_mapping=accept_mapping) for item in value]
    if isinstance(value, (datetime.datetime, datetime.date, datetime.time)):
        return value.isoformat()
    if isinstance(value, decimal.Decimal):
        return float(value)
    if isinstance(value, enum.Enum):
        return _json_safe_recursive(value.value, accept_mapping=accept_mapping)
    if isinstance(value, (uuid.UUID, pathlib.PurePath)):
        return str(value)
    if isinstance(value, (bytes, bytearray)):
        # 二进制不进 wire 的文本面。解码不了就退到长度描述——**不吐乱码**。
        try:
            return value.decode("utf-8")
        except UnicodeDecodeError:
            _logger.warning("非文本二进制值落到 wire 规范化：%d 字节，以长度描述替代", len(value))
            return f"<{len(value)} bytes>"
    _logger.warning(
        "wire 规范化遇到未登记的类型 %s，退到字符串形式。"
        "该类型正在以 Python 的形态出现在对外报文里，应补进 `wire_values` 的规则表。",
        type(value).__name__,
    )
    return str(value)


def rest_json_safe(value: Any) -> Any:
    """REST 通道的 wire 规范化（唯一复合入口）：全量规范化 + 非数写字符串。

    组合顺序固定：先 `json_safe`（类型与键归一），再 `special_floats_as_text`（Jackson 分歧）。
    """
    return special_floats_as_text(json_safe(value))


def special_floats_as_text(value: Any) -> Any:
    """只把非数与正负无穷写成字符串，其余原样（逐层下钻映射、列表与元组）。

    自定义 REST 同步响应用它：宿主通道的同步信封照旧原样交给 JSON 响应，只补上 Jackson
    与 Python 分歧的这一处。

    **元组同样下钻、写成列表**：JSON 响应本就把元组写成数组，只是不下钻就漏掉其中的非数，
    整轮 500；上游 Jackson 对任意集合写数组，`WRITE_NAN_AS_STRINGS` 对其中元素同样生效。

    **递归遍历，与上游同形**（DP-5）；超出解释器承载时在入口显式失败（同 `json_safe`）。
    沿革见台账 NAR-0211。
    """
    try:
        return _special_floats_recursive(value)
    except RecursionError as _too_deep:
        raise WireNormalizationError(
            "wire 规范化无法完成：载荷带环或超出可处理深度"
        ) from _too_deep


def _special_floats_recursive(value: Any) -> Any:
    if isinstance(value, float) and not math.isfinite(value):
        if math.isnan(value):
            return "NaN"
        return "Infinity" if value > 0 else "-Infinity"
    if isinstance(value, dict):
        return {key: _special_floats_recursive(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [_special_floats_recursive(item) for item in value]
    return value


class WireNormalizationError(ValueError):
    """wire 规范化无法完成（带环或超出可处理深度）：请求显式失败，不吞。

    与规则违规分开一个类型：这里的问题出在**载荷形态**（宿主给了递归不可承载的对象），
    不是响应元数据的键/值规则。
    """


def _safe_key(key: Any) -> str:
    """字典键归一为字符串。

    非字符串键在 protobuf `Struct` 那里同样会抛，而 JSON 对象的键本就只能是字符串。
    """
    return key if isinstance(key, str) else str(key)
