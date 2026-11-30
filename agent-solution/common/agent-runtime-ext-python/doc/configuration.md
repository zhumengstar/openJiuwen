# 配置参考

面向**部署方**：本 runtime 的全部配置项、它们归谁管、以及不属于本 runtime 的那些。

本文只做归集，每一条的事实源在对应的 L2 详设（`internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/`），与详设冲突时以详设为准。

---

## 1. 配置归属

### 1.1 唯一命名空间

**本 runtime 的全部配置落在 `openjiuwen.service.*` 下，没有第二个命名空间。**

这与本平台 Java 版 runtime 同一体系——Java 侧的 `@ConfigurationProperties` 全部挂在同一前缀下，运维读一份配置能同时看懂两个 runtime。该约束由 `tools/config_namespace_guard.py` 守住，写进别的根键即阻断。

### 1.2 谁读配置

**SDK 自己不去找配置文件。** 本 runtime 嵌在宿主进程里，去哪找配置、读不读、读几份，是宿主的决定。宿主用 `ConfigLoader` 加载后把结果传进装配函数，或直接构造各组件的配置对象。

SDK 自己翻文件系统是一种未经宿主同意的默认行为，本设计不做。

### 1.3 环境变量

`ConfigLoader` 始终读环境变量，即使调用方没显式列它——部署方需要一个无需改调用代码就能覆盖任何字段的入口。

格式：`前缀__A__B=值` 对应字段路径 `a.b`。**层级分隔是双下划线**，因为字段名本身常含单下划线（`max_connections`），用单个会把它切成两层。

**请求头字典字段**（`otel.headers`、`VersatileConfig.headers_template`）照上游 Spring 宽松绑定：环境变量 `…__HEADERS__X_SCOPE_ORGID=b` 会把文件里的 `x-scope-orgid` 改成 `b`，同时多出一个键 `x.scope.orgid=b`（段内下划线换成点），两个都作为请求头发出；写成 `…__HEADERS__XSCOPEORGID=b` 则多出的键是 `xscopeorgid`。两种写法同时设时，文件里的键取后一种的值。没有配置文件、父配置段缺失或为空时，只生成派生键 `x.scope.orgid`；显式列出 ENV 来源与隐式读取环境变量的行为一致。只想保持文件中的单个键时，不用环境变量覆盖它。

**URL 具名变量不使用请求头规则**。`VersatileConfig.url_variables` 中 `PROJECT_ID` 绑定为 `project_id`，保留单下划线，以匹配 URL 模板的 `{project_id}`；不会变为 `project.id`。环境变量键仍统一转小写，模板占位名须使用对应的小写名字。`project_id` 与 `projectid` 是两个变量，分别用新旧前缀配置也会并存；只有字面同名时新前缀覆盖旧前缀。

**对象字典的条目名同样按字面识别**。例如 `extensions` 下的 `agent_handler` 与 `agenthandler` 是两个扩展点，不能在新旧前缀合并时相互覆盖；同名条目的新前缀值优先。条目内部的配置字段继续按字段规范名匹配，不套用请求头派生键规则。

前缀是 `OPENJIUWEN__SERVICE`，由文件命名空间 `openjiuwen.service` 推出：同一个配置项写文件叫 `openjiuwen.service.middleware.standalone.host`，写环境变量叫 `OPENJIUWEN__SERVICE__MIDDLEWARE__STANDALONE__HOST`，读者只记一套名字。旧前缀 `RUNTIME__*` 仍被读取并逐键告警指出新名字，两边都配时以新前缀为准。

可直接照抄的样例在 `deploy/.env.example`：第二部分列出参考宿主从环境变量读取的各段（生命周期、扩展点、凭据解密、状态缓存、技能中心），每一项都由判据核对能绑到配置字段并读回样例值；第一部分是参考宿主自己的旋钮（`RUNTIME_*`，单下划线，不是 runtime 配置项）；第三部分是从存量升级时每一项的去向。

