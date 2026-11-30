# @openjiuwen/agent-client

openJiuwen agent-client 的 TypeScript 版本，行为与 Java 版 `agent-client-sdk-for-jvm` 对齐。可在 Node（≥ 18.0）和现代浏览器中使用，**零运行时依赖**，同时提供 ESM 与 CommonJS 产物。

本页包含公共 API、集成示例和运行约束；安装包的类型声明提供完整参数说明。许可证为 Apache-2.0，随包附带 `LICENSE`。

## 安装

```bash
npm install @openjiuwen/agent-client
```

```ts
import { createAgentClient } from '@openjiuwen/agent-client';      // ESM
const { createAgentClient } = require('@openjiuwen/agent-client'); // CJS
```

## 快速开始

```ts
const client = createAgentClient({
    endpoint: { kind: 'GATEWAY', url: 'https://gw.example.com' },   // 自动补齐 /a2a
    conversationId: 'conv-001',                                     // 一个实例绑定一个会话
    credentials: () => getToken(),                                  // 每个请求调用一次，返回 token
});

const call = client.invoke({ mode: 'STREAMING', input: '你好', agentId: 'demo-agent' });
call.events((event) => {
    if ('output' === event.type && event.text) {
        process.stdout.write(event.text);
    }
});
const snapshot = await call.result;
console.log(snapshot.taskState, snapshot.finalText);
call.close();
```

- `endpoint.kind`：`GATEWAY`（`agentId` 必填，创建失败按同一幂等键最多重发 3 次）或 `RUNTIME`（直连 Agent，不上报 `agentId`，创建结果不明时不重发）。
- 一个实例同一时刻只有一个活动调用；活动调用未关闭时再次 `invoke` 抛 `CLIENT_BUSY`。

## 三种模式

| 模式 | 请求 | `result` 何时兑现 |
|---|---|---|
| `BLOCKING` | `SendMessage`（`returnImmediately=false`），非终态时自动 `GetTask` 轮询，窗口默认 10 分钟 | 终态、需要用户输入、观察结束 / 中断 |
| `STREAMING` | `SendStreamingMessage`，断流后自动 `SubscribeToTask` 恢复（必要时 `GetTask` 对账） | 同上 |
| `ASYNC` | `SendMessage`（`returnImmediately=true`） | 受理即兑现；之后用 `client.getInvocation(ref)` 查询 |

`BLOCKING` / `STREAMING` 等待护栏确认时 `result` 不会兑现；`ASYNC` 的首轮 `result` 仍按受理结算。确认通过事件 `confirmation.required` 通知。

## 更接近 Java 的语义入口

```ts
const call = client.invoke({ mode: 'STREAMING', input: '你好', agentId: 'demo-agent' });
call.events(event => {
    if (event.type === 'output' && event.text) console.log(event.text);
});
try {
    const handle = await call.accepted(); // 对应 Java accepted() / Handle
    console.log(handle.invocationRef, handle.conversationId, handle.diagnosticTaskRef);
    const result = await call.completion(); // 对应 Java completion()
    console.log(result.taskState, result.finalText, result.pending);
} catch (error) {
    console.error('受理失败、观察中断或关闭', error);
}
```

- `accepted()`：首次有效业务响应到达时兑现，流式响应无需等到 EOF；受理前失败或关闭时 reject。`diagnosticTaskRef` 仅供诊断，后续操作使用 `invocationRef`。
- `completion()`：服务端终态或需要用户补充输入时兑现；等待本地工具、审批、护栏确认时继续等待。观察预算耗尽、中断或关闭时 reject。服务端 `FAILED` / `CANCELED` / `REJECTED` 仍作为结果快照兑现，需检查 `taskState`。
- 两者均为独立且只结算一次的 Promise。原有 `result` 保持兼容：按模式结算并始终 resolve，失败信息在快照中。
- `ASYNC` 的 `completion()` 不开启自动轮询。宿主在需要时调用 `await client.getInvocation(call.invocationRef)`；只有查询或后续提交观察到结算点，`completion()` 才兑现。仅等待该 Promise 不会推进后端观察。
- 仍然一个实例绑定一个会话，不引入 Java 的多会话并发模型。

