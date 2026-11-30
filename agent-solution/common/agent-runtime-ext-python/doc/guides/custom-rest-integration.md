# 接入 Custom REST

宿主想用自己的报文格式暴露智能体服务时读这一篇。先读 `doc/features/custom-rest.md` 了解这个入口做什么。

## 1. 前置条件

- 已按 `doc/guides/getting-started.md` 装好包、实现了执行契约
- 已经想清楚对外的请求与响应长什么样——这一篇不替你设计报文

## 2. 实现通道

通道是一个实现 `RestChannel` 协议的对象。五个方法，方向明确：

```python
from agent_runtime.adapters.inbound.rest.channel import RestChannel, SyncOutcome
from agent_runtime.adapters.inbound.rest.parsed import ParsedRestRequest
from agent_runtime.domain.result import QueryChunk


class MyChannel:
    name = "my_channel"          # 决定路由中的通道段

    def parse_request(self, body, *, path_params, headers=None, params=None):
        """原始 HTTP 请求 → 你的内部结构。入口会直接读它的 query、stream、trace_id 三项。"""
        return ParsedRestRequest(
            conversation_id=path_params["conversation_id"],
            agent_id=path_params["agent_id"],
            query=body["input"]["query"],
            body=body,
            stream=bool(body.get("stream")),
        )

    def build_context(self, parsed):
        """你的结构 → 框架无关执行上下文。stream 不必传：入口按解析产物的 stream 覆写执行上下文的
        stream（它决定执行失败时的对外文案按流式还是非流式判），这里传什么都不影响。"""
        ...

    def format_event(self, result, *, agent_id, conversation_id, elapsed):
        """结果块 → SSE 信封；不想出这一帧就返回 None。"""
        ...

    def format_response(self, outcome: SyncOutcome):
        """一轮结果 → 同步 JSON 信封。**必须实现**，返回空即判失败。"""
        ...

    def format_error(self, error, *, stage):
        """执行前 4xx 的错误信封。"""
        ...
```

`parse_request` 的返回值**须带 `query`、`stream`、`trace_id` 三个属性**：入口直接从它上面读这三项
（流控探针前缀、流式与同步分流、链路标识），不经 `build_context`。返回普通字典会在第一个请求上失败，
用 `ParsedRestRequest` 最省事。

`build_context` 在每个解析成功的请求上都会被调用（含流控探针请求），先于写会话快照、流控探针与准入，
写成纯映射：不发起调用、不写状态。

### 2.1 multipart 请求（上传文件）

入口也承接 `multipart/form-data`。**通道方法的签名不变**，文件与表单都在 `body` 里——
与上游 Java 版 `CustomRestProtocolAdapter` 把文件放进 `Context`、而不是加方法形参同一个做法：

- `body` 是 `MultipartBody`（`dict` 的子类）。字典内容是普通表单字段：能按 JSON 解析的取解析结果
  （例如 `stream=false` 读到的是假值），否则取原文；名为 `query` 的字段归一成 `body["input"]["query"]`
- `body.files`：上传的文件，`UploadedFile(field_name, filename, content_type, data)` 的元组，
  `data` 是原始字节，按表单中的出现次序
- `body.form_fields`：普通表单字段的原始字符串（不含 `query`）
- 不确定请求是不是 multipart 时用 `uploaded_files(body)`（同在 `agent_runtime.adapters.inbound.rest.channel`）：
  JSON 请求恒得空元组，遍历前不必判空

不读 `files` 的通道照常工作，只是文件不会进入执行上下文。要把文件交给智能体，在 `build_context`
里用 `ServeRequest.of_parts` 带上 raw 片段；内建通道 `MobileBankChannel` 就是这么做的，可以参照。

片段挂在哪一步都一样受限：入口对 `build_context` 交出的本轮消息片段、以及 `parse_request` 返回值上的
`parts`（若有），都按标准入站同一份限额判定（片段总数、单个文件与单个 text／data 片段的大小、文件名、
元数据等）。越限回 400，信封经 `format_error` 拼（`stage="part_limits"`），业务 Agent 不被调用，
不写会话快照、不占准入额度。