> **已知误报**：参考宿主按段分别绑定（`RuntimeConfig`、状态缓存段、技能中心段各绑一次），**每一次绑定都会把不属于自己那一段的兄弟段报为「未声明的键，已忽略」**——绑 `RuntimeConfig` 时报 `middleware`、`skill_hub`，绑状态缓存段或技能中心段时反过来报 `lifecycle`、`concurrency` 等根下的其余段。它们实际由各自的段读取、取值生效，该告警不表示配置丢失。已登记待修。

---

## 2. 配置项全表

按配置段逐段列出。每段末尾标注它属哪个特性，展开说明去那份详设的 `§6 配置模型`。

### 2.1 `openjiuwen.service.lifecycle` — 生命周期

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `init_fail_fast` | `true` | 初始化失败时终止启动；设为 `false` 则降级启动 |
| `shutdown_timeout_s` | `30` | 关停宽限秒数 |

关停失败一律不中断回收。事实源：`Feat-Func-000b`。

### 2.2 `openjiuwen.service.extensions` — 扩展点装配

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `handler.impl` | `""` | 按名指定执行处理器实现；留空则按优先级自动选取 |
| `cache.impl` | `""` | 同上，缓存扩展点 |

**当前生产装配不消费本段**——配置读得到，但没有装配路径按它选实现（问题台账「配置段未接线」已登记待修），配了不生效。键名即扩展点名，与入口点分组名拼接。**部署中装了多个适配器包时建议显式指定**——自动选取虽有确定规则，但「装了什么」会随打包变化。事实源：`Feat-Func-000b`。

### 2.3 `openjiuwen.service.credential` — 凭据解密

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `decryptor` | `""` | 解密器实现指向；未装配时配置值原样返回 |

事实源：`Feat-Func-000b`。

### 2.4 `openjiuwen.service.adapter` — 适配器选取

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `name` | `""` | 按标识精确指定；留空则按优先级自动选取 |
| `allow-auto-select` | `true` | 设为 `false` 则发现到多实现直接启动失败 |

**一个实例只服务一个 Agent**，此处选一个，不是配一组。事实源：`Feat-Func-002b`。

### 2.5 `openjiuwen.service.middleware` — 状态缓存

**主形态是命名端点映射**（对齐上位规格 §3.2 与上游 `MiddlewareProperties.redis` / `Checkpointer.redisRef`）：连接参数写在 `redis.<ref>` 命名端点下，由 `checkpointer.redis-ref` 指定用哪个端点（默认 `default`）。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `checkpointer.redis-ref` | `default` | 指向 `redis.<ref>` 下的命名端点；未配置时用 `default`；指向不存在的端点即**装配失败**，不静默退回 |
| `checkpointer.ttl_seconds` | `604800` | 统一过期时间（7 天），Task 快照与回调配置同源。**所有写入一律带过期，无例外键**。属性名对齐上游 `checkpointer.ttl-seconds`；存量 `REDIS_SESSION_TTL` 经环境桥落到这里 |
| `redis.<ref>.type` | `standalone` | `standalone` 或 `cluster`；未配 type 但给了 host/port 时按 `standalone` 兼容解析 |
| `redis.<ref>.host` | 无默认 | `type=standalone` **必填**；缺失或空白即**装配失败**（命名端点**不默认 `localhost`**，对齐上游 `RedisConnectionAssembler.resolveEndpoint`）。`localhost` 默认只属旧扁平形态 `middleware.standalone.host` |
| `redis.<ref>.port` / `.database` / `.timeout-ms` | `6379` / `0` / `3000` | 单机连接参数（`type=standalone` 使用；`cluster` 忽略 host/port，非零 `database` 在集群下产生 ignored 诊断）。非正 port/timeout 与负 database 归一回默认 |
| `redis.<ref>.nodes` | — | 集群 seed 节点，`cluster` 必填，至少一个；每项须 `host:port` 格式（host 非空、port 为正整数，按最后一个冒号分割兼容 IPv6），非法项即**装配失败**；推荐多个以避免单点入口失效 |
| `redis.<ref>.encrypted-password` | 空 | 密文，由注入的 `CredentialDecryptor` 按 `REDIS_PASSWORD` 场景解密后连接；未注入即透传（明文） |
| `retry.max_attempts` / `.base_delay_s` / `.max_delay_s` | `3` / `0.05` / `1.0` | 韧性重试参数（`middleware.retry` 全局一份，不随端点分档） |

