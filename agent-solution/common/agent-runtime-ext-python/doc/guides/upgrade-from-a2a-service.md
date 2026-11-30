# 从 a2a_service 升级到本版

面向**部署方**：手里有一套跑着的 `applications/a2a_service`，要换成本版 runtime。

本文只做归集，每一条的事实源在 `internal/operate/ENV-MAPPING-FROM-A2A-SERVICE.md` 与对应的 L2 详设，冲突时以详设为准。

**本文只支持一个存量版本**：发行版 `v0.1.1`（`openJiuwen/agent-runtime` tag `v0.1.1`
= `04e801492a2f`）。更早的 `v0.1.0`／`v0.1.0.post1` 未做对齐。
升级前先核对：在存量仓库根执行 `git rev-parse HEAD`，或看 `pip show` 里装的是哪一版。

---

## 1. 三步走

```bash
# ① 装本版
pip install -e .
#    **共享 venv 上要当心**：若这个 Python 环境同时被别的工程用着，
#    `-e` 会把该环境里同名包的可编辑安装指向改到本目录。确认没有别人在用，
#    或者改用独立 venv。

# ①' 加载你的 .env——**含空格的值必须带引号**（如 APP_NAME="A2A Service"）
#    不加引号时 shell 把值的后半截当命令执行，**该变量被静默设成空串、
#    而这一步的退出码仍是 0**——服务照常起来，只是那一项配置没生效。
#
#    **JSON 字面量同样会被剥坏**：值里带双引号的项（如 DPA_MEMORY_VARIABLES_JSON、
#    PLANNING_AGENT_MODEL_EXTRA_HEADERS）用 `set -a; . file` 加载时，
#    内层引号会被 shell 吃掉。这类值要整条用单引号包起来。
#    **只有对应功能开关打开时才暴露**，平时看不出来。
#
#    监听端口取自 FASTAPI_PORT（兼容入口此刻扮演宿主，见第 2.2 节的说明）。
#    照抄这一段，不要手写 export：
set -a; . ./deploy/.env; set +a

# ② 启动命令只改模块名
#    存量：python main.py
#
#    **PYTHONPATH 要包含三段**：仓根、deploy/、以及你的 Agent 落位目录。
#      - 仓根：选装补丁时要它（upgrade/ 不在发行包内）
#      - deploy/：参考宿主模块 host_app 在这里，不随发行包走
#                 漏掉的表现是 ModuleNotFoundError: No module named 'host_app'
#      - Agent 落位目录：兼容入口按存量导入名 agents.EDPAgent 装载你的 Agent
#                        漏掉的表现是 ModuleNotFoundError: No module named 'agents'
#
#    **$(pwd) 必须是本包根，不能在你自己的 a2a_service 目录下执行这条命令**——
#    那样 $(pwd) 会指到存量目录，PYTHONPATH 上排在前面，Python 可能加载到
#    另一份 agent_runtime 副本。**这种情况不报错，只是跑的不是你以为的那一份。**
#    起服务后核一次：python -c "import agent_runtime; print(agent_runtime.__file__)"
PYTHONPATH="$(pwd):$(pwd)/deploy" python -m agent_runtime.bootstrap.legacy_compat

# ③ 看启动日志里的告警——它们说明哪几项配置不生效
```

`.env` 原样保留，两份配置文件原样保留，**你的 Agent 代码原位不动**。
**但依赖不是原样**——见下一节。

## 1.5 先升依赖：这一步不能省

存量 `a2a_service` 自己的 `pyproject.toml` 没有声明 `openjiuwen`，但**它装载的 EDPAgent
依赖它**（`agents/EDPAgent/agent.py` 从 `openjiuwen.core.single_agent.interrupt.state`
取 `INTERRUPTION_KEY`）。v0.1.1 同仓其它应用声明的是 `openjiuwen>=0.1.9` 与 `==0.1.10`，
而本版 runtime 要求 **`openjiuwen>=0.1.16,<0.1.18`**——它用到该包的 12 个模块面
（runner、workflow、rail、react_agent、agent_card、foundation.tool/llm、session.stream 等），
不是边缘依赖。上界是实测得出的：0.1.18 起该包在小版本里改过对外行为，适配完成后放开。

