# Custom REST 特性

## 1. 定位

Custom REST 为 agent-runtime 增加一个**宿主可定义报文格式**的 HTTP 入口。框架固定处理 HTTP 接收、请求校验、执行链路调用、Task 续接、同会话互斥与 SSE 生命周期；宿主只负责把自己的请求与响应格式跟框架的执行上下文互相转换。

装配入口：

```python
from agent_runtime.bootstrap.rest_app import create_rest_app

app = create_rest_app(handler, channel=MobileBankChannel())
```

该入口**不替代** `/a2a` 标准协议入口，两者可在同一进程中共存。

## 2. 启用条件

- 宿主提供一个实现 `RestChannel` 协议的通道对象，并在装配时传入 `create_rest_app(..., channel=...)`
- 通道的 `name` 决定路由中的通道段
- 不传通道即不注册该入口，不占用任何路由

## 3. 处理链路

```text
HTTP POST /v1/{project}/agents/{agent}/conversations/{conversation}
  → RestChannel.parse_request      原始请求 → 通道内部结构
  → RestChannel.build_context      通道结构 → 框架无关执行上下文（去协议化）
  → 校验会话标识、流式开关、就绪状态
  → 按会话标识解析可续接 Task，加同会话互斥
  → 执行链路（流式或非流式）
  → RestChannel.format_event       结果块 → SSE 信封
    或 RestChannel.format_response 一轮结果 → 同步 JSON 信封
  → JSON 或 SSE
```

框架**不解释宿主请求体里的业务字段**。是否流式由 `parse_request` 解析出的 `stream` 决定，不由路由层猜测请求体：入口据它分同步与 SSE 两路，并以它覆写 `build_context` 产出的执行上下文的 `stream`（执行失败时的对外文案按它分流式与非流式），宿主在 `build_context` 里传的 `stream` 不起作用。

## 4. 通道 SPI

`RestChannel` 定义五个方向明确的方法：

| 方法 | 方向 | 职责 |
|---|---|---|
| `parse_request(body, *, path_params, headers, params)` | 入向一 | 原始 HTTP 请求 → 通道内部结构 |
| `build_context(parsed)` | 入向二 | 通道结构 → `ServeRequest`（去协议化） |
| `format_event(result, *, agent_id, conversation_id, elapsed)` | 出向 | 结果块 → SSE `data` 信封；无需出帧时返回 `None` |
| `format_response(outcome)` | 出向 | 一轮结果与 Task 状态 → 同步 JSON 信封 |
| `format_error(error, *, stage)` | 出向 | 执行前 4xx 的错误信封（此时还没有结果块） |

`format_response` **必须实现**：返回空即判为投影失败，路由层回 500 与 `adapter_execution_failed` 错误信封。这一条与上游 `CustomRestProtocolAdapter.fromA2ATask` 同构。

`parse_request` 的返回值须带 `query`、`stream`、`trace_id` 三个属性，入口在建执行上下文之前直接读它们；用 `ParsedRestRequest` 即满足。

**multipart 请求不改变方法签名。** `multipart/form-data` 请求交来的 `body` 是 `MultipartBody`（`dict` 的子类）：字典内容是普通表单字段，能按 JSON 解析的取解析结果、否则取原文，名为 `query` 的字段归一为 `input.query`，这时表单里另带的 `input` 字段不进字典、只留在 `body.form_fields` 里（`input` 是主输入的嵌套键，属控制字段）；文件在 `body.files`（`UploadedFile` 元组，原始字节），表单原文在 `body.form_fields`。`uploaded_files(body)` 对 JSON 请求恒得空元组。这一形态对应上游 `CustomRestProtocolAdapter.Context` 的 `body` 与 `files` 两项，按旧签名写的通道照常装配、照常受理。

## 5. Task 续接

同一会话标识的后续请求会解析到同一个可续接 Task。判定依据是 **Task 状态本身**（处于「等待输入」态且同 Task），不依赖任何独立的等待点记录——runtime 不持有等待点存储。

同会话互斥由框架加在解析之后、执行之前，宿主不需要自己加锁。

## 6. 流式语义

SSE 帧形态 `data: <信封 JSON>\n\n`，**流结束即结束，无哨兵帧**。

`format_event` 返回 `None` 的结果块不出帧——用它过滤掉不该暴露给调用方的中间态。

## 7. 同步响应信封

默认信封的键与取值：

| 态 | 信封 |
|---|---|
| 成功、取消、执行中 | `{"success": true, "answer": …}` |
| 执行失败 | `{"success": false, "answer": …, "error": …}` |
| 中断（等待输入） | `{"success": true, "answer": …, "message": …}` |

`message` 是智能体的反问正文。宿主装配带状态位的通道时，在基础键之后追加 `state`（A2A 标准状态名）与 `event`。

## 8. 错误与安全边界

- 执行前的校验失败走 `format_error`，此时还没有结果块
- 异常原文**不上 wire**：只进日志，对外给固定文案
- 错误块自带的文案可以上 wire——那是适配件产出的、面向调用方的说明。本地框架适配件翻译执行异常时，文案按请求体 `stream` 分两条路，规则同标准 A2A 入口（`doc/features/standard-a2a-inbound.md` 第 7 节）

## 9. 限制

- 一个进程一个通道对象；要多套报文格式需要多个进程或多个装配根
- 路由模板的路径段不接受含斜杠的值

## 10. 相关文档

- 接入步骤见 `doc/guides/custom-rest-integration.md`
- 配置项见 `doc/configuration.md`
- 入口与契约总览见 `doc/entrypoints-and-contracts.md`