`cluster` 形态下 `database` 被忽略且有诊断提示。切换单机↔集群只改端点内的 `type` 与相应连接项。

**旧扁平形态仍受支持（兼容读取）**：早前的 `middleware.{endpoint_type, standalone.*, cluster.*}` 由本体兼容读取器归一到 `redis.default`；两形态并存时**映射优先**、扁平被忽略并告警。已 shipped 的宿主照旧模板配的扁平键无需改动即可继续启动；新部署用命名端点映射。

事实源：`Feat-Func-003b`，过期时间归属见 `Feat-Func-008b` 与 `Feat-Func-009b`。

### 2.5b `openjiuwen.service.runtime_db` — Task 快照的数据库档

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `runtime_db_enabled` | `false` | 关：Task 快照纯 Redis（默认形态）。开：快照落进「缓存 + 数据库」两层存储，Redis 失效后仍在库里 |
| `runtime_db_type` | 空 | `sqlite`／`postgres`／`gaussdb`，开启时必填 |
| `runtime_db_host` | 空 | 非 sqlite 形态必填 |
| `runtime_db_port` | 空 | 同上 |
| `runtime_db_name` | 空 | 库名 |
| `runtime_db_user` | 空 | 同上 |
| `runtime_db_password` | 空 | **不落配置文件**，由部署方经环境变量提供。配了真实凭据解密器时，本口令是**密文**，按**空串场景**解密（对标 Java 无 DB 场景、走 UNKNOWN，超前实现），解密器须返回**连接就绪明文**、系统不再对该明文二次解码——故**加密的是原始明文口令，不必先 URL 转义**。未配真实解密器（透传）时，本口令是存量按 URL 转义存放的明文，交驱动前做 URL 转义还原（与既有行为逐字一致）。一旦为凭据配了真实解密器，本口令与 Redis 口令一样都会被送去解密，明文部署须用透传解密器或把口令一并加密 |
| `runtime_db_sqlite_path` | 空 | sqlite 形态的文件路径 |

**字段名逐字取存量**（`runtime_db_*`），故属性路径读起来有一层重复（`runtime_db.runtime_db_enabled`）。这是刻意的：装配层按这些名字逐个取值，改名会让它读不到而静默退回默认档，且宿主从存量迁过来的 `.env` 也就此失效。

**两条来源都认**：本段可写在配置文件里，也可由存量的 `RUNTIME_DB_*` 环境变量给出——从存量升级的宿主把 `.env` 原样迁过来即生效。配置来源里显式写了的项以配置为准（写成默认值也算写了，例如 `runtime_db_enabled: false` 不会被 `RUNTIME_DB_ENABLED=true` 推翻），环境变量只补配置里没写的项。

**开启时宿主须挂初始化钩子**：取 `build_a2a_stores_with_init` 的第三个返回值，放进组合根的 `init_hooks`。这一档要在启动期连库建表；漏挂时存储在第一次使用时报可诊断的错，不会静默退化成不落库。

**已知限制**：本档下按会话列举任务返回空——存量同形。REST 绑定件的会话寻址因此退回进程内表。纯 Redis 档有会话索引，不受影响。