同时要求 **`filelock>=3.25,<4`**。它是 `openjiuwen` 的传递依赖，`openjiuwen` 自己只声明了下界；
filelock 4 与 `openjiuwen` 的文件读写锁冲突，技能安装会失败。你的环境若已钉了 filelock 4.x，
安装本版 runtime 时解析器会在这一条上报冲突——按本条降到 3.x 即可。

**所以升级本版 runtime 必然连带升级 `openjiuwen`。** 这一点此前本文没写，是缺口。

对你的 Agent 意味着什么——**这一步的风险比换 runtime 本身大**：

v0.1.1 自带的 EDPAgent 对 `openjiuwen` 是**深度依赖**：实测递归扫描其源码，
用到 **34 个不同模块路径、共 71 处 import**，覆盖面包括

| 类别 | 模块路径（举其要者） |
|---|---|
| 核心 | `core.foundation.tool`（11 处）、`core.runner`、`core.session.agent`、`core.single_agent.rail.base` |
| 中断续接 | `harness.rails.interrupt.interrupt_base`、`core.single_agent.interrupt.{state,response}` |
| **外部集成** | `extensions.store.db.gauss_db_store`（GaussDB）、`extensions.store.kv.redis_store`（Redis）、`extensions.store.vector.es_vector_store`（ES）、`extensions.checkpointer.redis`、`extensions.tracer_otel`（OTel） |
| 其它 | `core.memory.long_term_memory`、`core.context_engine`、`extensions.sys_operation.sandbox` |

**要点：你的 Agent 与外部系统（数据库、缓存、向量库、可观测）的集成，
全都是经 `openjiuwen` 的 `extensions` 走的。** 升 `openjiuwen` 等于同时动了这些集成面。

所以升级前**必须**逐项核对：

1. 上表这些模块在目标版本（`>=0.1.16,<0.1.18`）上是否都还在、签名是否兼容
2. 跑一遍你自己的**中断续接**场景（`ask_user` 发问 → 用户回复 → 续轮恢复）
3. 跑一遍你用到的**每一个集成面**：GaussDB 记忆库读写、Redis 检查点、ES 检索、OTel 上报
4. 如果你的 Agent 不是 v0.1.1 自带的那个 EDPAgent，按同样方法扫一遍它自己的 `openjiuwen` 依赖面

> **本文不替你断言这些面在新版上都没变。** 已核实的只有一条：
> `core.single_agent.interrupt.state` 的 `INTERRUPTION_KEY` 在 `0.1.17.post1` 上仍在、
> 取值 `'__react_agent_interruption__'`。其余 33 个模块面**未逐一核对**。

`.env` 原样保留，两份配置文件原样保留，**你的 Agent 代码原位不动**。**改的只有启动命令那一行。**

起来的是你的 Agent：兼容入口默认按存量的导入名 `agents.EDPAgent` 装载它（与存量 `app.py` 的
`from agents.EDPAgent import initialize` 同一导入名、同一落位 `applications/a2a_service/agents/EDPAgent/`），
启动阶段调一次 `initialize()`，每次请求以存量执行器相同的实参调 `agent_stream(query=, conv_id=, cascade_result=, context=)`。
细节与两种接入方式见《EDPAgent 在本版上的部署》`doc/guides/deploy-edpagent.md`。

存量 `.env.example` 每一项的去向也以可直接比对的形式列在 `deploy/.env.example` 第三部分：分组与本文第 2 节一致，取值逐字取自存量出厂值，两者都由判据核对。

这一条由两条部署级端到端验证守着：`run-legacy-env-parity.sh` 拿存量 `.env.example` 原样起本版，验它起得来、能对外服务、且告警分界正确；`run-legacy-edpagent.sh` 以同样的环境起**真 EDPAgent**，验同步与流式请求真的由它应答（需模型凭据与 Redis）。

---

## 1.55 这两份配置文件**没有**也能起

存量 v0.1.1 的 `a2a_service` 目录下**本来就没有** `channels.yaml`，`orchestrator/config/route_config.yaml` 也没有——
这两份只出现在未发行的开发版目录里，v0.1.1 的部署资产只有 `.env` 与 `python main.py`。不必为此去造一份：

| 文件 | 不提供时的行为 |
|---|---|
| `channels.yaml` | **不影响**。本版运行路径不读这份文件；存量名 `channels.registry` 的兼容外观（`AdapterRegistry.from_config`）受理同一格式的字典，由调用方传入，不自行读盘 |
| `route_config.yaml` | **返回默认配置，不报错**（见 `route_config_loader` 的 `load`），按默认档路由 |