`getInvocation(ref)` 查询当前活动调用时，网络请求、退避或本地工具执行期间拒绝 `CLIENT_BUSY`（即使创建尚未关联 Task）；空闲时没有 Task 则拒绝 `NO_TASK_ASSOCIATION`，不发请求。创建失败或直接返回 Message 的成功调用都可能没有 Task，本地结果通过 `call.snapshot()` / `result` 读取。未知引用拒绝 `INVOCATION_NOT_FOUND`；已关联 Task 的非活动历史调用仍返回本地历史快照。无 Task 时的显式拒绝是 TS 的查询契约，与当前 Java 返回 UNKNOWN 快照的行为不同。

## 本地工具

```ts
client.tools().register(
    { toolId: 'get_weather', kind: 'OBSERVATION', description: '查询天气', required: ['city'], timeoutMs: 10_000 },
    async (args, ctx) => ({ result: await weather(String(args.city), { signal: ctx.signal }) }),
);
client.exposeInConversation(client.conversationId, { type: 'all' });
// 也可继续使用 registerTool / unregisterTool / setToolExposure；两组入口共享同一注册表和暴露策略。
```

- 未配置任何暴露策略时不上报工具。
- `exposeInConversation` 只接受本实例的 `conversationId`，其他会话抛 `INVALID_ARGUMENT`；调用级 `toolExposure` 与会话级策略取交集。
- 服务端请求的工具逐个串行执行，全部结束后在**一个**请求中按 `toolCallId` 定向回填。
- 校验顺序：暴露窗口过期 → 未声明 → 未注册 → 缺必填参数 → `policyGuard` → `approvalProvider`（`ACTION` 默认需要审批）→ 执行（超时只结算本项，handler 迟到完成会记入 `lateCompletion`）。
- 创建时已过期的工具不上报，但保留有效策略的 `expiresAt`（epoch 毫秒）；后端仍请求工具时以 `REJECTED / context_expired` 回填，不审批、不执行。
- 执行记录：`client.toolRecords(invocationRef?)`。
- 单项工具结果和同一 Task 的累计结果分别受 `maxToolResultBytes`、`maxToolResultBytesPerTask` 约束（JSON UTF-8 字节数，`resultRef` 也计入）。超限返回 `REJECTED / resource_limit`，不截断结果、不自动创建引用；大结果应由宿主存储后返回真实 `resultRef`。累计预算跨用户输入续接保留，重复 toolCallId 复用结果不重复计费。
- Task 终态或调用关闭后释放完整工具结果，摘要保留到最后一个关联历史句柄被淘汰；客户端关闭清空账本。工具记录数超限的拒绝通过 `tool.execution` 事件和回填结果可见，不额外占用账本条目。
- 审批回调收到的 `ctx.signal` 在调用或客户端关闭时 abort；handler 的 signal 还会在执行超时时 abort。取消为协作式，宿主回调应响应 signal。

## 用户补充输入

```ts
const snapshot = await call.result;
if ('user_input' === snapshot.pending?.kind) {
    const next = client.continueInput({ relatedInvocationRef: snapshot.invocationRef, input: '北京' });
    await next.completion();
}
```

单等待点可以使用 Java 风格的 `input`，也可继续使用 `answers: '北京'`；二者互斥。多个等待点时 `answers` 传 `{ [pendingId]: text }`，必须覆盖全部 `pendingId`。

## 护栏确认

```ts
call.events((event) => {
    if ('confirmation.required' === event.type) {
        const view = event.confirmation;               // commandSummary、risk、allowedActions、round …
        void client.respondToConfirmation({ invocationRef: call.invocationRef,
            confirmationRef: view.confirmationRef, round: view.round, action: 'allow' })
            .then(receipt => console.log(receipt.outcome)) // ACCEPTED / NO_LONGER_PENDING
            .catch(error => console.error('确认提交失败或结果不明', error));
    }
});
```

- 配置 `confirmation.timeoutMs` 后，超时自动以 `reject` 回答（`confirmation.timeout` 事件）。
- 轮次不符抛 `STALE_CONFIRMATION_ROUND`，动作不可用抛 `ACTION_NOT_AVAILABLE`，同一轮重复回答抛 `ROUND_ALREADY_ANSWERED`。
- `respondToConfirmation` 更接近 Java：等待续发的首个有效业务帧，或 GetTask 对账确认已离开原等待点，再返回 `ACCEPTED`；不表示 allow 已生效或 Task 已完成。提交被拒、对账仍不明或关闭时 reject。若排队期间确认已失效，返回 `NO_LONGER_PENDING`。整轮响应未结束时仍不可查询或发起另一网络请求。
- 原有 `call.answerConfirmation` 保留，其 `SUBMITTED` / `QUEUED` 只表示本地已开始提交 / 排队，不能当作后端受理；网络结果通过后续事件和快照观察。两个入口共享同一轮回答资格，不应重复调用。
- 事件回调不等待异步操作，异步回答应像示例一样自行处理 rejection。
- 观察中断或结束时撤销旧确认资格、清除答案队列和计时器，发出 `confirmation.resolved(reason='OBSERVATION_ENDED')`；此时回答立即拒绝。宿主可查询最新 Task，重新开放的确认使用新 round，旧 UI 答案不能复用。