### 2.6 `openjiuwen.service.versatile` — 远端服务代理

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `url-template` | — | **必填**。远端入口地址。支持 `{conversation_id}`、`{agent_id}` 两个自动占位（后者取请求元数据 `agent_id`，没有时取 `url-variables` 里的同名值，都没有时为空串），以及 `url-variables` 里配置的具名占位。带转换符或格式说明的写法（`{agent_id!r}`、`{agent_id:>5}`）替换后残留花括号，最终请求失败（上游 Java `URI.create` 同样拒绝残留花括号）；字面花括号要写成 `{{`、`}}`（`http://h/{{agent_id}}/x` 得 `http://h/{agent_id}/x`），这一点与上游不同——上游字面替换会把 `{{agent_id}}` 里的 `{agent_id}` 也换掉；属性访问与下标（`{a.b}`、`{a[0]}`）、位置占位（`{0}`）按配置错误拒绝 |
| `url-variables` | `{}` | 地址模板里具名占位的取值 |
| `timeout-s` | `600` | 单次调用整体超时。远端工作流可能长时间运行，短超时会把正常长任务误判为失败 |
| `headers-template` | `Accept`、`stream` 两项 | 出站头模板，取自存量实际报文 |
| `forward-header-whitelist` | `[]` | **空即转发全部**，与存量语义一致 |
| `result-extraction.node-name` / `.node-type` | `answer` / `QA` | 从远端帧里取终答的定位 |
| `verify-tls` | `false` | **取存量默认以保对外兼容**，待验证环境确认远端使用正规 CA 后翻转 |
| `drop-sse-field-lines` | `false` | 非 JSON 行是否丢弃。默认透传，与存量一致 |

**本段的键名由权威接口表逐字规定**（含连字符命名）。事实源：`Feat-Func-002b`《远端服务代理》。

### 2.7 `openjiuwen.service.bus` — 总线消费

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `false` | 总开关。关闭时不订阅、不消费、不发布 |
| `tenant_id` / `service_id` | — | 租户与服务标识。开关打开时两者都必填，空白在装配期拒绝；一个实例只消费本租户的事件，别的租户一律拒收（与上游 Java 版一致） |
| `max_in_flight` | `32` | 并发消费上限 |
| `admission.capacity` | `4096` | 准入表容量 |
| `stream_reference.ttl_s` | `3600` | 流引用有效期 |

事实源：`Feat-Func-017b`。

### 2.8 `openjiuwen.service.remote` — 远端事件投影

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `projection.agent_event.enabled` | `true` | 是否投影远端 Agent 事件 |
| `projection.agent_event.local_agent_id` | `""` | 本地 Agent 标识，用于生产者标签 |

事实源：`Feat-Func-027b`。

### 2.8b `openjiuwen.service.a2a.remote_invocation` — 远端委派上限与开关

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `max_concurrency` | `16` | 并发预算：整个应用同时在跑的远端委派数上限，超出的委托进等待队列（取上游；v0.1.1 为 3，保留办法见升级手册）；零或负数拒绝启动 |
| `max_queue_size` | `256` | 整个应用等待发起的委托数上限（取上游）。队列已满的委托当场判失败、类别 `REMOTE_OVERLOADED`，不发起；`0` 即不排队，超出并发预算的委托直接判过载；负数拒绝启动 |
| `queue_timeout_seconds` | `30` | 排队等待超时秒数（取上游）。入队后这么久还没轮到发起的委托判失败、类别 `REMOTE_OVERLOADED`；必须为正数，零或负数拒绝启动 |
| `max_call_depth` | `3` | 下游再发起下游调用的层数上限（取存量默认；上游无此项）；零或负数拒绝启动 |
| `cancel_on_failure` | `true` | 失败终态是否向远端传播取消（我方自补的出站动作，可独立关掉） |
| `session_headers` | `sensitive-excluded` | 远端委派出站时，入站请求头随会话上下文转发给远端的范围。`sensitive-excluded` 剔除 6 个敏感头（`authorization`、`cookie`、`set-cookie`、`x-api-key`、`proxy-authorization`、`x-csrf-token`，不分大小写），其余照转；`none` 一个都不转；其他取值须由宿主在构建应用之前经 `register_session_header_mode(name, forward)` 登记，未登记的取值启动失败（E17，消息带属性路径 `a2a.remote-invocation.session-headers`）。**v0.1.1 全量转发**，要恢复用兼容补丁 `upgrade/legacy_compat_patch/session_headers.py` 登记的 `legacy-full`，见升级手册「出站会话请求头」一节 |