入口路径模板不由这两份文件决定——本版把它固定为存量默认的那一条
（`/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}`，加 `/cancel` 是取消端点）。
**不满足这个五段形状的 `/v1/…` 路径一律 404**，与存量一致。

## 1.6 要限流／心跳补丁，加一个环境变量

存量有入口限流，本版 runtime 本体按职责划分不含它（见本文倒数第二节）。
装补丁**不需要改启动方式**，在上面那条命令上加一个环境变量即可：

```bash
# 只要限流（对齐存量行为）
RUNTIME_LEGACY_PATCHES=rate_limit \
PYTHONPATH="$(pwd):$(pwd)/deploy" python -m agent_runtime.bootstrap.legacy_compat

# 限流 + 心跳（心跳是新增行为，先读 upgrade/UPGRADE-GUIDE.md 的说明再决定）
RUNTIME_LEGACY_PATCHES=rate_limit,heartbeat \
PYTHONPATH="$(pwd):$(pwd)/deploy" python -m agent_runtime.bootstrap.legacy_compat
```

- **不设这个变量就一个补丁都不装**，与「不装就完全不生效」的职责划分一致。
- 限流的 Redis 连接与四项阈值**取存量那套环境变量**
  （`REDIS_HOST`／`REDIS_PORT`／`REDIS_DB`／`REDIS_PASSWORD`、
  `RATE_LIMIT_MAX_REQUESTS`／`RATE_LIMIT_WINDOW_SECONDS`／
  `GLOBAL_RATE_LIMIT_MAX_REQUESTS`／`GLOBAL_RATE_LIMIT_WINDOW_SECONDS`），
  你的 `.env` 原样保留即可，不必为补丁另配一套。
- 取不到 `REDIS_HOST` 时限流**按存量语义 fail-open**（不限流），与存量
  「Redis 未配置时放行」同构——**所以要确认你的 `.env` 里 Redis 项是齐的**，
  否则会出现「装了补丁但一律放行」。
- 包裹顺序由入口固定为「限流在最外层」，与存量拓扑同构，不需要你操心。

> **验证**：同一个 `conversation_id` 在窗口内**并发**打两次（不是串行），
> 第二次应返回 429。串行打很可能两次都是 200——限流键带 TTL、过期即清。

## 1.7 暂时没有真实 Agent 时怎么先验 runtime

设 `RUNTIME_BACKEND=fixture`，兼容入口会改用参考宿主的内建后端、不装载宿主 Agent。
这条路径用于「先确认 runtime 本体与部署配置对不对」。

**它覆盖什么、不覆盖什么**（按能不能拿它当验收依据分，不按「是不是 Agent 相关」分）：

| 能用 fixture 验 | 不能用 fixture 验 |
|---|---|
| 路由与方法（404／405 分界、取消端点） | 应答内容与 Agent 业务逻辑 |
| 执行前的错误信封（415、400） | 中断续接（`ask_user` 等待与恢复） |
| 限流补丁的拒绝形态与 Redis 键面 | 会话与任务的 Redis 键面（不经过持久化链路） |
| 心跳补丁能否装载、非心跳帧是否被改写 | 心跳帧的注入时序（要 Agent 先发 `initial` 帧） |
| `stream` 缺省值、Content-Type | 南向出向报文（不触达出向客户端） |

**一处要特别说明**：请求体的 query 提取（顶层 `query` 不被识别、只认
`input.query` 与 `custom_data.inputs.query`）虽然是运行时自己的解析逻辑、
不属于 Agent 业务，但**fixture 后端不消费提取出来的值**，两种写法拿到同一段固定应答
——所以这一条也验不了，要留到接上真实 Agent 之后。

## 2. 你的配置去了哪

存量 `.env.example` 共 130 行，但**其中 82 项 `a2a_service` 自己并不读**——`DPA_MEMORY_*`、`PLANNING_AGENT_MODEL_*`、`LLM_*`、`MCP_*`、`OTEL_*` 这些属宿主 Agent 与可观测设施，**与换不换 runtime 无关，原样保留即可**。

真正被 `a2a_service` 承接的是 49 项，去向如下。

### 2.1 直接生效（18 项）

Redis 连接与过期、远端代理地址与超时、数据库连接、委派深度上限——**这些不用改，本版按同名变量读**。