## 事件与调用树

`call.events(listener)` 注册时先同步补发一条 `snapshot`（以及仍开放的确认），之后的事件在状态提交后的微任务中按 `seq` 顺序派发。主要事件：`accepted`、`status`、`output`、`tool.output`、`tool.execution`、`input.required`、`confirmation.*`、`observation`、`terminal`、`diagnostic`。listener 抛错只产生一条 `LISTENER_ERROR` 诊断。

`call.callTree(listener)`（仅 `STREAMING`）推送多 Agent 调用树快照，语义与 Java `CallTreeReducer` 一致。

新订阅只接收初始快照、当前开放确认和注册后的增量，不重复派发注册前已排队的事件。历史调用 `close()` 或被历史容量淘汰后，只移除该句柄的事件及调用树订阅，续接调用的订阅继续有效。

## AG-UI 展示事件流（仅 STREAMING）

```ts
import { createAgentClient, createAgUiAdapter } from '@openjiuwen/agent-client';
// 适配器也可从 @openjiuwen/agent-client/ag-ui 导入。

const client = createAgentClient({
    endpoint: { kind: 'RUNTIME', url: 'https://agent.example.com' },
    conversationId: 'conv-001',
});
const ui = createAgUiAdapter(client, { onListenerError: console.error });
const call = ui.invoke({ input: '请让两个 Agent 查询后汇总' }, event => {
    // 浏览器：交给自己的消息/工具/Agent 分组渲染器。
    console.log(event);
    // Node SSE：res.write(`data: ${JSON.stringify(event)}\n\n`);
});
const result = await call.completion();
```

省略 mode 即 STREAMING；显式传 BLOCKING / ASYNC 在发请求前拒绝。返回原 InvocationCall，原 client 的工具、审批、确认、关闭 API 照常使用。适配不会增加后端连接，也不会让展示端重复执行工具。

事件对齐 **AG-UI 1.0**，开发期用 `@ag-ui/core@1.0.3` 官方 schema 校验，运行时无需安装 AG-UI 或 Zod。标准事件包括：

- RUN_STARTED / RUN_FINISHED / RUN_ERROR：threadId 为 conversationId，runId 为 invocationRef。
- REASONING_MESSAGE_START / CONTENT / END：真实 `llm_reasoning` 思考。AG-UI 已有 reasoning 类型，因此不与正文混合。
- TEXT_MESSAGE_START / CONTENT / END：正文和答案；CONTENT.delta 只表示追加。
- TOOL_CALL_START / ARGS / END / RESULT：END 表示参数结束，RESULT 才是结果；本地结果 content 是完整回填 JSON。

子 Agent 的标准消息/工具事件携带 `subagentRunId`，兄弟交错输出互不关闭。当前采用 **身份归属模式**，以扩展事件描述父子关系和状态，不猜测缺失的子调用结束时刻。主入口及子路径在 Node、浏览器使用同一实现，SDK 不提供 UI 组件或 HTTP 服务。

宿主需要消费这些 `CUSTOM` 扩展（name 前缀均为 `openjiuwen.`）：