段名对齐上游 `openjiuwen.service.a2a.remote-invocation.*`，键名按宽松绑定，权威写法 `max-queue-size`、`queue-timeout-seconds`、`session-headers` 与上表的下划线写法等价。`session_headers` 的排除名单与上游 Java 版 `/v1/query` 入口剔除的是同一组 6 个头：上游在入站时剔除，本版在出站时按模式过滤、会话快照本身不改，发给远端的结果相同。显式传给 `build_remote_batch_runner` 的形参优先于本段，显式传入的值恰好等于默认值时同样优先；宿主经 `build_remote_coordinator` 装配时，在 `RemoteAgentConfig` 上显式设的 `cancel_on_failure` 也优先于本段，不设（`None`）时取本段。存量 `MAX_CALL_DEPTH` 在本段没写 `max_call_depth` 时由参考宿主（`deploy/host_app.py`，兼容入口的默认宿主即它）经环境桥补上，写了即以本段为准；自带宿主不读它。存量 `MAX_CONCURRENT_SUB_AGENTS` 不承接（存量按一次派发截取、本版是整个应用共享的预算加队列，语义不同），设了会告警，要限并发请配本段 `max_concurrency`。

两个过载情形的失败文案逐字取上游：队列已满为 `Remote invocation queue is full`，排队超时为 `Remote invocation queue wait timed out`。**并发预算与队列由同一个应用的所有派发共享**（照上游进程级的 `RemoteInvocationDispatcher`，待修清单 B29）：并发的两个会话各派发一批，两批合计同时在跑的不超过预算、排队的合计不超过队列上限。与 v0.1.1「截取前 N 个、其余静默跳过」的差异见 `upgrade/UPGRADE-GUIDE.md`。事实源：`Feat-Func-004b` §6.2；默认值裁定见问题台账 P2-04b。

### 2.8c `openjiuwen.service.concurrency` — 任务级并发上限

**这一段写没写本身就是开关**——它与其余各段不同，请先看下表再看配置项：

| 配置文件里 | 特性状态 | 行为 |
|---|---|---|
| **没有 `concurrency` 段**（默认） | **不激活** | 与升级前**完全一致**：准入闸与活跃任务跟踪器都不构造，A2A 准入中间件不挂载，热路径一次 Redis 往返都不发生。`GET /v1/current_active_tasks` 回 `{"maxConcurrentTasks": -1, "currentActiveTasks": 0, "tasks": []}` |
| 写了 `max_concurrent_tasks: -1` | 激活，不限流 | 不设准入闸，请求一律直接放行；**活跃任务跟踪照常**，该接口返回实际在跑的任务 |
| 写了 `max_concurrent_tasks: N`（N 为正整数） | 激活，限流 | 整实例最多 N 个任务同时在跑 |
| 写了 `max_concurrent_tasks: 0` | 激活，零容量排空 | 任务创建请求全部拒绝（503）、不创建任务；只读查询（如活跃任务查询）照常 |
| 写了 `max_concurrent_tasks: -2` 及以下 | **启动失败** | 低于 `-1` 的取值没有语义；合法值有 `-1`（不限制）、`0`（零容量排空）与正整数 |

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `max_concurrent_tasks` | `-1`（**仅在本段被写出来时才谈得上默认值**） | 整实例同时执行的任务数上限。`-1` 即不限制；正整数 N 即最多 N 个任务同时在跑，超出的任务创建请求直接回 503、不创建任务、不占额度。`0` 是零容量排空（任务创建全拒、不建任务，只读查询照常）；`-2` 及以下没有语义，装配期即报错（合法值有 `-1`、`0` 与正整数），不静默当成 `-1` |

段名与属性名对齐上游 `openjiuwen.service.concurrency.max-concurrent-tasks`（上游由 `ConcurrencyProperties` 承载）。