委派深度上限 `MAX_CALL_DEPTH` 有两个前提：经参考宿主 `deploy/host_app.py` 起服务（兼容入口的默认宿主即它），且本版配置没写 `openjiuwen.service.a2a.remote_invocation.max_call_depth`——写了（哪怕写的就是默认值 3）以本版配置为准，自带宿主不读它。取值 0 或负数本版拒绝启动（v0.1.1 下它会让所有委派被跳过）；不想发起远端委派就不配远端端点。详见 `upgrade/UPGRADE-GUIDE.md`「存量环境变量 `MAX_CALL_DEPTH` 与 `MAX_CONCURRENT_SUB_AGENTS`」一节。

四项形态有变化，升级时要处理：

| 变量 | 变化 | 你要做什么 |
|---|---|---|
| `REDIS_PASSWORD` | 存量收明文，本版收密文 | **口令要先加密**，经解密接缝填充 |
| `RUNTIME_DB_*` 八项 | 两处消费：**Task 快照的数据库档**按 `runtime_db_*` 逐项取值（形态与存量相同）；存量兼容外观那条链按 backend 拼成一个连接串 | **不用改**——`RUNTIME_DB_ENABLED=true` 直接把 Task 快照切到数据库档，与存量同一行为；连接分项两处各按各自形态读 |
| `VERSATILE_ADAPTER_URL` | 存量给固定地址，本版给模板 | **不用改**——无占位时模板渲染恒等 |
| `VERSATILE_ADAPTER_TIMEOUT` | 存量默认 57，本版默认 600 | 你显式配了就按你的；没配则用本版默认 |

### 2.2 归宿主，本版不读（17 项）

这些配置**不是本版丢了功能，是它们本来就不属于 runtime**：

| 变量 | 归谁 | 依据 |
|---|---|---|
| `FASTAPI_HOST` / `PORT` / `DEBUG` / `WORKERS` | 你的 ASGI 服务器 | 权威 L1「HTTP server 的端口、TLS、反向代理、鉴权入口和网络策略由宿主应用或部署环境负责」 |
| `LOG_*` 五项、`JIUWEN_LOG_*` 四项 | 你的日志设施 | 本版用标准库 logging 且**不配置 root logger**——配置权是宿主的 |
| `HEARTBEAT_INTERVAL_SECONDS` / `TIMEOUT_SECONDS` | 你的接入层 | 宿主义务 H-SERVE-6 是 **MUST**：「应用层保活帧由宿主接入层产出——runtime **不产** heartbeat 帧。心跳属连接层关注点，谁持有连接谁负责保活」 |
| `RATE_LIMIT_*` / `GLOBAL_RATE_LIMIT_*` 四项 | 你的应用 | 宿主义务 H-SERVE-1 是 **MUST**：「限流由宿主应用治理，runtime 不提供限流」 |

**兼容入口读到这些不会告警**——它们本来就不该 runtime 管，为它们告警会把真问题淹掉。

**心跳与限流要你自己补**：前者在你的接入层产保活帧，后者在你的应用或网关做。存量把这两件放在 `a2a_service` 里，本版按职责划分把它们还给宿主。

### 2.3 归宿主 Agent（8 项）

`DPA_AGENT_ID`、`SUB_AGENT_TIMEOUT_SECONDS`、`MAX_PARALLEL_WORKFLOWS_PER_AGENT`、`WORKFLOW_TIMEOUT_SECONDS`、`AES_MASTER_KEY`、`ACTIVE_SCENARIO`、`SANDBOX_URL`、`SKILL_TARGET_PATH`。

**原样保留**，它们随你的 Agent 走。

### 2.4 本版不承接，建议从 `.env` 删掉（6 项）

`MAX_CONCURRENT_SUB_AGENTS`、`BOOTSTRAP_COORDINATION_ENABLED`、`BOOTSTRAP_LOCK_NAME`、`BOOTSTRAP_LOCK_TTL_SEC`、`BOOTSTRAP_WAIT_TIMEOUT_SEC`、`BOOTSTRAP_POLL_INTERVAL_SEC`。

**设置了会打可见告警。**

