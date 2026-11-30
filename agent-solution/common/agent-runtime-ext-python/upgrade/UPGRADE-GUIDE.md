# 存量平滑替换补丁：升级实施手册

## 这是什么

`agent_runtime` 是嵌入宿主的 runtime SDK，对外行为逐字节对齐存量
`applications/a2a_service` + `applications/versatile_adapter`。但存量有两项
对外行为——**入口限流**与**流式心跳保活**——按依赖倒置原则不属于 SDK 本体职责，
且 `agent_runtime` 有一条已生效的 MUST 级约束（`agent_runtime/tests/
test_runtime_injects_no_keepalive.py`）明确禁止 runtime 自己往 SSE 流里注入
任何帧。这两项因此做成**纯外部 ASGI 中间件补丁**，不改 `agent_runtime/`
任何一行代码，宿主按需选装。

本目录（`upgrade/`）只有两个文件是真正的产出物：

```
upgrade/legacy_compat_patch/
├── rate_limit.py      # RateLimitMiddleware
├── heartbeat.py        # HeartbeatMiddleware
└── tests/               # 两者的单元测试（24 个用例）
```

## 锚定的存量版本

本补丁对齐的存量是发行版 **`v0.1.1`**（`openJiuwen/agent-runtime` tag `v0.1.1`
= `04e801492a2f`）。**只支持这一个版本的平滑替换**；该仓另有 `v0.1.0`、
`v0.1.0.post1` 两个更早的发行版，本补丁未对它们做对齐。

记 tag 不记分支：同名分支 `release_v0.1.1` 的 tip 已经比本 tag 新，锚一条会漂的分支
等于没锚。

差分判据用的就是这个锚点：导出器按 tag 取、按提交号 `04e801492a2f` 核对，测试会话开始时自动导出、
结束时删除。差分判据与导出器不随本仓交付（见子树 `README.md`「两条硬约束」第二条）。

### 与 v0.1.1 的实测对照

下面两行是在 v0.1.1 真实服务上实测出来的，不是从源码推断的
（采集方式：按锚点导出 v0.1.1 真值树、起真实服务、真 socket 打请求逐条录下来；
采集记录随门禁证据走，不在本仓）：

| 能力 | v0.1.1 存量 | 本补丁 |
|---|---|---|
| 入口限流 | **有**，实现在 `applications/a2a_service/orchestrator/user_router.py`；会话级 1 次／10 秒、全局级 10 次／10 秒 | 复刻它 |
| 流式心跳保活 | **框架层没有**（`agents/EDPAgent/` 下那个 `HeartbeatEvent` 是 Agent 的业务事件，不是服务端注入的 SSE 保活帧） | **装上是新增行为，不是对齐** |

**心跳那一行要按需决定。** 它不在 v0.1.1 的对外行为里，装上等于给调用方多一种帧；
若你的调用方没有为保活帧做过兼容，不要默认装。

### 限流的实测基线

装上本补丁后，这三项应与下表一致——**这是验收该比对的东西**：

**非流式拒绝**（请求体 `stream:false`）：

```
HTTP 429   Content-Type: application/json
{"success":false,"error":"系统超负载，请在稍后重试","error_code":"100001","conversation_id":"<conv>","agent_id":"<agent>"}
```

**流式拒绝**（请求体 `stream:true`）：

```
HTTP 429   Content-Type: text/event-stream; charset=utf-8
data: {"success": false, "error": "系统超负载，请在稍后重试", "error_code": "100001", "conversation_id": "<conv>", "agent_id": "<agent>"}\n\n
```

注意流式那条的 JSON 用的是 `json.dumps` 默认分隔符（`", "` 与 `": "` 带空格），
与非流式那条的紧凑形态**不同**；帧尾是**字面的四个字符** `\n\n`，不是真实换行
——那是存量自身的缺陷（源码里写成了双反斜杠），已实测在 v0.1.1 上同样存在。
**本补丁产出真实换行、不复刻这个缺陷**，故此处两侧必然有差异，且这是预期的：
存量那侧是 4 个字面字符（`\` `n` `\` `n`），本补丁侧是 2 个真实换行字节，**相差 2 字节**。
（2026-09-11 更正：原文写「差 4 个字节」，按实测的字节构成应为 2。）

**Redis 键面**：

| 键 | 类型 | TTL |
|---|---|---|
| `a2a_service:rate_limit:{agent_id}:global` | zset | window×2（实测 20 秒） |
| `a2a_service:rate_limit:{agent_id}:session:{conversation_id}` | zset | window×2 |

**上表的阈值是存量 `config.py` 的代码默认值**（配置缺席时的行为），
不是 `deploy/.env.example` 里那组示例值（5 次／120 秒、100 次／30 秒——那是存量
自己的 `.env.example` 给的示例）。**两组都是存量的，验收前先确认你在用哪一组**：
照 `.env.example` 配的话，下面这个触发方式要打到第 6 次才出 429。

**触发方式**：同一 `conversation_id` 在窗口内**并发**打两次（按代码默认值，会话级上限 1）。间隔超过窗口就不会触发
——键带 TTL、过期即清。这一条对验收要紧：串行打两次很可能两次都是 200。

## 装配方法

### 首选：从存量升级过来的部署，用环境变量

如果你走的是《从 a2a_service 升级到本版》那条路（`python -m
agent_runtime.bootstrap.legacy_compat`），**不要手工组装**，加一个环境变量就行：

```bash
RUNTIME_LEGACY_PATCHES=rate_limit \
PYTHONPATH="$(pwd):$(pwd)/deploy" python -m agent_runtime.bootstrap.legacy_compat
```

多个补丁用逗号分隔（`rate_limit,heartbeat`）。包裹顺序由入口固定为「限流在最外层」，
Redis 连接与限流阈值取存量那套 `REDIS_*` / `RATE_LIMIT_*` 环境变量，
细节见那份手册的「1.6 要限流／心跳补丁」一节。

> **2026-09-11 补**：此前本节只给了下面的手工组装法，而升级手册给的是 CLI，
> 两条路互不相容——一位独立验收人照手册实施后发现「照手册跑出来的服务装不上限流」。
> 上面这个开关是为此补的。

### 进阶：自己组装宿主应用时

两个中间件都是 Starlette/ASGI 标准中间件，包在你组装出的 app 外层即可：

```python
# 注意这两个工厂在**不同模块**下：
from agent_runtime.bootstrap.rest_app import create_rest_app   # 自定义 REST 入口
from agent_runtime.bootstrap.a2a_app import create_a2a_app     # 标准 A2A 入口
from upgrade.legacy_compat_patch.rate_limit import RateLimitMiddleware
from upgrade.legacy_compat_patch.heartbeat import HeartbeatMiddleware

# `handler` 是你自己实现的 AgentHandler——把宿主 Agent 接进 runtime 的那个接缝。
# 从存量升级过来的部署通常不需要自己写它：兼容入口已按存量导入名装好了，
# 直接用上面「首选」那条路。
app = create_rest_app(handler)