**为什么「不写这一段」与「写 `-1`」不是一回事**：上游有两个彼此独立的开关——ext 模块是否加载、`max-concurrent-tasks` 配了多少。上游详设 §2.3 异常响应表把「ext 模块未加载 → 200、空列表」与「`max-concurrent-tasks` = -1 → `currentActiveTasks` 仍返回实际数」写成两行不同的条目，后者的前提是 ext 已加载；§1.5 升级路径更写着「可分两步激活：第一步升级依赖，行为不变；第二步配置 `max-concurrent-tasks`」。本 runtime 没有「ext 模块是否加载」这个信号，**本段写没写就是它的对等物**。

代价上也不该默认打开：上游的活跃任务跟踪落在进程内的并发哈希表，近乎零成本；本 runtime 外置到 Redis，每个创建任务的请求多两次往返。做成「配了 Redis 就自动开」会让一个配置一个字没动的部署凭空多付这笔开销。

**与 `a2a.remote_invocation.max_concurrency`（上一段）不是一回事，别配混**：后者控制的是「一个**已经被准入**的任务内部，扇出多个远端委托时最多几个同时在跑」；本段的准入闸在更前面，控制的是「要不要让一个**新任务**进门」。两者的生效点、失败模式、配置项都不同。

**激活本段必须同时配好 `openjiuwen.service.middleware` 段**：并发计数器外置在 Redis，不落进程内存——`FASTAPI_WORKERS` 是真实生效的多 worker 部署参数，进程内计数器在多 worker 下互相看不见对方占用，上限会静默退化成「每 worker 各自一个上限」。写了本段却没配共享存储时：**上限合法**（`-1` 或正整数）则启动期打一条告警且本段不生效（不阻止启动）；**上限不合法**（`0` 或 `-2` 及以下）则启动失败——校验不受有无共享存储影响。整段没写时静默，不告警。

事实源：`Feat-DFX-002b`。

### 2.9 `openjiuwen.service.skill-hub` — 技能中心

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `false` | **总开关，默认关闭**——不配置时整条链路不装配，runtime 行为与没有本特性时逐字相同 |
| `endpoint` | — | 技能中心地址 |
| `auth_type` / `encrypted_token` | `bearer` / `${SKILLHUB_TOKEN_ENCRYPTED:}` | 认证方式与密文令牌 |
| `local_dir` | `/var/lib/agent-runtime/skills` | 技能包落盘目录 |
| `provider` | `""` | 自定义提供方实现指向 |
| `fetch.concurrency` / `.page_size` | `4` / `200` | 拉取并发与分页 |
| `fetch.connect_timeout_s` / `.request_timeout_s` / `.download_timeout_s` | `10.0` / `30.0` / `600.0` | 三档超时 |
| `fetch.max_extracted_bytes` | `536870912` | 解包体积上限（512 MiB） |
| `retry.max_attempts` / `.initial_delay_s` / `.period_s` | `120` / `5.0` / `30.0` | 后台重试参数 |

事实源：`Feat-Func-005b`。

### 2.10 `openjiuwen.service.state_store` — 存量兼容状态存储

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `false` | 未使能时不构造存储、不连数据库 |
| `backend` | `sqlite` | `sqlite` 或 `gaussdb` |
| `table_name` | `runtime_kv_state` | 表名 |
| `default_ttl_seconds` | `604800` | 默认过期 |
| `cache_key_prefix` | `runtime` | 键前缀 |
| `dsn` | `""` | 由部署方提供；**口令不落配置文件** |

本段服务于存量兼容外观，不是交付面。事实源：`L2-legacy-internal-api-compat.md`。

### 2.11 `openjiuwen.service.guardrail` — 工具安全护栏

**整段不写即未启用**，与没有本特性时行为相同；写了但 `enabled: false` 同样不创建任何护栏组件。

**本段是严格段**：任何一层出现未声明的键，或下表的取值、必填项、前提不满足，**启动失败**（`ConfigError`，消息带键路径，如 `guardrail.defaluts`），不告警放行。严格段只有本段与托管实例段 `a2a.agents.<注册标识>`，其余未标严格段的配置段遇未知键只告警（见 1.3 节末的已知误报）。护栏配置拼错等于没配，静默放行即安全缺口。