- `agent.identity`：value 含 subagentRunId、agentId、taskId；`agent.delegation` 含 source、target、subagentRunId、parentSubagentRunId、intent；`agent.status` 含实际状态。用于身份标签和调用树，不需要解析 ID 字符串。
- `message.snapshot`：按 value.messageId **替换**为 value.content，不能追加；用于产物覆盖和修订答案。`tool.arguments.snapshot` 同理替换参数文本。
- `output.snapshot`：根 Task 的全量输出，value.text、scope=root-task、append=false；只用于刷新根结果区域，不重新拼接整个历史。`answer` 的 value.text/taskState/outputCompleteness 表示终态根答案，覆盖最终答案区域；结构化答案使用 value.value。
- `confirmation.required`：value 为 ConfirmationView，含 round；调用 `client.respondToConfirmation({ invocationRef: event.metadata.invocationRef, ...回答 })`，不要在渲染时自动批准。resolved/timeout 通知更新 UI。
- `input.required`：value.items 包含全部输入等待点。旧调用以 RUN_FINISHED 的 interrupt outcome 结束；回答使用 `ui.continueInput({relatedInvocationRef, input或answers}, listener)`，得到同 threadId 的新 run。
- `output.partial`：过程可能不完整；恢复和输出超限后不得再标记为完整。
- `data`、`tool.output`、`tool.unmapped`、`tool.execution`、`diagnostic`、`observation`、`accepted`：保留未知业务数据、工具过程和诊断。没有稳定语义时不伪造阶段/工具结果。

这是**事件展示适配**，不是 RunAgentInput/resume 服务端。确认期间同一 run 保持开放，使用 SDK 原回答入口；用户输入才结束本次调用并新建展示 run。本地 close/观察耗尽发 RUN_ERROR，不代表已取消后端 Task；服务端 CANCELED 对应 cancelled outcome。只认识标准文本事件的 UI 需要补充上述扩展处理，才能正确展示替换、恢复和交互。

已知边界：Core 模型正文后紧随的完整文本作为该段正文的完整版本对账；未知输出保留为 data。没有稳定 ID 的断线重播不保证 exactly-once，相同追加文本不会被盲目去重。非流式过程和缺失的模型思考不能补造。普通进度通过 agent.status/data 表达，首版不从任意文本猜测 STEP_STARTED。

`tool.output` 保留完整的 `view`，并可附带 `change`（本帧新增的参数文本和工具输出，以及变化前的偏移）。AG-UI 在偏移与本地基线一致时直接消费增量，避免每帧重新序列化累计工具参数/输出；缺少增量或基线不匹配时回退到完整视图。原有只读取 `view` 的订阅者无需修改。

每次调用的展示预算默认 `maxProjectionBytes=16 MiB`、`maxEntities=4096`（消息、工具、身份、产物和去重标记）。字节预算按输入事件的 JSON UTF-8 累计计算；可消费增量的 `tool.output` 仅计算本次新增参数/输出及事件元数据，不重复计算累计视图和已解析参数，其余事件和回退路径仍计算完整事件。超限只以 RUN_ERROR/RESOURCE_LIMIT 结束展示并释放订阅，原 SDK 调用继续；可调大适配器配置。渲染回调同步执行，抛错由 onListenerError 接收；异步渲染的异常、队列及 Node SSE 背压由宿主处理。

可运行示例：构建后执行 `node examples/ag-ui-streaming.mjs`，使用本地模拟报文展示多 Agent、思考及最终答案；无需启动后端。

## 错误

所有错误都是 `AgentClientError`（用 `isAgentClientError` 判别），带 `code`、`category`、`retryable`，以及可选的 `serverCode`、`httpStatus`、`invocationRef`、`operation`。同步参数错误直接抛出；调用过程中的失败体现在快照的 `observation`（`INTERRUPTED` / `ENDED`）与 `error` 上，`result` 不会 reject。新的 `accepted()` / `completion()` 和 `respondToConfirmation()` 按各自契约 reject，可用 `try/catch` 处理。

创建持续收到 HTTP 429 时，Gateway 仍按原预算同键重试，Runtime 不重发；停止后保留 `RATE_LIMITED / TRANSPORT / retryable=true` 以及原 `serverCode`、`httpStatus`，不替换为 `ACCEPTANCE_UNKNOWN`。全部尝试均明确限流时 `acceptance=PENDING`（未受理，结合 `observation=ENDED` 判断已停止）；若此前有断连等结果不明的尝试，则保留 `acceptance=UNKNOWN`。错误的 `retryable` 表示错误性质，不表示 SDK 还在无限重试。

创建收到 `-32052 / STREAM_NOT_AVAILABLE` 时以 `STREAMING_NOT_SUPPORTED` 中断，不重发、不自动降级。已知 Task 的订阅收到同码仍先 `GetTask` 对账，不能由单次订阅不可用推断整个入口不支持流式。

## 关闭