# **限流必须在最外层**：ASGI 中间件后包的在外，所以限流写在后一行。
# 两者拦截的关注点本不冲突（限流在业务处理前拦请求，心跳只观察响应流），
# 但顺序反了会让被限流拒绝的响应也流经心跳中间件——存量的拓扑是限流在
# 进入编排之前就拦掉，被拒请求不会有任何心跳介入，限流在外才与它同构。
app = HeartbeatMiddleware(app)
app = RateLimitMiddleware(app, redis_url="redis://localhost:6379/0")
```

两者都可以只装一个——互不依赖，`heartbeat.py` 不 import `rate_limit.py`，
反之亦然。

## RateLimitMiddleware

```python
RateLimitMiddleware(
    app,
    *,
    redis_client: Any = None,              # 已建好的 redis.asyncio.Redis 实例
    redis_url: str | None = None,          # 或给连接串，中间件自己建客户端
    session_max_requests: int = 1,         # 存量默认值
    session_window_seconds: int = 10,
    global_max_requests: int = 10,
    global_window_seconds: int = 10,
    rate_limit_config: Mapping[str, Mapping[str, Any]] | None = None,  # 按 agent_id 整体覆盖
)
```

- `redis_client` 与 `redis_url` 二选一；两者都不给则 `self._redis is None`，
  按存量语义**永久 fail-open**（不限流，等价于存量未配置 Redis 时的行为）。
- `rate_limit_config` 按 `agent_id` **整体替换**默认配置（不是合并字段），
  逐字对照存量 `dispatch.py` 的 `config_map.get(agent_id, default_config)`
  语义。存量里唯一登记过的特例 `"edp_agent"` 经核实与默认配置完全相同，
  没有需要预置的差异值。
- 只拦截 `POST /v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`
  形状的请求；其余路径（含非 POST）原样放行，不发起任何 Redis 调用。
- 限流触发时的响应体固定 5 字段：`{"success": false, "error": "系统超负载，
  请在稍后重试", "error_code": "100001", "conversation_id": ..., "agent_id": ...}`，
  状态码 429；`stream` 请求走 SSE 单帧，非 `stream` 走普通 JSON。
- Redis 未配置、未启用、或检查过程中任何异常，一律 **fail-open**（放行，
  不阻断主链路）——这是存量的既定行为，不是本补丁的取舍。

**已知的一处存量转录偏差（经核实为存量自身的孤立 typo，非本补丁引入）**：
存量 `dispatch.py` 流式拒绝帧那一行源码字面是双反斜杠 `\\n\\n`，Python 解析
后运行期产出的是 4 个字面字符、不是真实换行——不是合法 SSE 帧终止符。同文件
另外两处结构几乎相同的地方都只写单反斜杠、产出真实换行，且没有任何存量测试
真正解析过 SSE 帧边界去发现这处不一致。按"对外字节形态与存量一致、存量自身
bug 除外"的验收口径，`rate_limit.py` 的 `_send_stream_rejection` 选择产出
**真实换行**（合法 SSE 帧）。如果需要逐字节复刻这个 bug，该函数内联注释旁
标了一行可切换的写法。

## HeartbeatMiddleware

```python
HeartbeatMiddleware(
    app,
    *,
    interval_seconds: float = 15.0,     # 存量默认值
    timeout_seconds: float = 1800.0,    # 存量默认值
)
```

- 只对 `text/event-stream` 响应生效，其余响应原样透传。
- 只在观察到 Agent 自己发出的心跳信号（`custom_rsp_data.event=="heartbeat"`
  且内层 `heartbeat_type=="initial"`）之后才开始计时——不是对每个流都定时
  发保活帧。`heartbeat_type=="end"`（不论来自 Agent 本身的自然结束，还是
  `agent_runtime` 自己的 `versatile_end_heartbeat` 合成终帧）到达即停止计时。
- 计时窗口内每 `interval_seconds` 补一帧 `heartbeat_type="normal"`；
  `timeout_seconds` 内始终未见 `end` 则补一帧 `heartbeat_type="end"`、
  `status="timeout"` 后停止，之后不再有任何合成帧。
- **`seq` 由本中间件统一编号**：它会重新解析流经的每一个心跳帧（不论是
  `agent_runtime` 自己投影出来的真帧，还是本中间件合成的帧），在原地改写
  `seq` 字段后按原有 JSON 键序重新序列化转发——不是各管各的两套计数器，
  这样保证整条流上的 `seq` 全局严格递增，不会出现重复值。
- **`end` 帧幂等**：一旦转发过一帧 `end`（不论合成的超时终帧还是真实的
  Agent 终帧），之后再观察到任何 `end` 帧一律丢弃、不转发——与存量
  `_end_forwarded` 去重语义一致，保证一条流上最多出现一帧 `end`。
- 对非心跳的其余帧，字节原样转发，不做任何解析或改写。

## 端口变化：仓外自带实现的宿主要补齐（2026-09-15）

续接远端等待点那次改动（远端续轮携带原远端任务标识）给两个端口加了成员。
宿主若在仓外自己实现了这两个端口，装配期的端口校验会以 `ContractViolation` 拒绝装配：

| 端口 | 变化 | 仓外实现要做的 |
|---|---|---|
| `agent_runtime.ports.remote_batch.RemoteBatchRunner` | 新增**必需**方法 `waiting_member(*, parent_task_id, agent_id, tool_call_id)`，返回 `RemoteDelegation`、`RemoteContinuationRejected` 或 `None` | 补上这个方法。不支持远端续轮的实现恒返回 `None`：续接交给本地智能体，与改动前同形 |
| `agent_runtime.ports.remote_batch.RemoteBatchRunner` | 新增**必需**方法 `release_wait_point(*, parent_task_id, agent_id, tool_call_id, claim="")`，无返回值 | 补上这个方法，**`claim` 关键字参数必须收**（编排层还回时会传），否则装配期以 `ContractViolation` 拒绝。`waiting_member` 恒返回 `None` 的实现从不占住等待点，写成空方法即可；占住等待点的实现须把认领记在进程内、不写进批次快照（写进快照的认领在进程崩溃后无人清除，等待点从此续不上），并只在认领仍是 `claim` 时才释放 |
| `agent_runtime.ports.remote.RemoteAgentCaller` | `call(...)` 新增关键字参数 `task_id: str = ""` | 签名里加上它。非空时写进出站消息的 `taskId`，远端据此续接原 Task；忽略它等于每次续轮都在远端新建一个 Task，原 Task 一直停在要求输入态 |

三态各自的含义与实现者必须保证的几条，见 `agent_runtime/ports/remote_batch.py` 里 `waiting_member` 的文档。

## 端口变化：定向续轮（2026-09-24）

多个远端成员同时要求输入时，客户端可以在续接消息的文本片段上用 `metadata.toolCallId`
指明回应哪一个（一条消息可带多个定向片段），未被回应的成员保持要求输入。为此
`waiting_member` 的参数与返回值都有变化：

| 端口 | 变化 | 仓外实现要做的 |
|---|---|---|
| `agent_runtime.ports.remote_batch.RemoteBatchRunner` | `waiting_member(...)` 新增关键字参数 `targeted_inputs: Mapping[str, str] \| None = None`（委托关联键 → 该成员这一轮的输入） | 签名里加上它，否则装配期以 `ContractViolation` 拒绝。不支持远端续轮、恒返回 `None` 的实现忽略它即可 |
| `agent_runtime.ports.remote_batch.RemoteBatchRunner` | `waiting_member(...)` 命中时的返回值由单个 `RemoteDelegation` 改为 `RemoteDelegation` 的元组（一至多个） | 命中时返回元组，只选中一个成员也返回单元素元组；拒绝结论与 `None` 两态不变 |

对外行为的变化（标准 A2A 入口）：

- 同一条消息里有的文本片段带 `metadata.toolCallId`、有的不带：照上游 Java 回 JSON-RPC 内部错误
  （`-32603`），正文逐字为 `Agent execution failed: REMOTE_TOOL_INPUT_TARGET_MIXED`；现存任务随之落
  失败终态，状态消息为空；远端不续发、本地智能体不恢复。此前两类片段一律拼成一段文本处理。
- 同批还有成员在等输入时，定向到批次里没有的成员、或定向到已不在等输入的成员：本轮以失败收尾，
  状态消息正文分别为 `REMOTE_TOOL_INPUT_TARGET_UNKNOWN: <toolCallId>`、
  `REMOTE_TOOL_INPUT_STATE_CONFLICT: <toolCallId>`。
- 没有任何远端成员在等输入时带定向片段（包括新任务的首条消息）：照上游不再交给本地智能体。
  没有批次影子（从没有过远端批次，或远端批次落定、本地智能体已以批次结果续跑完，影子随之删除，见下文
  「续跑完成后删除批次影子」一节）时，本轮以失败收尾，状态消息正文为 `REMOTE_BATCH_PARENT_MISMATCH`；
  批次影子还在、成员已全部落定而定向的成员不在其中时，为 `REMOTE_TOOL_INPUT_TARGET_UNKNOWN: <toolCallId>`；
  定向的成员都在其中时，以批次结果重新恢复本地智能体（见下文「批次已全部落定时以同一份结果恢复本地智能体」
  一节）。
  此前这三种情形一律交本地智能体，回应远端的那段输入被当成本地智能体的续接输入。仓外自己实现
  `waiting_member` 的宿主照此处置，见端口文档的必须保证清单。
- 上一条不适用于端侧工具的续接：Task 停在本地智能体挂起的端侧工具调用上时，客户端在文本片段上用
  `metadata.toolCallId` 定向交回工具结果，照上游 Java（编排入口先判「原 Task 的中断项全部是端侧工具」，
  是则不查远端批次）交给本地智能体续上、Task 照常完成，不以 `REMOTE_BATCH_PARENT_MISMATCH` 收尾，
  也不调用 `waiting_member`。判据只看原 Task 上记下的中断类别：端侧工具挂起时，要求输入态的状态消息
  元数据 `_interrupt` 照上游写交互项本身——`{"type": "__interaction__", "index", "payload", "message",
  "context": {"_interrupt_kind": "client_tool", "arguments": {…}}, "toolCallId", "toolName"}`，与上游
  `JiuwenCoreAgentHandler` 单个待决时的形态同名同形，不再写 `recovery_point_id`（续接锚点取交互项的
  `toolCallId`，与此前写的是同一个值）；此前写入的 `{"recovery_point_id", "items"}` 仍认、照常续接。
  同一轮有多个端侧工具调用时，`_interrupt` 为批量信封 `{"type": "__interaction__", "message":
  "interaction batch", "items": [交互项…]}`（上游 `normalizeInterrupts` 同形），客户端须按各调用的
  `toolCallId` 一次交齐结果，分流判据对两种形态一样。
  其他中断的 `_interrupt` 见下文「等待点、失败文案与远端服务代理（2026-09-25）」一节。端侧工具请求的
  投影文本（自定义 REST 入口单个端侧工具等待点的正文，那段 JSON；标准 A2A 入口的状态正文是说明文字）
  中 `message` 改为上游原文 `Client tool invocation required: <工具名>`，`metadata` 改为
  `{"_interrupt_kind": "client_tool", "arguments": {…}}`（上游 `ClientToolRail` 写进中断请求 `context` 的
  同名同值），不再带 `call_id` 与 `tool_name`（两者仍是投影文本顶层的 `tool_call_id`、`tool_name`）。
  本地智能体自己的其他中断（例如等用户确认）上带定向片段，仍按上一条拒绝。
- 请求 `params.metadata` 里名为 `remote_tool_inputs` 的键一律剔除，不作定向依据：定向只认文本片段上的标识。

一次定向续轮认领多个成员时，认领与单个成员时一样只记在执行端口的进程内（多个成员共用一条认领、
一个认领标记），不写进批次快照，快照形态不因定向续轮而变。编排层在占住后没有续发时对每个成员各调一次
`release_wait_point`，第一次即释放整条认领，其余为空操作；仓外实现须容忍这种重复释放。

## 端口变化：续跑完成后删除批次影子（2026-09-24）

远端批次落定、本地智能体拿到整批结果续跑，这一轮续跑正常结束后，批次影子任务随即删除
（照上游 `RemoteInvocationBatchCoordinator.completeResume`）。为此执行端口加了一个成员：

| 端口 | 变化 | 仓外实现要做的 |
|---|---|---|
| `agent_runtime.ports.remote_batch.RemoteBatchRunner` | 新增**必需**方法 `complete_resume(*, parent_task_id, agent_id, tool_call_ids)`，无返回值 | 补上这个方法，否则装配期以 `ContractViolation` 拒绝。不写影子的实现写成空方法即可；写影子的实现须只删装着这批成员（`tool_call_ids`）的影子，没有影子时为空操作，删除失败不抛 |

编排层调用它的时机：本地智能体以批次结果续跑的这一轮正常结束（结束于终答，或结束于本地智能体自己的
又一次中断），且在处置这一轮新产生的委派之前。续跑被取消或抛错时不调用，影子保留。

对外行为的变化：续跑完成之后，这个批次任一成员的迟到推送回调都认领不到，推送回调入口回
`{"status": "accepted", "backfilled": false}` 并释放幂等占位（上游对同一情形回 HTTP 404
「callback binding not found」，两侧的回执形态此前即不同，本次未改）。此前影子一直保留，
失败或超时成员的迟到「要求输入」回调会把它改回等输入，下一次对本地中断的续接因而被路由到远端。

## 端口变化：批次已全部落定时以同一份结果恢复本地智能体（2026-09-25）

远端批次的成员全部落定、批次影子还在（本地智能体以批次结果续跑时抛错或被取消，或最后一个等输入的
成员被推送回调落定）时，客户端再续接，本版照上游 `RemoteInvocationBatchCoordinator.resumeReadyBatch`
以快照里同一份结果重新恢复本地智能体，不再调用任何远端成员（权威 L2 `Feat-Func-019`「不重新调用已完成的
远端成员」）；这一轮续跑正常结束后影子删除。为此执行端口 `waiting_member` 多了一种答复：

| 端口 | 变化 | 仓外实现要做的 |
|---|---|---|
| `agent_runtime.ports.remote_batch.RemoteBatchRunner.waiting_member` | 返回值多一种 `agent_runtime.ports.remote_batch.ReadyBatchResume`（字段 `results`：各成员的 `SettledSibling`） | 可以不返回它：照旧返回 `None` 或拒绝结论即维持此前的行为。要照上游恢复，就在批次成员全部落定时返回它，判定规则见端口文档的必须保证清单 |

对外行为的变化（标准 A2A 入口，均为续接到仍有影子的父任务）：

- 不带定向片段的续接：此前客户端这句文本被当成本地智能体的续接输入、批次结果被丢掉（推送回调落定的
  结果也随之丢掉）；现在本地智能体收到整批结果，客户端这句文本不用（上游同）。续接锚点是本地智能体自己的
  中断时（影子是早先一轮留下的）照旧交本地智能体。
- 定向到已落定成员的续接：此前以失败收尾（`REMOTE_BATCH_PARENT_MISMATCH`）；现在以批次结果恢复本地智能体。
- 本地智能体以批次结果续跑抛错之后，标准 A2A 入口上这个任务随即落失败终态（协议库在执行失败后异步写入；
  写入之前到达的消息拿到同一个 JSON-RPC 内部错误，之后到达的以「任务已是终态」拒绝），客户端在这个任务上
  走不到上述续接，影子留着直到过期。自定义 REST 入口上失败之后同一会话的下一条消息按入口代码是新一轮而不是
  续接（未实测），同样不查影子：上游对每个请求都先查影子，本版只对续接与带定向片段的请求查，这一处差异未改。

## 请求体大小预检：与 v0.1.1 的差异（2026-09-16）

- **本版行为**：`/a2a` 入口在读请求体之前先看 `Content-Length`。请求头缺失（例如分块传输
  `Transfer-Encoding: chunked`），或声明的长度大于上限，都直接回 HTTP 413：响应体为空，
  不带 JSON-RPC 信封。上限默认 104857600 字节（100MB），配置键为
  `openjiuwen.service.a2a.max_message_bytes`，取负值即关闭预检。
- **v0.1.1 的行为**：`applications/a2a_service` 与 `applications/versatile_adapter` 都没有
  请求体大小限制，未带 `Content-Length` 的分块请求照常进入。
- **为什么不做补丁**：这一判定出自权威 Func-036 L2 §2.2（处理流程）步骤 1，与上游 Java 核心
  `A2aJsonRpcController` 的判定式相同。运行时本体按权威实现；是否需要兼容补丁，要看存量调用方
  是否真的以分块传输发请求，目前没有这方面的证据。
- **升级前要核的**：调用方怎样发送请求体。以字节串或 JSON 发送时，httpx、requests 等客户端
  会带 `Content-Length`；以生成器或流式上传发送时不带。确有这类调用方，就把上限配成负值关闭
  预检，或者让调用方改为带 `Content-Length` 发送。

## 远端委派超限：与 v0.1.1 的差异（2026-09-24）

- **本版行为**：超出并发预算的委托先进等待队列，并发预算与队列由同一个应用的所有派发共享（待修清单 B29，
  见「远端委派并发预算：与 v0.1.1 的差异（2026-09-25）」一节）。队列上限默认 256
  （`openjiuwen.service.a2a.remote_invocation.max_queue_size`，权威键写作 `max-queue-size`），
  排队等待超时默认 30 秒（`queue_timeout_seconds`，权威键 `queue-timeout-seconds`）。
  队列已满的委托当场判失败，排队超过时限的委托从队列摘出判失败，两者都不发起远端调用，
  类别都是 `REMOTE_OVERLOADED`，文案分别是 `Remote invocation queue is full` 与
  `Remote invocation queue wait timed out`。它们作为该委托的结构化结果
  `{"ok": false, "code": "REMOTE_OVERLOADED", "message": ...}` 回填给本地智能体，
  自定义 REST 出口对它们不发 `node_start`／`node_end`。队列上限配 0 时不排队，
  超出并发预算的委托直接判过载；队列上限配负数、排队超时配零或负数，加载配置时即拒绝启动。
- **v0.1.1 的行为**：`applications/a2a_service/orchestrator/executor.py` 的 `_handle_sub_agent_dispatch` 按
  `MAX_CONCURRENT_SUB_AGENTS`（默认 3）截取前 N 个，其余记进 `skipped_entities`、
  原因 `concurrency_limit`，经 `cascade` 交给汇总轮，不算失败、不产 `node` 帧；没有排队。
- **为什么不做补丁**：本版照权威与上游 Java 实现（`RemoteInvocationDispatcher` 的
  `submit` 与 `failExpired`；上游 L2 `Feat-Func-019` 错误处理表的「并发队列已满」「排队超时」两行），
  队列上限默认值由问题台账 P2-04b 于 2026-09-22 裁定取 256。存量的截断形态违背权威
  「并发预算不足时可以排队部分调用，但不得丢弃委托或静默改写结果」；而它对外的承载面
  （`cascade` 里的 `skipped_entities`）在本版没有接入回灌路径，补丁没有可挂靠的出口。
  默认配置下本版比 v0.1.1 **多发起**被截掉的那部分委托，不会少给结果。
- **升级前要核的**：若下游智能体承受不了并发预算之外的额外调用，
  把 `max_queue_size` 配成 0——此时超出部分判过载失败，而不是 v0.1.1 的静默跳过。
  并发预算本身的默认值也变了（3 改为 16），见下一节。
  仓外自己实现 `RemoteBatchRunner` 的宿主：端口 `run_batch` 的「实现者必须保证」清单里
  超限那一条已改为本段的形态；另外编排层现在只对收到过 `node_start` 的成员发 `node_end`，
  没按清单发 `node_start` 的实现，其成员将不再有收敛边界帧。

## 远端委派并发预算：与 v0.1.1 的差异（2026-09-25）

- **本版行为**：同时在跑的远端委派最多 16 个（`openjiuwen.service.a2a.remote_invocation.max_concurrency`，
  权威键写作 `max-concurrency`），等待队列上限 256（见上一节）。预算与队列由同一个应用的**所有派发共享**：
  并发的两个会话各派发一批，两批合计同时在跑的不超过预算，排队的合计不超过队列上限。
  预算配 0 或负数时加载配置即拒绝启动；宿主绕过配置直接构造执行器时同样拒收。
- **v0.1.1 的行为**：`MAX_CONCURRENT_SUB_AGENTS`（默认 3）按**一次派发**截取前 N 个，并发的两次派发各自最多 3 个；
  配 0 或负数不报错。
- **为什么不做补丁**：用户 2026-09-24 裁定照上游 Java：进程级共享、默认 16、小于等于 0 拒收（待修清单 B29）。
  上游依据为 `A2AProperties.RemoteInvocationProperties` 的 `maxConcurrency = 16`、`RemoteInvocationDispatcher`
  （进程级的并发名额与先进先出队列）与 `RemoteInvocationBatchCoordinator.createDispatcher` 的取值校验。
  默认值与作用域都是配置可达的，保留存量的做法是配置，不需要补丁。
- **要保留 v0.1.1 的 3**：在运行时配置里写

  ```yaml
  openjiuwen:
    service:
      a2a:
        remote-invocation:
          max-concurrency: 3
  ```

  或设环境变量 `OPENJIUWEN__SERVICE__A2A__REMOTE_INVOCATION__MAX_CONCURRENCY=3`。
  **旧环境变量 `MAX_CONCURRENT_SUB_AGENTS` 不生效**：本版没有读取它的装配路径，只改它不会改变并发预算。
  注意即使配成 3，作用域仍是整个应用而不是一次派发：两次并发的派发合计最多 3 个同时在跑，多出的排队。
- **升级前要核的**：下游智能体能否承受同时 16 个调用；多会话并发派发的场景下，单次派发的完成时间可能因排队而变长。

## 远端首投失败重发：与 v0.1.1 的差异（2026-09-24）

- **本版行为**：向远端智能体发起委派时，若远端对这一次投递**既没回 2xx 建立事件流、也没回过
  任何事件**就失败，且失败属瞬时传输故障（HTTP 5xx，或连接、读写、超时等网络层故障），按 0.2、0.4、0.8 秒
  退避原样重发同一份请求（同一个消息标识、同样的片段），共至多投递 4 次。4 次都失败时该委托
  判失败，以 `{"ok": false, "code": "REMOTE_UNAVAILABLE", "message": ...}` 回填本地智能体，
  文案带最后一次的 HTTP 状态码或故障类名、不带远端地址；父任务照常续接。
  4xx、协议库业务错误、下游帧不合契约不重发；远端已回 2xx、事件流已建立（哪怕首个事件之前就断开），
  或回过任何事件之后的中断都不重发：拿到了远端任务标识的照旧走重订阅与终态查询，没拿到的判
  `REMOTE_UNAVAILABLE`（「远端流中断且无任务标识可恢复」），远端只收到 1 次投递，与 v0.1.1 一样。
  远端明确拒收投递时（4xx、协议库业务错误），首轮与续轮（带原远端任务标识续接远端的等待点）都当场判失败、
  不重订阅、不查终态：429 判 `REMOTE_RATE_LIMITED`（「远端限流，拒收本次投递（HTTP 429）」）；远端原文含
  json-rpc、protocol、malformed、parse error 一类字样判 `REMOTE_PROTOCOL_ERROR`（「远端响应不合协议（<原文>）」）；
  其余判 `REMOTE_UNAVAILABLE`（「远端拒收本次投递（<HTTP 状态码或远端原文>）」）。原文不含协议库加的
  「JSON-RPC Error <码>: 」前缀，其中的地址一律抹掉；续轮投递一次都没被受理就失败或超时
  （含重发耗尽），不对远端那条仍在等输入的原任务发取消，它的生命周期留给远端（权威 FEAT-008 远端续接
  失败一节）。此前这两种情形会对原任务重订阅（原任务在等输入、一个事件也不发，调用挂到超时才以
  `REMOTE_TIMEOUT` 收尾）并随后发 `CancelTask`。
- **v0.1.1 的行为**：`applications/a2a_service/orchestrator/executor.py` 的 `_drive_sub_agent`
  在拿到子任务标识之前失败即抛出（「首帧前断线，无 task_id 可重连/查询 → failed」），
  HTTP 4xx/5xx 也直接抛出，远端只收到 1 次投递。
- **为什么不做补丁**：本版照上游 Java 核心 `A2ARemoteAgentClient.submitInvocation`
  （`isRetryableTransportFailure`、`MAX_RETRY_ATTEMPTS = 3`、`retryBackoffBaseMillis = 200`）。
  差异只在远端首投即失败时出现，v0.1.1 在同一情形下给的是失败，本版在远端恢复后给出结果；
  调用方看到的结果形态不变。
- **升级前要核的**：下游若把「同一消息标识的重复请求」当新请求处理且不具幂等性，远端在回
  5xx 之前、或在连接中途断开之前已经部分执行的工作可能被再执行一次（上游对这两种失败同样重发）。
  确有这类下游，需在下游按消息标识去重。远端已回 2xx、事件流已建立之后的断开，
  本版与上游都不重发（上游 `submitInvocation`：流建立之后经回调浮出的失败不重发），不在此列。
- **HTTP 客户端的读超时不得短于端点调用超时**：应答头到达之前的读超时同样属可重发的传输故障
  （上游 `isRetryableTransportFailure` 把网络层故障含读超时都算在内），而上游的协议库客户端请求上
  不设超时，慢远端在上游只由端点调用超时收束、从不走到读超时。读超时短于调用超时时，一个只是慢的
  健康远端（非流式任务跑得久，或推迟发事件流应答头）会被原样投递 4 次、执行 4 次，最后仍判不可达。
  参考宿主 `deploy/host_app.py` 的远端调用客户端把远端调用请求（JSON-RPC 下全是 POST）的读超时与最长的
  端点调用超时对齐（此前用 httpx 默认的 5 秒），卡片拉取仍是默认的 5 秒；自己构造 httpx 客户端传给
  `build_remote_coordinator`／`build_remote_batch_runner_with_init` 的宿主照此配置，或关掉读超时
  （`httpx.Timeout(..., read=None)`，与 v0.1.1 出站客户端相同；同一个客户端也用来拉卡片，关掉后一个接受连接
  却不应答的卡片端点会把启动装配一直挂住）。

## 远端任务结果取值：原始终答信封（2026-09-25）

- **本版行为**：从远端任务的产物取回灌值时（推送回调报完成、断流后按标识查到完成态），未带终答标记的产物
  若整段内容本身是智能体核心的终答信封（`{"type": "answer" | "workflow_final", ...}`，常见于在文本片段里
  写原始信封的较老 runtime），取信封里的业务值作结果，不再回整串 JSON，也不再与前面产物的过程文本拼成一段。
  照上游 Java 核心 `A2aPartContent.extractTaskResult` 对未标记产物的 `AgentCoreEnvelopeText.terminalText`
  一步与权威 L2 `Feat-Func-004` 结果选择第 3 步。带终答标记的产物与不是信封的产物取值不变。
- **升级前要核的**：本地智能体若依赖过去收到的整串信封 JSON 自行解析，改为直接使用业务值。

## 远端委派装配：显式参数优先于配置段（2026-09-25）

- `build_remote_batch_runner` 的 `concurrency`、`queue_limit`、`queue_timeout_s`、`max_call_depth` 默认值改为 `None`（表示未显式传入）。此前以「是否等于默认值」判断未传，宿主显式传入默认值、同时给了 `a2a.remote_invocation` 配置段时，显式值会被配置段推翻；现在显式值一律优先，未传的取配置段，配置段也没有的取执行器默认值。
- `RemoteAgentConfig.cancel_on_failure` 的类型由 `bool`（默认 `True`）改为 `bool | None`（默认 `None`，表示宿主未指定）。未指定时取配置段 `a2a.remote_invocation.cancel_on_failure`，配置段也没有时为开；只有宿主或配置段显式配为 `False` 时关。合并配置段发生在 `build_remote_coordinator` 里，**宿主手里的那份 `RemoteAgentConfig` 实例不会被改写**：它的 `cancel_propagation_enabled` 只反映宿主自己的取值（未指定即视为开），不反映配置段。直接把 `cancel_on_failure` 当布尔值判断的宿主代码，会把「未指定」读成「关」。

## 等待点、失败文案与远端服务代理（2026-09-25）

### 端口变化

| 端口 | 变化 | 仓外实现要做的 |
|---|---|---|
| `agent_runtime.adapters.outbound.versatile.client.VersatileStreamClient` | `stream(...)` 新增关键字参数 `agent_id: str = ""`（替换地址模板里的 `{agent_id}`） | 可不改：处理器构造时按签名探测，客户端的 `stream` 收 `agent_id`（具名或 `**kwargs`）才传，不收时照旧调用、记一条告警，地址模板里的 `{agent_id}` 由客户端自己处理。要由处理器替换它，在签名里加上这个参数并交给 `VersatileConfig.build_url(conversation_id, agent_id)` |

### 对外行为的变化

- **失败文案**（标准 A2A 入口的失败状态正文、自定义 REST 入口的失败信封 `error` 与失败帧）：本地框架执行抛出的
  异常照上游 Java 按调用方式分两条路。流式调用（A2A `SendStreamingMessage`、REST 请求体 `stream=true`）给异常
  原文；消息为 null 时给类名，形如 `模块.类名`，内建异常只写类名（`RuntimeError`，
  上游 Java 恒为全名，如 `java.lang.IllegalStateException`）；原文为空白时给 `Agent execution failed`。非流式调用
  （A2A `SendMessage`、REST `stream=false`）只对 `ValueError` 与 `RuntimeError`（不含 `NotImplementedError`、
  `RecursionError`）且原文非空白时给原文，消息为 null 时同样不给，其余一律
  `Agent execution failed`。「消息为 null」照上游 `getMessage()` 虚方法判：唯一参数是 `None`，或构造时不带参数且
  `str(exc)` 为空串，或取 `str(exc)` 本身出错（带不带参数都算）；不带参数而消息写在覆写的 `__str__` 里的异常（如 pydantic
  `ValidationError`）流式给该消息，非流式在属放行两类（`ValueError`、`RuntimeError`）时给该消息、其余给通用文案。此前一律给原文。框架异常（带状态码的那一类）的
  消息为空白时给 `Agent execution failed`，此前给带 `[码] ` 前缀的字符串形态。空白按 Java `isBlank` 判：只由
  不换行空格（U+00A0、U+2007、U+202F）组成的文本不算空白、原样对外
- **端侧工具与服务端工具重名**：请求 `metadata.clientTools` 里的工具名与智能体已注册的服务端工具（含远端代理
  工具、工作流与 MCP 工具）同名时，本轮不启动执行、任务落失败终态，正文 `Client tool conflicts with server
  tool: <工具名>`（上游 `ClientToolRail.installLocked` 原文）。此前照常执行、任务完成
- **单个一般中断的等待点**（审批轨挂起的服务端工具、框架问用户节点等，框架写好交互项的那一类）：标准 A2A
  入口状态消息元数据 `_interrupt` 由只写 `{"recovery_point_id"}` 改为整份交互项
  `{"type": "__interaction__", "index", "payload", "message"?, "context"?, "toolCallId"?, "toolName"?,
  "recovery_point_id"}`（上游 `normalizeInterrupts` 只有一个中断时的形态，另留续接锚点键），正文由框架适配件的
  整段投影 JSON 改为交互项的 `message`。说明文字为空或全空白时正文为 `Input required`（只有锚点的中断同样
  如此）。自定义 REST 入口同一等待点写进 Task 的形态相同
- **自定义 REST 入口的等待点**：
  - 单个一般中断（上一条那一类）的同步信封 `message` 与流式等待帧正文改为交互项的说明文字（空白时
    `Input required`），与 Task 状态正文一致；此前是整段投影 JSON。单个端侧工具中断的正文仍是投影 JSON
  - 写进 Task 的单个端侧工具等待点正文改为 `Client tool invocation required: <工具名>`（空白时 `Input required`），
    与标准 A2A 入口相同；此前是投影 JSON
  - 默认信封与内建通道 `MobileBankChannel` 的同步信封在交互载荷带 `items` 时末位加 `items` 键，等待帧
    `custom_rsp_data.data` 加 `items`：多个中断合成的批量等待点（正文 `interaction batch`），以及远端批次成员
    等输入（一个成员也带）。各提示与 `toolCallId` 在 `items[]` 里
  - 交给宿主通道的 `SyncOutcome.interrupt`（新增字段）与流式等待帧的 `QueryChunk.interaction` 是写进 Task 的中断值，
    逐项相同、整数保持整数
  - 不带 `items` 的单个结构化等待点：同步 JSON 末位新增 `_interrupt`，SSE 的
    `custom_rsp_data.data._interrupt` 带完整交互值（包括审批工具标识、原始 `payload` 与存在的续接锚点）。
    两档 `sync_state_fields` 均保留；只有锚点且提示为空也带出该值；没有交互载荷时不新增空字段。
    既有提示文字及批量 `items` 不变；严格拒绝新增字段的客户端须更新解析器。
- **总线等待投影**：审批轨挂起的单个服务端工具（交互项带 `toolCallId`）的要求输入投影多出 `_interrupt` 键，
  位于 `a2aResponse.result.task.status.message.metadata` 下（投影载荷顶层只有 `taskState`、`revision`、
  `a2aResponse`，上游 `TaskStoreProjectionPostProcessor.project` 同），值为整份交互项（含框架原始载荷），
  整数保持整数；不带 `toolCallId`、带交互项的问用户节点同样带出 `_interrupt`
- **远端服务代理地址模板**：`{agent_id}` 自动取请求元数据 `agent_id`（没有时取 `url-variables` 同名值，都没有
  为空串），此前未配置同名变量即报「占位没有取值」。取值照上游 `String.valueOf`：数字按双精度写（`0` 得
  `0.0`），布尔小写。属性访问与下标（`{a.b}`、`{a[0]}`）按配置错误拒绝、不发请求，此前抛 `AttributeError`
  或取出一个字符拼错地址。带转换符或格式说明的占位（`{agent_id!r}`、`{agent_id:>5}`）替换后残留花括号、请求失败
  （上游 Java `URI.create` 同样拒绝残留花括号），此前被解释成带引号或补空格的值
- **环境变量覆盖请求头**（`otel.headers`）：照上游 Spring 宽松绑定，既有键被覆盖、同时多出一个派生键并作为
  请求头发出，规则见 `doc/configuration.md` 1.3 节。此前环境变量的键原样加入（`x_scope_orgid` 与文件里的
  `x-scope-orgid` 两个请求头并存）
- **升级前要核的**：依赖失败正文取异常原文的调用方改走流式或读结构化错误码；解析单个审批类等待点正文
  JSON 的客户端改读同步 `_interrupt.payload` 或 SSE `custom_rsp_data.data._interrupt.payload`；
  标准 A2A 的位置仍是 `task.status.message.metadata._interrupt`；用环境变量覆盖请求头、又不希望多发派生键的部署把该键写进配置文件

## 已知限制（未修复，需要宿主自行注意）

- **`root_path` 挂载**：两个中间件都直接用 `scope["path"]` 做路径匹配，
  没有考虑 ASGI `root_path`（宿主把应用挂载在非根路径下的情形，如
  `/api` 前缀）。若宿主这样部署，中间件会拿到未剥离前缀的路径、匹配
  不上 5/6 段的既定形状，从而对本该生效的请求整体不生效（限流不拦截、
  心跳不注入）——不是拒绝服务，是静默不生效。宿主如果确有 `root_path`
  挂载需求，需要在两个中间件的路径匹配函数上自行补一层前缀剥离。
- **`lupa` 未声明为项目依赖**：两个补丁的测试套件里，限流的 Lua 脚本
  金对照测试依赖 `fakeredis` 真正执行 Lua（需要 `lupa` 包，否则
  `FakeAsyncRedis.eval()` 直接报 `unknown command 'eval'`）。当前只在本
  worktree 的共享 venv 里手动装了 `lupa==2.8`，**没有**写进
  `pyproject.toml` 的 `[project.optional-dependencies].test`——这份文件
  在 `upgrade/` 之外，按仓库纪律改动前需要你明确同意。测试文件对缺失
  `lupa` 的处理是在导入期直接 `raise RuntimeError` 硬失败（不是静默跳过），
  所以不会出现"看起来全绿但 Lua 脚本本体从没真正跑过"的假象；只是重建
  venv 时如果只装 `pyproject.toml` 声明的依赖，这几个测试会在采集阶段
  直接报错，需要你决定是否要我把 `"lupa==2.8"` 加进那份清单。

## 如何验证

装好两个中间件后，最小验证是以容器后端跑一次部署级端到端 `run-legacy-edpagent.sh`，
起的是真实容器化 EDPAgent（模型网关连接参数现取现查，不进本文档）。部署级端到端验证不随本仓交付，在仓外的自测工程里跑。

是否需要把这两个补丁也纳入 harness 全量回归的门禁范围（`agent-runtime-harness`
的 `run_full_regression.py`），这两个补丁不在 `agent_runtime/**` 目录下，
门禁范围是否覆盖到它们还悬而未决，需要你明确裁定。

## 迭代 1：总线（2026-09-26）

### 对外行为的变化

- **总线创建请求的会话标识**：照上游 `RequestHandlerBusA2aBridge.bindBusIdentity` 三分。载荷
  `params.message.contextId` 非空白即原样作 Task 的 `contextId`；只带 `taskId` 时不填，由标准入口按被续接的
  Task 定；两者都空白时生成一个新的 UUID。此前一律以信封 `correlationId` 覆盖：调用方给的 `contextId` 被丢弃，
  经总线建的 Task 的 `contextId` 等于 correlation。依赖「Task 的 `contextId` 等于总线 correlation」的调用方，
  改为在载荷里显式给 `contextId`
- **Task 落终态之后的投影次序**：照上游 `InMemoryBusResponseProjectionStore.enforceOrder`，终态之后只放行终态投影与
  查询答复，其余投影（接受、响应、等待输入、流准备）一律拒绝。由此两处对外表现变化：
  - 同一幂等键、新消息标识的创建事件在 Task 落终态之后到达：此前确认消费并补发一条同 Task 的接受投影
    （`REUSED`）；本版复用路径补发的接受投影被次序约束拒绝，消息不确认、原因 `PROCESSING_FAILED`，交 broker
    重投直至死信，不建第二个 Task
  - 同一 correlation 续接的最后一轮，若 Task 在该轮的接受与响应投影落记录之前已落终态：此前接受与响应照发；本版
    二者被拒、该轮不发出投影，消息已在受理点确认、不再退回，消费者留一条原因为 `PROCESSING_FAILED` 的错误日志
  依赖上述两处旧表现的调用方，改为以终态投影判定结果，或在终态之前完成重投。
  **已知限制**：上述两处与权威特性定义中阻塞响应和重投补发的 MUST 要求存在差距；
  上游 Java `RuntimeBusEventConsumer.admitAndProject` 与 `TaskStoreProjectionPostProcessor.project`
  存在相同行为，本版照上游实现对齐
- **升级前写进 Redis 的总线准入记录（`runtime:bus:admission:` 前缀，存活期内）不与本版兼容**：
  - 请求摘要照上游改为按事件类型、租户、幂等键与载荷原始字节算，与此前按载荷 JSON 算的摘要不同。升级前受理、
    升级后才重投的同一事件，本版判幂等键冲突、投 `IDEMPOTENCY_KEY_CONFLICT` 拒绝，而不是复用原 Task
  - 本版准入记录带请求标识，回应投影的 JSON-RPC 帧以它为 `id`；升级前的记录没有这一项，其 Task 此后的终态与
    等待输入投影构造失败、发不出去，由发布中继与修复扫描反复重试直到记录过期
  - **升级前置动作**：先停止向本 runtime 投递总线事件并等在途总线 Task 落终态，再清掉上述前缀以及
    `runtime:bus:projection:`、`runtime:bus:task-index:` 前缀的键后升级；只用进程内存储的部署不受影响

### 端口变化：仓外自带总线实现的宿主要补齐

`build_bus_consumer` 自本迭代起在装配期核对宿主传入的实现，缺方法或方法不收下列关键字参数即抛 `TypeError`，
错误文本列出缺什么；不传即用仓内实现，不受影响。基线（`origin/common@5eda91f7f`）以来的形态变化：

- **投影记录存储 `ProjectionStore`**（参数 `projections`）：由唯一的 `mark_published(tenant_id, event_id) -> bool`
  （首次标记返回真）改为四个方法——`append(projection) -> bool`（落记录、同一事件标识只落一次，次序不对抛
  `ProjectionOrderViolation`）、`is_published(tenant_id, event_id) -> bool`、`mark_published(tenant_id, event_id)
  -> None`（只在发布成功之后调，没落过记录抛错）、`pending(tenant_id, limit)`（未发布的投影，按发生时刻升序）
- **准入记录存储 `AdmissionStore`**（参数 `admission`）：`reserve` 新增关键字参数 `request_id`、
  `source_service_id`、`target_service_id`、`route_handle`（回应投影回填请求标识与路由），新增
  `list_records(tenant_id, limit)`（修复扫描用）
- **状态投影器 `TaskStateProjecting`**（参数 `projector`）：除 `remember_tenant`、`observe`、`project_current` 外，新增
  `repair(tenant_id, limit) -> int`（修复扫描逐租户补投）
- **控制面桥 `ControlPlaneBridge`** 新增 `query_failure_response`；桥由装配内建、宿主不传，列在这里只为自己实现
  该协议的宿主
- **开关打开时租户必填**：`BusSettings(enabled=True)` 的 `tenant_id` 空白在装配期即拒（上游
  `BusConsumerAutoConfiguration` 同口径，待修清单 N121）。此前空租户可以启动

## 迭代 1：远端、入口与配置（2026-09-26）

### 执行上下文工厂的流式缺省与自定义 REST 的流式标记

- **本版行为**：`ServeRequest.of_text` 与 `ServeRequest.of_parts` 的 `stream` 参数缺省为假（非流式）；直接构造
  `ServeRequest(...)` 仍缺省为真。自定义 REST 入口在通道 `build_context` 之后，一律以 `parse_request` 解析出的
  `stream` 覆写执行上下文的 `stream`：执行失败时对外文案按请求实际走的那一路判（流式给异常原文、非流式对
  非放行类异常给 `Agent execution failed`），与宿主在 `build_context` 里传没传、传了什么无关。
- **此前的行为**：两个工厂缺省为真（待修清单 N127 改为假，提交 facde35de）；自定义 REST 执行上下文的 `stream`
  取宿主写法，宿主不传时同步请求按流式判（N127 之前）或流式请求按非流式判（N127 之后）。
- **依据**：上游自定义 REST 桥接件 `CustomRestA2ABridge.callContext(prepared.stream())` 把宿主解析出的流式标记写进
  调用上下文，执行件据此分流，同一请求只有一个流式来源；两个工厂缺省同上游 `A2AProtocolAdapter.toServeRequest`
  的 `setStream(false)`，直接构造缺省同上游 DTO `ServeRequest` 的 `stream = true`。
- **升级前要核的**：仓外直接调用 `of_text`／`of_parts` 构造执行输入、并依赖缺省为流式的代码（自定义 REST 通道
  之外的调用方），需要显式传 `stream=True`。自定义 REST 通道无需改动。

### 数字配置项的绑定与远端委派深度上限的取值校验

- **本版行为**：配置文件与环境变量里的整数项写成布尔值（`true`）、带小数的数（`2.5`）或无穷（`.inf`），数字项写成
  布尔值，加载配置即以 `ConfigError` 拒绝启动，报错带字段路径。YAML 整数项写成数值 `3.0` 时接受并绑定为 `3`；
  环境变量或 YAML 带引号的文本 `"3.0"` 不能绑定为整数，应写 `3`。远端委派的深度上限
  `openjiuwen.service.a2a.remote_invocation.max_call_depth`（权威写法 `max-call-depth`）配 0 或负数加载即拒绝启动；
  宿主绕过配置直接构造执行器时同样拒收。
- **此前的行为**：`2.5` 截成 2、`true` 绑成 1、`.inf` 抛未归类的 `OverflowError`；深度上限配 0 或负数加载通过，
  执行器静默按 1 处理。
- **v0.1.1 的行为**：`MAX_CALL_DEPTH` 配 0 或负数不报错，所有子智能体委派都被深度门控跳过
  （`applications/a2a_service/orchestrator/executor.py` 的 `self_depth + 1 > self.max_call_depth`）。
- **依据**：上游 Spring 绑定对布尔值、非整数文本绑整数字段转换失败即启动失败；深度上限与并发预算同类处理
  （待修清单 B29「小于等于 0 拒收」）。上游没有深度上限这一项。
- **升级前要核的**：配置里有没有拿布尔值或小数配整数项；有没有靠 `MAX_CALL_DEPTH=0` 关掉远端委派——本版改为
  不配远端端点（`remote_invocation.endpoints` 留空）。

### 存量环境变量 `MAX_CALL_DEPTH` 与 `MAX_CONCURRENT_SUB_AGENTS`

- **本版行为**：
  - `MAX_CALL_DEPTH`：经参考宿主 `deploy/host_app.py` 起服务（含兼容入口 `python -m agent_runtime.bootstrap.legacy_compat`
    的默认宿主）时，本版配置没写 `openjiuwen.service.a2a.remote_invocation.max_call_depth` 就取它；写了（哪怕写的就是
    默认值 3）以本版配置为准。自带宿主不读它。取值校验照本版：零或负数拒绝启动（见上一小节）。
  - `MAX_CONCURRENT_SUB_AGENTS`：不承接。兼容入口读到它即打告警，点名本版配置项 `max-concurrency`；并发预算仍取
    本版配置或默认 16。
- **此前的行为**：两项都不影响任何装配值（环境桥的读取函数没有生产调用方），而配置手册写「经环境桥落到本段」、
  `deploy/.env.example` 把两项列在「承接」之下，与「远端委派并发预算」一节「旧环境变量不生效」互相矛盾。
- **依据**：深度上限的语义两边相同（v0.1.1 `self_depth + 1 > max_call_depth` 即跳过，本版 `call_depth >= max_call_depth`），
  默认同为 3，上游没有这一项，故照值承接；兼容放在参考宿主，运行时本体不读存量变量（D-4b：本体跟权威、兼容进补丁）。
  并发上限两边语义不同：v0.1.1 按一次派发截取前 N 个、其余跳过，本版照上游是整个应用共享的并发预算加等待队列
  （用户 2026-09-24 裁定，待修清单 B29）；把 `.env.example` 里的 3 转写成应用级预算，会把全部会话合计的并发压到 3。
- **升级前要核的**：`.env` 里改过 `MAX_CALL_DEPTH` 的，经参考宿主起服务时该值照常生效；自带宿主要改配本版配置项。
  `.env` 里留着 `MAX_CONCURRENT_SUB_AGENTS` 的，启动日志会有告警；要限并发改配 `max-concurrency`（作用域是整个应用，
  见「远端委派并发预算」一节）。`deploy/.env.example` 已把它移到「不承接」一组并注释掉。


### 自动续跑接口、准入与关停

- 自带 `TaskContinuation` 的宿主须把回调从一个位置参数改为两个：`async continuation(parent_task_id, batch_id)`。同一父任务不同批次分别排队，不能只按父任务去重。
- 单成员影子快照也带持久化的 `batchId`；它随既有写入产生，不新增单成员预读写。旧影子在下一次改写时补齐。
- 经 `create_a2a_app` 装配的自动续跑现在共用任务准入额度与活动任务登记；满额时按 1、2、4、8、16 秒重试，耗尽后保留等待点供客户端续接。
- **准入配置与满额拒绝形态（本版变化，依赖旧形态的客户端要适配）**：`max-concurrent-tasks` 配 `0` 或 `-2` 及以下现在启动失败（此前 `0` 是合法的「零并发」）；A2A 满额拒绝体变为 `error.code=-32603` + `Service Unavailable: concurrent task limit reached`（此前为 `-32000` + 中文文案）；REST 满额拒绝体变为 `concurrent_limit_reached` / `Concurrent task limit reached`（此前落到缺省规格 `invalid_request`）。
- 应用关停先收尾等待或退避中的续跑，再允许宿主关闭存储；已执行的续跑沿用既有排水，不被续跑停止标记强制取消。
- **属主分区限制**：`create_a2a_app` 装配的自动续跑使用 `system_call_context()` 读取父任务。Python SDK 的 `TaskStore.get` 按上下文解析属主分区（`resolve_user_scope` 取 `user_name`），`system_call_context()` 解析到空串属主。未开认证时所有 Task 在空串分区，续跑正常工作；开启认证且按属主分区存储任务的宿主，续跑读不到父任务、不会自动发生。此类宿主须自行实现续跑入口并通过 `attach_continuation` 在 `create_a2a_app` 之前挂接。Java 的 `taskStore.get(taskId)` 不按属主过滤，这是 Python SDK 的结构性差异。
- **续跑覆盖检测**：当前的覆盖检测（`getattr(source, '_continuation', None)`）仅对 `RemoteBatchRunner` 有效。自定义 `ContinuationSource` 实现若已挂接续跑入口，在 `create_a2a_app` 之后会被默认续跑覆盖。解法：在 `create_a2a_app` 之后调用 `attach_continuation` 覆盖回自己的实现。

### 推送回调触发的自动续跑以原请求恢复本地智能体

- **本版行为**：远端委派批次写影子时一并存下本轮的原请求（会话标识、流式标记、非空白的用户／空间／租户、消息、
  去掉续接保留键的元数据）；最后一个等输入的成员被推送回调落定、父任务自动续跑时，本地智能体收到的执行请求由它
  恢复，身份、流式标记与消息同首轮。此前版本写下、没有原请求的影子照旧按续跑入口的调用上下文续跑。
- **此前的行为**：续跑轮的执行请求由续跑入口的系统调用上下文现造：用户 `anonymous`、租户空、空间 `default`、
  非流式、没有消息（待修清单 N134）。本地智能体拿到的身份与客户端手动续接同一等待点时不同；原请求为流式时，
  续跑轮出错的对外文案落到非流式一支。
- **依据**：上游 `RemoteInvocationBatchCoordinator.recoverShadow` 经 `RemoteInvocationBatchMapper.continuationRequest`
  从影子里存的 `request`（`requestSnapshot`）恢复执行请求。
- **升级前要核的**：仓外自己实现端口 `RemoteBatchRunner` 的宿主，`run_batch` 需要接受新增的关键字参数
  `parent_request`（本轮执行请求，可为空）；不接受时编排层调用即报类型错误。要让自动续跑恢复原请求，实现须把它
  存进影子，并在 `waiting_member` 答 `ReadyBatchResume` 时经其 `request` 字段交回。

### 响应元数据提供者（Feat-Func-001b）

- **配置键**：`openjiuwen.service.extensions.response_metadata_provider.impl`
- **优先级**（已实测）：YAML 配置 < 环境变量 < 显式传入的提供者。显式 `None` 回落到配置；空串或空字典装配失败（启动报错）。
- **收尾钩子**：`on_request_done(session, request)`——在请求完成后调用，宿主负责复位上下文变量载体。经聚合入口的提前关闭收尾在调用方上下文、复位成立；消费方裸 break 且不显式关闭的仍由终结器另起任务，跨任务复位可能失败。**仅在 `on_session_ready` 已被调用后才会被调用；只实现取值和收尾钩子的提供者能通过装配，但收尾不会执行。**
- **观察者第三关键字参数**：`RemoteMemberCaller` 的 `on_remote_task_id` 观察者现在可选地接受第三个关键字参数 `member_agent_id`（委托目标标识）。旧的两参观察者（`(tool_call_id, remote_task_id)`）照常工作——调用器用 `inspect.signature` 判一次，不接受时按两参调用（该路径上回查拿不到委托目标）。
- **升级前要核的**：仓外自己实现标识观察者的宿主，确认签名兼容；仓外自己实现 `RemoteAgentClient` 的宿主，需新增 `get_task_payload(task_id)` 方法（回查远端任务完整结果）。

## 迭代 4：出站会话请求头与远端结果回查（2026-10-24）

### 出站会话请求头：缺省不再转发敏感头

- **本版行为**：远端委派出站时，入站请求头随会话上下文转发给远端，缺省模式 `sensitive-excluded`
  剔除 6 个敏感头——`authorization`、`cookie`、`set-cookie`、`x-api-key`、`proxy-authorization`、
  `x-csrf-token`（不分大小写），其余照转。会话快照本身不改，过滤只作用在每次出站读到的副本上。
- **此前的行为**：v0.1.1 把入站请求头全量转发给远端，含上面 6 个。
- **依据**：上游 Java 版 `/v1/query` 入口剔除的是同一组 6 个头；上游在入站剔除，本版在出站剔除，发给远端的结果相同。
- **配置项**：`openjiuwen.service.a2a.remote_invocation.session_headers`（权威写法 `session-headers`），
  取值 `sensitive-excluded`（缺省）、`none`（一个都不转），或宿主登记的模式名；见《配置参考》2.8b。
- **升级前要核的**：远端智能体依赖 `Authorization`、`Cookie` 等头透传（例如靠它们做下游鉴权）的部署，
  升级后这些头不再到达远端。要恢复 v0.1.1 的行为，用兼容补丁 `upgrade/legacy_compat_patch/session_headers.py`：
  在构建应用之前调用一次它的 `install()`，登记 `legacy-full` 模式，并把配置项设为该模式名。补丁缺省关，
  只导入不改变任何行为：

  ```python
  # 须在 create_a2a_app（或导入会在导入期建应用的参考宿主模块 deploy/host_app.py）之前执行
  from upgrade.legacy_compat_patch import session_headers as legacy_session_headers

  legacy_session_headers.install()
  ```

  ```yaml
  openjiuwen:
    service:
      a2a:
        remote_invocation:
          session_headers: legacy-full
  ```

  环境变量写法：`OPENJIUWEN__SERVICE__A2A__REMOTE_INVOCATION__SESSION_HEADERS=legacy-full`。
  配置了未登记的模式名，应用构建时即失败（E17，消息带属性路径 `a2a.remote-invocation.session-headers`），
  不会静默回落到缺省模式。`install()` 只能调一次，重复调用抛 `ValueError`（同名重复登记被拒）。
  恢复全量透传即把凭据类请求头交给远端，请确认远端在信任边界之内。

### 远端结果回查：自建 `RemoteBatchExecutor` 未注入回查时的边界

- **本版行为**：推送回调载荷超过承载上限时被收缩成只有任务标识与终态状态的形态；接收方认领到成员后，
  按收缩形态用该成员远端客户端的 GetTask 回查完整结果。经装配函数 `build_remote_batch_runner`
  （`build_remote_batch_runner_with_init` 同样经它）构造的执行器会注入回查回调（`fetch_task_payload`），无需额外配置。
- **边界**：收缩形态的判据是「`result.task` 只有 `id` 与终态 `status.state`、没有状态消息」。一个真实的
  最小完成载荷（`contextId` 为空、没有 artifacts、没有状态消息）经协议的缺省值省略后，与收缩形态无法区分。
  标准装配下它被当作收缩形态回查一次，取回等价载荷，只多一次往返；**自己构造 `RemoteBatchExecutor`
  且不传 `fetch_task_payload` 的宿主**，这类载荷会按未认领处理，该成员不会由这次回调落定。
- **升级前要核的**：仓外自己构造 `RemoteBatchExecutor` 的宿主，构造时传入 `fetch_task_payload`
  （签名 `(agent_id, task_id)`，返回回调载荷字典，回查失败时抛异常），或改用 `build_remote_batch_runner`。

### 会话重置清理 Task：开了认证的宿主要传调用上下文（2026-10-31）

- **本版行为**：`ServeOrchestrator.reset_conversation(conversation_id, *, call_context=None)` 在取消在途流、
  清理框架侧会话态之后，清掉该会话名下的父 Task 与影子 Task（照上游 `A2AEnabledServeOrchestrator.resetConversation`）。
  `call_context` 原样交给清理件，一次清理的列举、读影子、删除都用它。
- **属主分区限制**：Python SDK 的任务存储按调用上下文解析属主分区（`resolve_user_scope` 取 `user_name`）。
  不传 `call_context` 时清理件用未认证形态（空串属主）；开了认证的宿主，请求链路写入的 Task 在用户分区里，
  这时清理列到 0 条、记一条「未传调用上下文」告警，Task 留在存储里。Java 的 `resetConversation(String)`
  不带上下文，因为上游存储不按属主分区，这是 Python SDK 的结构性差异。
- **升级前要核的**：开了认证的宿主调 `reset_conversation` 时，传发起这次重置那个请求的 `ServerCallContext`。
  此前的版本重置不碰 Task 存储；只传会话标识的调用照旧可用。

### 总线信封校验：照上游现行校验器（2026-10-26）

- **本版行为**：入站信封的判定先后照上游 `BusEnvelopeValidator.validate`：信封缺失 → 事件类型 → 必填与超长
  → 租户 → 目标 → 截止 → 前视 → 载荷二选一 → 载荷大小；同一信封多处不合法时先判出的那一处决定原因码。
  不再校验请求侧 `schemaVersion`（上游 ISSUE-160 已删，上游请求信封没有这个字段），带什么值都不看。
  截止时刻缺失投 `*_FAILED`／`DEADLINE_EXCEEDED`（上游 `deadline == null` 一支）；信封不是映射时只确认、不发投影
  （`ENVELOPE_NULL`）。
- **此前的行为**：租户比对排最前（2026-09-27 起；此前 schema 主版本排最前），其次 schema 主版本、不受支持即 `INVALID_ENVELOPE`，再到事件类型；截止时刻缺失投
  `*_REJECTED`／`INVALID_ENVELOPE`。
- **升级前要核的**：构造 `BusSettings` 时传了 `schema_major` 的宿主，删掉这个参数——该字段已删，仍传会在构造时
  报 `TypeError`。靠 schema 主版本拒收新版本事件的调用方，这道拒收不再存在。