| 配置项 | 默认值 | 说明 |
|---|---|---|
| `enabled` | `false` | 总开关。为真才创建护栏组件、安装到智能体；启用时宿主须向 REST 入口注入任务存储（受理确认要用），未注入启动失败 |
| `allowed-tools` | 空 | 工具白名单；空表示不设限，非空时清单外的工具调用一律拒绝。**只能由配置文件提供**：环境变量无法表达列表，用环境变量给它会启动失败；分层合并时整体替换 |
| `defaults` | 不设（按请求确认处理） | 未命中任何工具级基线或规则时的默认动作：`allow`、`ask`、`deny` |
| `tools` | 空 | 工具级基线，`<工具名>: allow/ask/deny` |
| `rules` | 空 | 命令级规则，键即规则标识，只作用于 shell 类工具。每条必须有 `pattern`、`action`（`allow`/`ask`/`deny`）、`tools`（只能列 shell 类工具名）；`pattern` 以 `re:` 开头时按正则匹配，正则编译不过启动失败 |
| `file-guard` | 空 | 路径级读写动作，键是自取的标签，每条写 `path`（绝对路径，不能只有根、不能以 `~`/`$` 开头、不能是通配）与 `read`、`write`（`allow`/`ask`/`deny`，不写取 `defaults`）。需当前框架带路径防护模块，且须同时配 `workspace-root`，否则启动失败 |
| `workspace-root` | 无 | 路径防护的工作区根；`file-guard` 非空时必填 |

**shell 类工具名按一族处理，写任一个等于写全部**：`bash`、`exec_command`、`execute_cmd`、`mcp_exec_command`、`create_terminal` 五个名字，在 `allowed-tools`、`tools`、`rules.<标识>.tools` 里出现任一个，都按整族生效。所以 `allowed-tools: [bash]` 同时放行另外四个（含智能体自带的 `execute_cmd`），`tools.bash: deny` 同时拒绝这五个名字。这是有意的：智能体可以换一个 shell 工具名执行同一条命令，按名字逐个配置会留下绕过口。不想放行任何 shell 工具，就不要在白名单里写其中任何一个。名字的归属：`bash`、`mcp_exec_command`、`create_terminal` 三个与上游 Java 版白名单折叠为同一判定的三个名字相同；`exec_command`（框架自带的别名）与 `execute_cmd`（智能体自带的 shell 工具）是本版另行并入的。

**`deny` 规则的通配符不是「任意字符」**：不带 `re:` 的模式串里，`*` 与 `?` 只匹配受限字符类，`rm *` 对含非 ASCII、`=`、`,`、`@`、`+`、`~` 等字符的参数不命中，落到默认动作；这类规则启动时记一条警告并点名规则标识。要穷尽危险写法的拒绝规则请用 `re:` 前缀写正则。

审计落地经扩展点 `extensions.guardrail_audit_sink.impl` 覆盖，不配用缺省落地。配置改动需重启生效，不支持热更新。完整示例见详设 §6.1。事实源：`Feat-DFX-003b`。

---

## 3. 不属于本 runtime 的配置

以下配置**不由本 runtime 定义、不由本 runtime 读取**，写在这里是为了让部署方知道该去哪调：

| 配置 | 归谁 |
|---|---|
| 模型端点、密钥、推理参数 | 宿主的 Agent 框架 |
| 日志级别与输出目标 | 宿主的日志设施 |
| 服务监听地址与端口、进程数 | 宿主的 ASGI 服务器 |
| 部署编排、容器资源、副本数 | 平台 |
| DeepAgent Todolist 的 Redis 键过期 | 外部 Redis 连接池或运维侧统一管理（上位规格明写 runtime 不自行设置） |

---

## 4. 相关文档

- 《入口与数据契约》`doc/entrypoints-and-contracts.md`
- 《集成指南》`doc/guides/getting-started.md`
- 各特性详设的 `§6 配置模型`