- `call.close()`：中止在途请求、清理计时器与确认；尚未结算的 `result` 以 `observation=CLOSED` 兑现，尚未结算的 `accepted()` / `completion()` reject；已结算的 Promise 保持原值。不向服务端发任何请求。
- `client.close()`：关闭活动调用并使实例不可再用。
- 关闭中的工具记录同步收尾为 `ERROR / execution_stopped`、`delivery=STOPPED`，表示本地停止观察与回填，不保证宿主外部副作用已撤回。`toolRecords()` 为只读诊断入口，客户端关闭后返回空列表；其他已获取的快照不变。

## 默认值

| 配置 | 默认 |
|---|---|
| `timeouts.unaryMs` / `sseIdleMs` / `blockingObservationMs` | 60 000 / 120 000 / 600 000 |
| `retry`（initialDelayMs / maxDelayMs / multiplier / jitter） | 200 / 800 / 2 / 0 |
| `retry.maxConsecutiveFailures` / `maxKnownTaskRecoveryAttempts` | 3 / 6 |
| `limits`（maxFrameBytes / maxOutputBytesPerInvocation） | 1 MiB / 8 MiB |
| `limits`（maxToolRecordsPerTask / maxHistoryInvocations） | 1024 / 64 |
| `limits.maxToolRoundsPerTask` | 0（不限制，保持 Java 默认行为） |
| `limits`（maxToolResultBytes / maxToolResultBytesPerTask） | 1 MiB / 8 MiB |

输出上限覆盖 Message、Task 状态文本和产物，按 UTF-8 计费；相同状态文本的重复查询不重复计费。达到上限后停止保留新输出，保持 `outputCompleteness=PARTIAL`，但继续处理状态和待办。`continueInput` 共享同一 Task 的输出归集，因此继承已用预算和 PARTIAL 标记，不能通过续接重置上限。

需要限制自动工具往返时，可在 `createAgentClient` 中设置 `limits: { maxToolRoundsPerTask: 32 }`。正整数表示同一 Task 最多准入的 `client_tool` 批次数（每批多个工具算一轮，全批复用缓存结果也算一轮）；网络重试、同一提交的核验重发、用户输入及确认提交不计入。`continueInput` 继承已用次数，主动查询不重置。达到上限后仍允许最后一轮的响应完成；若再次要求处理工具，则停止在执行/回填之前，发出 `TOOL_ROUND_LIMIT` 诊断，`observation=ENDED`、`error.code=RESOURCE_LIMIT`，`completion()` reject，尚未兑现的 `result` 以快照兑现。服务端 Task 状态和工具待办保留，不发送取消请求；宿主仍可查询或关闭调用。未配置或配置为 0 时不限制。

工具暴露窗口按每项首次进入工具处理流程时校验，之后的审批等待不追加过期复查；已结算 toolCallId 复用结果。这与 Java 的准入顺序一致，窗口到期不是撤销已准入操作。根输出的追加片段没有稳定重播 ID，不能按 artifactId 或相同文本删除；恢复后以 `outputCompleteness=PARTIAL` 提示可能缺失或重复。

## 运行环境

- Node ≥ 18.0：使用全局 `fetch`、`ReadableStream`、`AbortController`。Node 18.0 没有全局 `crypto`，SDK 生成 id 时会回退到非加密随机数（id 只用于关联与幂等键，不用于安全目的）；如需更强随机性请自行传入 `invocationId` / `idempotencyKey`。
- 浏览器：页面与 Gateway 同源，或由 Gateway 允许页面来源的跨域请求，包括 `POST` / `OPTIONS` 及 `Authorization`、`Content-Type` 请求头。反向代理应关闭 SSE 响应缓冲并配置适当读取超时。
- 也可通过 `fetch` 选项注入自定义实现（代理、mTLS 等）。

流式响应仅接受 `text/event-stream` 或兼容的一元 `application/json` 响应；成功 HTTP 响应但正文为空（包括缺失 Content-Type 或 SSE body 为 null）按无业务响应进入既有恢复流程，由会话层区分创建结果不明与已知 Task 恢复。非空正文的异常内容类型仍明确报错，能识别的结构化错误保留服务端错误码。SSE `event: error` 按错误处理，其他未知事件发出 `UNKNOWN_SSE_EVENT` 诊断并跳过。

## 开发

```bash
npm install
npm run verify     # typecheck + vitest + 构建 + 产物冒烟（CJS / ESM / 无全局 crypto）
```

`@a2a-js/sdk` 只作为 devDependency 用于契约测试：验证本包的请求经官方 A2A 1.0 编解码往返后不变，以及官方规范输出能被本包正确解析。
