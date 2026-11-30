# coding: utf-8

"""自定义 REST 边缘入口的驱动端口 RestChannel（Feat-Func-022b §2.3）。

请求映射（入向）+ 响应/错误投影（出向）。结构化子类型（Protocol），与存量
Channel 同构。执行 / Task / 状态 / 错误 / 租户 / 可观测一律归一到标准入口，本端口
只管"外观"（URL / 字段 / 信封 / SSE 形态）。
"""
from __future__ import annotations

from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from types import MappingProxyType
from typing import Any, NamedTuple, Protocol, runtime_checkable

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.result import QueryChunk
from agent_runtime.domain.task.state_machine import TaskState


@runtime_checkable
class RestChannel(Protocol):
    name: str

    def parse_request(
        self, body: Any, *, path_params: Any, headers: Any = None, params: Any = None
    ) -> Any:
        """入向映射第一步：把原始 HTTP 请求解析为通道内部 parsed 结构。

        **签名与 multipart 接入之前逐字相同**，照上游 `CustomRestProtocolAdapter`：
        它的方法只收一个 `Context`，multipart 的文件是 `Context` 里的一个组成项，
        不是新增的方法形参。本版的对应物是 `body`：multipart 请求交来的 `body` 是
        `MultipartBody`（`dict` 的子类），文件挂在它的 `files` 上（`uploaded_files`
        对任何请求体都可安全调用），**按旧签名写的宿主通道因此照常装配、照常受理**。

        返回值须带 `query`、`stream`、`trace_id` 三个属性：入口直接从解析产物上读它们
        （流控探针前缀、流式与同步分流、链路标识），不经执行上下文。用 `ParsedRestRequest` 即满足。
        """
        ...

    def build_context(self, parsed: Any) -> ServeRequest:
        """入向映射第二步：parsed → 框架无关执行上下文（去协议化）。

        **每个解析成功的请求都会调到，先于写会话快照、流控探针与准入**：入口要对本轮消息
        携带的片段（`last_user_parts()`）跑片段限额，被拒的请求不落任何状态。故它须是纯映射。

        **执行上下文的 `stream` 由入口按解析产物的 `stream` 覆写**（照上游 `CustomRestA2ABridge.callContext`），
        宿主在这里传不传、传什么都不影响执行时的流式判定。
        """
        ...

    def format_event(
        self,
        result: QueryChunk,
        *,
        agent_id: str,
        conversation_id: str,
        elapsed: float,
    ) -> Any | None:
        """出向投影：结果 → 自定义 JSON / SSE data 信封；无需出帧时返回 None。"""
        ...

    def format_error(self, error: Any, *, stage: str) -> Any:
        """错误信封投影：覆盖执行前 4xx（此时无 QueryChunk）。"""
        ...

    def format_response(self, outcome: "SyncOutcome") -> Any:
        """同步（非流式）响应投影：一轮的结果与 Task 状态 → 对外 JSON 信封（Feat-Func-022b §4.7）。

        与上游 `CustomRestProtocolAdapter.fromA2ATask(Task, Context)` 同构：**必须实现**，
        返回空即投影失败（路由层回 500 与 `adapter_execution_failed` 错误信封）。
        """
        ...