**`MAX_CONCURRENT_SUB_AGENTS` 不转写**：存量按一次派发截取前 N 个、其余跳过；本版是整个应用共享的远端委派并发预算加等待队列（默认 16），同一个数在两边不是同一件事——把存量 `.env.example` 里的 3 转写过来，会把全部会话合计的并发压到 3。要限并发请配本版 `openjiuwen.service.a2a.remote-invocation.max-concurrency`（环境变量 `OPENJIUWEN__SERVICE__A2A__REMOTE_INVOCATION__MAX_CONCURRENCY`）。

`BOOTSTRAP_*` 五项不承接的理由是四条实测事实：

- **临界区是空的**——存量的 `_run_global_bootstrap_once()` 函数体只有一行日志「LEADER 全局 bootstrap 无额外任务」
- **锁在真初始化之前就释放**——释放锁与 `await initialize()` 之间隔着几十行，所有副本仍并发跑初始化
- **出厂关闭但代码默认开**——`.env.example` 里是 `False`，而 `config.py` 的默认值是 `True`；不放 `.env` 直接跑，它是开的
- **开着会多一条失败路径**——等待超时 300 秒，follower 等不到就抛异常让启动失败，而其健康端点恒返回 healthy，探针看不出来

**承接的是缺陷不是能力。** 搬过来换不到任何行为，却要一起搬进脑裂窗口与一条启动失败路径。

若你确实需要跨副本的一次性初始化，用**部署编排层**的手段——容器编排的一次性任务或初始化容器，而不是在 runtime 里做。

---

## 3. 两份配置文件

| 文件 | 本版怎么读 |
|---|---|
| `channels.yaml` | 运行路径不读；同一格式的字典由 `agent_runtime/application/legacy_routing/channel_registry.py` 的 `AdapterRegistry.from_config` 受理，调用方传入 |
| `orchestrator/config/route_config.yaml` | `agent_runtime/bootstrap/legacy_compat/route_config_loader.py` |

**放在原来的位置即可。**

### 还有一份：要让 Task 状态与存量共享，得给 runtime 的配置文件

存量把 Task 与会话状态都写进 Redis，键是 `session:{conv}:a2a_task_id` 与
`a2a:task:{uuid}`。本版的 Task 存储**由配置文件装配**，不读 `.env`：

```bash
OPENJIUWEN__SERVICE__CONFIG_FILE=/你的路径/runtime.yaml \
RUNTIME_LEGACY_PATCHES=rate_limit \
PYTHONPATH="$(pwd):$(pwd)/deploy:$(pwd)/你的Agent目录" \
python -m agent_runtime.bootstrap.legacy_compat
```

`runtime.yaml` 的最小内容（与你 `.env` 里的 Redis 指向同一个实例）：

```yaml
openjiuwen:
  service:
    middleware:
      endpoint_type: standalone
      standalone:
        host: 127.0.0.1
        port: 6379
        database: 0
      checkpointer:
        # 对应存量 .env 的 REDIS_SESSION_TTL（秒）。
        # **这一档不读 REDIS_SESSION_TTL**，要在这里写一遍，
        # 否则 Task 快照按默认过期时间写入。
        ttl_seconds: 180
```

> **结构要照抄**：顶层是 `endpoint_type` + `standalone` 两个同级项，
> 不是 `redis.default.*`。写错结构不会报错，只是配置不生效、
> Task 存储静默退回进程内实现。

**不给这份文件会怎样**：Task 存储退回进程内实现，`session:{conv}:a2a_task_id` 与
`a2a:task:{uuid}` 两个键**不写**，续接状态与标准协议入口不共享。单进程、
不与存量混部时这不影响功能；**灰度期两侧并存、要看见同一批键时必须给**。

（会话上下文那一侧不需要这份文件——兼容入口会从你 `.env` 的 `REDIS_*` 自动推导，
`session:{conv}:request` 照常写入。Redis 口令为密文时仍需显式给 `RUNTIME_REDIS_URL`。）

一处限制：存量的 `routes` 是列表，而本版当前**只支持一个自定义 REST 路径模板**。配了多条时取 `default_route_key` 指名的那条（没指名则取第一条），**并打告警**——不会静默丢弃。

---

## 4. 调用方要不要改