### 2.2 等待输入：批量等待点的各提示从哪里读

智能体一轮只提一个问题时，`SyncOutcome.interrupt_message` 就是那句提问（例如审批轨拦下一个服务端工具
时是交互项的说明文字，说明文字为空白时是 `Input required`，与写进 Task 的状态正文相同）。**端侧工具请求
除外**：正文是端侧工具请求的投影 JSON，工具名与参数在其中。一轮提多个问题（例如审批轨同时拦下两个
服务端工具）时，入口把它们合成**一个**等待点，`interrupt_message` 只是常量 `interaction batch`，
各提示在交互载荷里：

- 同步：`SyncOutcome.interrupt` 是写进 Task 状态消息中断键 `_interrupt` 的值，逐项相同（经同一份 JSON
  规范化，元组成列表、日期时间成 ISO 文本；整数保持整数），可直接做 JSON 序列化。按等待点分：
  - 批量等待：批量信封 `{type, message: "interaction batch", items}`，各提示在 `items[i]["message"]`
  - 单个带框架交互项的一般中断（审批轨挂起的服务端工具等）：那一个交互项，带续接锚点 `recovery_point_id`
  - 单个端侧工具中断：该调用的交互项（`toolCallId`、`toolName`、`context.arguments` 等），不带
    `recovery_point_id`，锚点即 `toolCallId`
  - 远端批次成员等输入（一个成员也是）：编排层写的信封 `{type, state, message, items}`，各成员的
    `toolCallId` 与提示在 `items` 里
  - 只有锚点的中断：`{"recovery_point_id": …}`，不是交互项；锚点为空时 Task 上没有中断键，此值为 `None`
- 流式：等待帧的 `QueryChunk.interaction` 是同一份载荷，在 `format_event` 里读 `result.interaction`
- 内建通道 `MobileBankChannel` 在交互载荷带 `items` 时（多个中断合成的批量信封，或远端批次成员等输入时
  编排层写的信封，一个成员也带）把它放进同步信封的 `items` 键与等待帧 `custom_rsp_data.data.items`；
  单个结构化中断不增加上述 `items` 字段，而是保留完整值到同步信封的 `_interrupt` 与等待帧
  `custom_rsp_data.data._interrupt`；只有续接锚点时也保留该结构，无交互值且无锚点时不增加空字段。

与上游 Java 版一致：宿主适配器 `fromA2ATask(Task, Context)` 拿到整个 Task，从中断值 `_interrupt.items`
读各提示。只读 `message` 的通道在批量等待时只能给出常量正文。续接时客户端回一段文本即可，不必逐个
对应交互。

## 3. 装配

```python
from agent_runtime.bootstrap.rest_app import create_rest_app

app = create_rest_app(handler, channel=MyChannel())
```

不传 `channel` 就不注册这个入口。

## 4. 验证非流式请求

```bash
curl -X POST "http://127.0.0.1:8090/v1/proj/agents/my-agent/conversations/c1" \
  -H "Content-Type: application/json" \
  -d '{"input": {"query": "你好"}, "stream": false}'
```

预期拿到你在 `format_response` 里定义的信封。

## 5. 验证流式请求

把 `stream` 置真，预期拿到 `data: <信封>\n\n` 的连续帧，**流结束即结束，没有哨兵帧**。

## 6. 验证续接

同一个会话标识再发一次请求：智能体上一轮若处于「等待输入」态，这一次会续到同一个 Task 上，而不是新开一轮。

## 7. 排障

| 现象 | 多半是 |
|---|---|
| 500 且信封写 `adapter_execution_failed` | `format_response` 返回了空 |
| 流式没有任何帧 | `format_event` 每一帧都返回了 `None` |
| 404 | 路由模板对不上，检查通道的 `name` 与请求路径 |
| 中断时看不到智能体的反问 | 读 `message` 键；它在中断态才出现 |
| 中断正文只有 `interaction batch` | 一轮有多个提问，读 `SyncOutcome.interrupt["items"]`（见 2.2） |

## 8. 相关文档

- 特性说明见 `doc/features/custom-rest.md`
- 配置项见 `doc/configuration.md`