@dataclass(frozen=True)
class SyncOutcome:
    """同步（非流式）一轮的结果，交通道投影为对外信封（Feat-Func-022b §4.7）。

    与上游 `CustomRestProtocolAdapter.fromA2ATask(Task, Context)` 同构：runtime 不决定
    同步信封长什么样，只把这一轮的结果与 Task 状态交给宿主的通道对象。

    - `answer`：按存量三来源规则归结的答案（终答块、`final_answer_end`、完成正文）；
      执行失败时**保留**失败前已归结的值（与存量同形）
    - `state`：本轮结算后的 Task 状态（领域枚举）：`COMPLETED`／`INPUT_REQUIRED`／`FAILED`；
      调用方主动取消为 `CANCELED`；关停等协作式取消为 `WORKING`（一个终态都不落，022b §7.2）。
      接了任务存储时取结算回读值，与外置 Task 一致；未接时按同一份规则推出
    - `interrupt_message`：中断块的正文，无中断为空串。带框架交互项的单个中断（审批轨挂起的服务端工具等）
      是交互项的说明文字、空白时 `Input required`，与 Task 状态正文相同；单个端侧工具中断是端侧工具请求的
      投影 JSON（工具名与参数在其中）；多个中断合成时是常量 `interaction batch`
    - `interrupt`：等待点的交互载荷（待修清单 N116），即写进 Task 状态消息元数据中断键的值，逐项相同
      （单个一般中断的交互项含续接锚点 `recovery_point_id`），经与 Task 同一份 wire 规范化（元组成列表、
      日期时间成 ISO 文本），可直接做 JSON 序列化；不经协议库结构值读回，整数保持整数：
      一轮只有一个中断时是那一个交互项（只有锚点的中断是 `{recovery_point_id}`），多个中断合成时是批量信封
      `{type, message: "interaction batch", items: [各交互项]}`——**各提示在 `items[].message` 里**。
      Task 上没有中断键（无中断，或只有锚点的中断锚点为空）时为 None。对应上游宿主适配器从
      `fromA2ATask(Task, Context)` 的 Task 上读到的 `_interrupt`
    - `error_message`：执行失败时的失败文案——取错误块自带的文案（与流式失败帧的 `error` 位同源）；
      没有错误块、只有异常时取固定文案，异常原文只进日志
    - `conversation_id`／`task_id`／`agent_id`：本轮的会话、Task（未接任务存储时为空串）与智能体标识
    """

    answer: str
    state: TaskState
    interrupt_message: str = ""
    error_message: str = ""
    interrupt: Mapping[str, Any] | None = None
    conversation_id: str = ""
    task_id: str = ""
    agent_id: str = ""

    @property
    def failed(self) -> bool:
        return self.state is TaskState.FAILED


class UploadedFile(NamedTuple):
    """multipart 请求里的一个文件字段，照上游 `CustomRestProtocolAdapter.UploadedFile`。

    - `field_name`：表单字段名，宿主靠它分辨哪个文件是什么
    - `filename`：客户端给的原始文件名，可以为空串
    - `content_type`：该片段声明的内容类型，可以为空串
    - `data`：**已到手的原始字节**，不是 base64——这条路上根本没有 base64 这个概念
    """

    field_name: str
    filename: str
    content_type: str
    data: bytes


class MultipartBody(dict[str, Any]):
    """multipart 请求交给通道的请求体（FEAT-036 R-RT-4，详设 §4.9）。

    **它本身就是表单字段**，与上游 `Context.body` 在 multipart 请求上的内容同构：
    普通表单字段按「能解析为 JSON 的取解析结果、否则取原文」进字典（上游
    `parseJsonOrPlainText`）；另把名为 `query` 的主输入归一成 `{"input": {"query": …}}`
    这一嵌套键，那是本版通道提取主输入的既有形态（详设 §4.9「主输入在入口层归一」）。

    **文件不进字典**，挂在只读属性 `files` 上，照上游 `Context.files`：宿主若遍历请求体
    字段转片段，文件不会被误当成一个字段。这正是按旧签名写的通道不受影响的原因——
    它拿到的仍是一个 `dict`，只是多了两个它不读的属性。

    - `files`：`UploadedFile` 的元组，按表单中的出现次序
    - `form_fields`：普通表单字段的**原始字符串**，保序，不含已归一进 `input.query` 的
      主输入。取值在字典里已按 JSON 解析过；需要原文、或需要分辨「哪些字段来自表单」的
      通道读这一份——JSON 请求体里的业务字段不是表单字段，不应被当作表单字段转片段
    """

    def __init__(
        self,
        fields: Mapping[str, Any] | Iterable[tuple[str, Any]] = (),
        *,
        files: Iterable[Iterable[Any]] = (),
        form_fields: Mapping[str, str] | None = None,
    ) -> None:
        super().__init__(fields)
        self._files = tuple(UploadedFile(*item) for item in files)
        self._form_fields = dict(form_fields or {})

    @property
    def files(self) -> tuple[UploadedFile, ...]:
        return self._files

    @property
    def form_fields(self) -> Mapping[str, str]:
        return MappingProxyType(self._form_fields)


def uploaded_files(body: Any) -> tuple[UploadedFile, ...]:
    """取请求携带的文件；**非 multipart 请求恒得空元组**，调用方遍历前不必判空。

    与上游 `Context` 的「非 multipart 请求恒得空列表，宿主可安全遍历」同一承诺。
    JSON 请求的 `body` 仍是解析出的普通 `dict`，与 multipart 接入之前逐字相同。
    """
    return body.files if isinstance(body, MultipartBody) else ()