**不用。** 本版对外形态与存量逐字节兼容，兼容面逐项登记在 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/COMPAT-SURFACE-INVENTORY.md`，八个维度各有判据：

| 维度 | 覆盖什么 |
|---|---|
| 入口面 | 端点路径与方法 |
| 事件类型面 | 北向 SSE 的事件名集合 |
| 响应信封面 | 字段集与键序 |
| HTTP 错误面 | 状态码与错误体形态 |
| 南向出向面 | 远端看我方的报文 |
| 共享存储键面 | 键名与值格式 |
| 远端通信对外行为 | 委派与投影 |
| **部署契约面** | **本文讲的这一维** |

差分判据的期望值**由存量代码在运行时算出**，不是手写字面量——存量改了什么，判据就转红。

---

## 5. 升级后确认清单

```bash
# ① 服务起来了
curl -sf http://<你的地址>/health

# ② 启动日志里的告警都看过了
#    「不承接」那几条 → 从 .env 删掉
#    没有别的告警 → 其余配置都有去向

# ③ 调用方的关键路径跑一遍
#    对外形态逐字节兼容，若有差异请对照兼容面清单第八维之外的七维
```

**要额外补的两件**：心跳（你的接入层）与限流（你的应用或网关）。

**但你不必从头写——这两件我们各给了一个存量的逐字复刻，见下节。**

## 心跳与限流：直接用我们给的兼容补丁

上面说「归宿主」是**职责划分**（宿主义务 H-SERVE-1「限流由宿主应用治理」、
H-SERVE-6「保活帧由宿主接入层产出」），不是「你只能自己写」。
为了让从 `a2a_service` 换过来的部署**开箱就有 429 与保活帧**，
`upgrade/legacy_compat_patch/` 下备了两个纯外部 ASGI 中间件：

- 它们**不导入 runtime 任何内容**，只按 ASGI 原始 `scope["path"]` 判断路由形态，
  包在你组装出的应用最外层；
- 行为逐字对照存量实现（限流对照 `dispatch.py` 的 Lua 脚本与两条拒绝分支，
  心跳对照 `heartbeat_runtime.py` 的间隔与超时默认值）；
- 不用就完全不生效——runtime 本体不含这两件能力，与职责划分一致。

### 限流

```python
from upgrade.legacy_compat_patch.rate_limit import RateLimitMiddleware

app.add_middleware(RateLimitMiddleware, redis_url="redis://localhost:6379/0")
# 宿主已有连接池时改注入实例：
# app.add_middleware(RateLimitMiddleware, redis_client=existing_client)
```

只拦 **POST** 且路径形如
`/v1/{project_id}/agents/{agent_id}/conversations/{conversation_id}` 的请求，
其余原样放行、不发起任何 Redis 调用。四个 `RATE_LIMIT_*` / `GLOBAL_RATE_LIMIT_*`
环境变量对应的值由构造参数传入，默认值与存量一致；按 `agent_id` 覆盖时是
**整体替换**、不与默认值合并（逐字对照存量的 `config_map`）。

### 心跳

```python
from upgrade.legacy_compat_patch.heartbeat import HeartbeatMiddleware

app = HeartbeatMiddleware(create_rest_app(handler))
```

包在最外层。对非 `text/event-stream` 响应、非五段自定义 REST 路径的流是
**纯透传**；对匹配上的 SSE 流统一编号心跳帧的 seq，并幂等丢弃重复的 `end` 帧。

> **不接这两件会怎样**：按存量启动命令换过来的部署**拿到零 429**——
> 存量在 `a2a_service` 里做的限流，本版按职责划分还给了宿主，
> 而宿主若不接补丁就没有任何东西在做这件事。这一条 2026-09-06 被登记为
> 实缺口，本节即其落地入口。

---

## 5.5 已登记的对外差异（换过来之后与存量不同的地方）

本版对外行为逐字节对齐存量 v0.1.1，下面这一处是**已知且有意保留**的差异，
升级前请确认你的调用方能接受。

### Agent Card 的字段比存量多三个

| | 存量 v0.1.1 | 本版 |
|---|---|---|
| 顶层键 | `name` `description` `supportedInterfaces` `version` `capabilities` | 上述五个**加** `defaultInputModes`、`defaultOutputModes` |
| `capabilities` | `{"streaming": true}` | `{"streaming": true, "pushNotifications": false}` |

**这三个字段都是 A2A 协议 1.0.0 规定的标准字段**（`a2a-sdk==1.0.0` 的 `AgentCard`
与 `AgentCapabilities` 定义里都有）。存量没有输出它们，是因为它没有给这些字段赋值、
序列化时被省略，**不是协议不允许**。

**为什么不裁掉**：裁掉会让卡片比协议要求的更少，而按 A2A 协议实现的调用方
本就该容忍这些字段存在。

**什么情况下会咬到你**：调用方对卡片做了**严格字段集合校验**（多一个键就拒）。
这类实现不合 A2A 协议惯例，但如果你的环境里确实有，升级前要先改它。

### 同步信封：中断与失败两档比存量多一个键

这两处是**有意偏离**，各自有裁定依据，不是实现疏漏：

| 场景 | 存量 v0.1.1 | 本版 | 为什么改 |
|---|---|---|---|
| Agent 发起中断（`ask_user` 追问） | `{"success": true, "answer": …}`，**中断正文进不到调用方** | 追加 `"message": <中断正文>` | 同一份内容存量在流式路径给（`interrupt_start` 带正文）、同步路径不给；调用方既拿不到反问，也分不清「已完成」与「在等你回话」。2026-08-27 裁定为存量缺陷，本版修正（社区 issue #163） |
| 执行失败 | 仍返回 `"success": true` | `"success": false` 并追加 `"error": …` | 失败返回成功位，调用方无法判错。2026-08-26 裁定为存量缺陷，本版修正（社区 issue #152） |

两态互斥，末位至多多出一个键；调用方**按键在不在判断**即可，不必判空。

> **`ask_user` 有两种，只有一种会加 `message`**（2026-09-11 按实测补充区分）：
>
> | 变体 | 任务终态 | 同步响应 |
> |---|---|---|
> | **真正等待用户**（缺参数追问、确认类中断） | `INPUT_REQUIRED` | 追加 `message`，正文是那句反问 |
> | **话术自动应答**（如命中 `out_of_scope` 内置话术后直接结束） | 已完成 | **不加 `message`**，与存量一样是两键 |
>
> 后一种不是「在等你回话」，而是「已经答完了」，所以不追加——独立验收实测
> 确认过这条路径（流式侧的 `interrupt_start` 事件仍带完整正文，同步侧两键）。
> **原文没区分这两种，容易让人拿话术自动应答去验这条修复而验不到。**
成功、取消、执行中三态仍是两键 `{"success", "answer"}`，与存量逐字节一致。

**对验收的影响**：拿存量基线逐字节比对时，中断场景的 `answer` 会非空且多一个
`message` 键——**那是预期的**，不要判成不一致。

### 已登记：Agent 以文字收尾时，存量吞成空答案、本版正常返回

触发方式：用存量**不识别**的请求体写法（顶层 `query` 而非 `input.query`）打主入口。
两侧的 Agent 都会因取不到 query 而产出一句错误文本，但落到响应里不同：

| | `answer` |
|---|---|
| 存量 v0.1.1 | `""`（空串） |
| 本版 | `"Input must contain 'query'"` |

状态码两侧都是 200（错误被吞、不体现在状态码上，这一层是一致的）。

**成因**：两侧取 `answer` 的来源不同。存量只认一个来源——终态（COMPLETED）事件
`message` 里的 text part；本版按详设的**三来源规则**取（终答块、`final_answer_end`、
完成正文）。这句错误文本是 Agent 以 `final_answer` 形态发出来的，落在本版的第二个
来源里，存量那一个来源里没有。

**定性**：按本项目既有的兼容纪律——「对外字节形态与存量一致，**存量自身缺陷除外**」
——归为**有意的行为收敛**，不复刻。同族先例有三条：流式拒绝帧的终止符（存量写成
字面 `\n\n`，本版产出真实换行）、执行失败仍返回 `success: true`（2026-08-26 裁定为
缺陷，社区 issue #152）、中断时正文进不到调用方（2026-08-27 裁定为缺陷，issue #163）。

「Agent 已经产出了答案、而调用方拿到空串」与上述三条同类：都是存量把本该给调用方的
东西丢掉了。

> **这一条是按既有纪律类推的，没有单独走过裁定。** 若维护方认为该复刻存量行为，
> 收敛点在 `answer` 的三来源规则（详设 `Feat-Func-022b` §4.7）。

**对你的影响——2026-09-11 更正，范围比原先写的大**：原文写「只在请求体写法
不被识别这类边缘路径上显现，正常请求两侧一致」，**实测不成立**。独立验收在
**正常写法**（`{"input":{"query": …}}`）下 3/3 复现：只要模型**不调工具、直接以
文字收尾**，存量就把已生成的正文吞成空答案，本版正常返回。

所以这条的实际触发面是「Agent 以 `final_answer` 形态产出文本、而任务没走到
存量认的那个终态事件」——错误文本只是其中一种。**这是常见路径，不是边缘路径。**

### 已登记：同类场景下存量流式响应 0 字节，本版正常出帧

与上一条同源。同样是「模型不调工具、直接文字收尾」的场景，
用 `stream:true` 请求时：

| | 响应体 |
|---|---|
| 存量 v0.1.1 | HTTP 200、`text/event-stream`，**响应体持续 0 字节**（没有任何 `data:` 行） |
| 本版 | 正常出完整 SSE 帧 |

**根因在存量自身的 SSE 分发路径**，不是配置差异：独立验收比对过两侧的场景配置
（本版同样 `skills=0`），本版流式正常。基线文档里「原因未定位、可能与 skills=0 相关」
那句猜测**已被排除**。

**对你的影响**：如果你的调用方依赖流式，存量在这条路径上本来就收不到任何帧；
换到本版后会开始收到正常帧。这是行为变化，但方向是从「收不到」变成「收得到」。

### Agent Card 的 `name` 与 `description` 取自宿主装配

卡片的这两个字段来自宿主，不是 runtime 写死的：兼容入口按参考宿主
（`deploy/host_app.py`）装配时，取它的 `AGENT_ID` 与内建描述。存量那两个值
（`DPA Service` / `EDPA 编排服务：规划并委托 VersatileAdapter 执行子任务`）
是存量 `app.py` 自己构造卡片时写的。

**要对齐这两个字段，改宿主装配**——用 `RUNTIME_LEGACY_APP` 指向你自己的工厂，
在其中按你的身份构造卡片。用参考宿主直接起的服务，卡片身份就是参考宿主的身份，
**这一项不是 runtime 的兼容面**。

### 会话到 Task 的绑定：本版用会话索引，不写 `session:{conv}:a2a_task_id`

| | 怎么找回一个会话的 Task |
|---|---|
| 存量 v0.1.1 | 写一个 `session:{conv}:a2a_task_id` 键，续轮读它 |
| 本版 | 用 Task 存储自带的**会话索引**（`a2a:task-context:v2:*`），按 `context_id` 反查 |

**索引长在键名上，不在值里**：`a2a:task-context:v2:{会话}:{task_id}` 这个键名本身
就是索引项——按会话前缀 SCAN 即可列出该会话的全部 Task。所以它的**值只是标记位
`"1"`**，那是正常的，不代表索引不可用；另一个 `a2a:task-context:v2:ready` 是就绪标记。

**这是有意设计，不是遗漏。** 依据两条：上游 Java 侧用的就是
`taskStore.list(ListTasksParams.contextId(conversationId))` 这条路；本版的根设计
（`L2-overview` §3.2）要求不为同一件事新建第二套键。

**对你的影响**：

- 升级后 Redis 里**不再出现** `session:{conv}:a2a_task_id`，**新增** `a2a:task-context:v2:*`
  两类键（一个按会话的索引项、一个就绪标记）。
- 功能等价：跨重启、跨副本找回中断中的 Task 同样成立（存量靠那个键、本版靠索引）。
- **如果你有外部系统直接读 `session:{conv}:a2a_task_id`**（而不是通过 API），
  那个读法在本版上会落空——这是唯一需要改的地方。
- `a2a:task:{uuid}`（Task 快照本身）两侧一致，不受影响。

### 流式限流拒绝帧的终止符

见 `upgrade/UPGRADE-GUIDE.md` 的「锚定的存量版本」一节：存量那一侧是四个字面字符，
本补丁产出两个真实换行（合法 SSE 帧终止符），**相差 2 字节，这是有意不复刻存量缺陷**。

## 6. 相关文档

- EDPAgent 在本版上的部署（存量方式与 SDK 方式）`doc/guides/deploy-edpagent.md`
- 环境变量样例 `deploy/.env.example`（第三部分是升级对照表）
- 逐项去向表 `internal/operate/ENV-MAPPING-FROM-A2A-SERVICE.md`
- 兼容面清单 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/COMPAT-SURFACE-INVENTORY.md`
- 宿主义务契约 `internal/develop/03-architecture/L2-Low-Level-Design/agent-runtime/L2-host-obligations.md`
- 配置参考 `doc/configuration.md`、集成指南 `doc/guides/getting-started.md`
