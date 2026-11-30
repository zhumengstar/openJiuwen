# agentcore-ext-studio-dsl-controller-ir-demo — 控制器 IR 离线装配 Demo

演示 **studio-dsl 控制器 IR 装配能力（FEAT-031 §7，`com.openjiuwen.studio.dsl.ir.controller`）运行在 java-runtime 上**：一个 Spring Boot 服务在启动时从**离线 IR bundle**（`src/main/resources/bundle/`，手机银行控制器 + 4 个工作流 IR）装配出 `HierarchicalAgentGroup`，经 `JiuwenCoreAgentHandler` 桥接到 `agent-service-app`，并经 `/a2a/` 端点对外暴露（openjiuwen A2A 变体 `SendMessage` / `SendStreamingMessage`）。

与 `agentcore-ext-studio-dsl-multiagent-demo` 的区别：那个 demo 用手写的 `TravelAssistantGroupFactory` 逐条组装 `ControllerConfig`（§5 Java API 路径）；本 demo 不写任何控制器配置代码——**全部来自 IR 文件**，只补运行时桥接件：成员 factory（mapper 不设，内含图执行器接线）与 session 模型映射注入（IR LLM 节点无内嵌 key）。

## 架构

```
A2A 请求 (SendMessage / SendStreamingMessage)
        │ POST /a2a/                                （端口 18191，DEMO_PORT 覆盖）
        ▼
agent-service-app（A2A JSON-RPC 编排器，handler: agentcore）
        │
        ▼
JiuwenCoreAgentHandler ──反射 invoke/stream(Object, AgentSessionApi)──▶ IrResumingAdapter
        │                                                                    │ 每次请求前
        │                                                                    │ modelMapping.applyToAgentSession(session)
        │                                                                    ▼
        │                                                  HierarchicalAgentGroup
        │                                                   └── 71abe847…（ControllerMemberAgent，模式 Controller）
        │                                                        ├─ 图执行器 WorkflowGraphControllerWorkflowExecutor
        │                                                        │   （IrWorkflowGraphAssembler → §4 装配 → core Workflow 图，
        │                                                        │    逐 chunk 合成 {type,index,data} 帧）
        │                                                        ├─ intentIdentification… → maincontroller IR
        │                                                        │   （LLM 意图识别工作流：start→code→LLM→code→end）
        │                                                        ├─ 手机银行-理财-功能完善提示工作流（start→loop→end）
        │                                                        ├─ 手机银行-贷款-功能完善提示工作流（start→loop→end）
        │                                                        └─ 手机银行-闲聊工作流（default，start→LLM→end）
```

启动时装配链路（`ControllerIrGroupFactory.assemble`）：

```
bundle/（manifest.json + model-mapping.json + ir/*.json，classpath 物化为真实目录）
   │ BundleControllerIrSource（manifest irPathToLocal 精确解析，防路径逃逸/symlink）
   ▼
主控制器 IR 按 agentId 定位（扫描 manifest 条目匹配 agentId，歧义/缺失即失败）
   ▼
StudioIrSdk.loadAgentGroupFromBundleResult(bundleDir, agentId, ctx, hostOverlay)   ← §7 装配入口
   │  ctx: ControllerIrAssembleContext；hostOverlay: 环境模型映射
   │  （bundle 映射 merge 环境 overlay 在 SDK 内部完成）
   ▼
ControllerIrAssembleResult（groupConfig / rootAgentId / agentCount / referencePaths）
   │ result.withMemberFactory(cfg → ControllerMemberAgent(ControllerAgent(controllerConfig,
   │   WorkflowGraphControllerWorkflowExecutor(IrWorkflowGraphAssembler(mapping), session), llm)))
   ▼
new HierarchicalAgentGroup(groupConfig)
```

运行时桥（`IrResumingAdapter` 继承 `ResumingGroupHandlerAdapter`，groupFactory 为 session 参数化 Function）：
- 每次请求前 `IrModelMapping.applyToAgentSession(session)` 写入 `llm_extra_configs.model_map`——IR 装配的工作流 LLM 节点不内嵌 endpoint/apiKey，运行时按 §4 约定从 session model_map 解析客户端（写入时机：Agent session 已存在、Workflow session 创建前——图执行器经 `WorkflowSessions.createWorkflowSession` 从 Agent session 创建 workflow session，model_map 随全局状态拷贝进入图执行）；
- 请求后中断状态按 conversationId 保存（`InMemoryGroupStateStore`），恢复由适配器处理；
- 每次请求重建组实例（防上一次请求的状态泄漏，与 multiagent-demo 同策略）。

## IR 装配要点（§7 能力展示）

| 项 | 说明 |
|---|---|
| bundle manifest | `irPathToLocal` 的 key 必须与控制器 IR 引用的 `ir_path` **完全一致**（含 `_13位时间戳.json` 后缀）；key 是 OBS 导出路径，本地文件收拢到 `ir/{id}.json` |
| 模型映射 | `model-mapping.json` 只声明 modelId → 空 endpoint/apiKey；运行时 merge 环境 overlay（`IrModelMapping.filledPlaceholders`），§7 装配校验 `requireResolved` 强校验——**缺 key 启动即失败** |
| `is_published` | `ir_path` basename 剥扩展名后末段为 13 位数字时间戳 → true（oracle `is_ir_published` 语义，加载上下文注入而非 IR 文件内容） |
| 工作流挂载 | `configs.workflows[]` 的 `workflow_type` 分类挂载：`IntentIdentification` → intentWorkflows（configName 用条目 id）、`Default` → defaultWorkflow、`Normal` → workflows；每个 WorkflowConfig 携带 `workflowIr`（含注入的 `ir_path`/`is_published`） |
| 执行 | SDK §4 图装配（demo 无链层）：`IrWorkflowGraphAssembler` 按 `WorkflowContext.workflowId` 命中 workflowIr，委托 §4 `IrWorkflowAssembler` 装配 core `Workflow` 图——loop 折叠（`StudioLoopGroupAssembler`）/分支意图路由/并行/子工作流全部由 §4 装配器承担；`WorkflowGraphControllerWorkflowExecutor` 逐 chunk 合成 `{type,index,data}` 帧（normal finish → `message_end`+`workflow_end`；questioner 挂起 → `controller_interrupt`+INPUT_REQUIRED；流式 chunk → `partial_content` 透传），最终答案候选 answer → result → raw_output。**运行时桥接件**（§5 执行器为图执行 + 每请求 session）：LLM 节点经 session `llm_extra_configs.model_map` 解析客户端 |

## LLM 配置（密钥绝不进代码）

真实值只从环境变量读取（demo 目录下的 `.env` 会被 e2e 脚本自动加载，且已被根 `.gitignore` 忽略）：

| 变量 | 说明 | 默认 |
|---|---|---|
| `LLM_API_KEY` | 必填（无 key 装配期强校验失败，启动即退出并给出指引） | — |
| `LLM_API_BASE` 或 `LLM_BASE_URL` | OpenAI 兼容端点 | `https://open.bigmodel.cn/api/coding/paas/v4` |
| `LLM_MODEL_NAME` 或 `LLM_MODEL` | 模型名 | `glm-5.2` |
| `LLM_MODEL_TYPE` | 客户端 provider | `OpenAI` |
| `LLM_EXTRA_HEADERS` | 可选 JSON 对象，附加到 controller intent 与 workflow 模型请求 | 空 |

**没有降级模式**（与 multiagent-demo 的差异）：IR 工作流是固定 LLM/QA 节点，无法脚本化替换；且 §7 装配期 `requireResolved` 本身就要求 endpoint/apiKey 非空。无 key 时的行为是「启动即失败 + 可读指引」，e2e 脚本对这条契约做确定性断言。

可选覆盖（用于多 bundle/受控 SIT；环境变量优先，缺省时读同名系统属性）：

| 环境变量 | 系统属性 | 说明 |
|---|---|---|
| `CONTROLLER_IR_BUNDLE_DIR` | `controller.ir.bundle.dir` | 使用指定目录的离线 IR bundle，替代 classpath 内置 bundle |
| `CONTROLLER_IR_ROOT_AGENT_ID` | `controller.ir.root-agent-id` | 指定 bundle 内主控制器 agentId |

### 离线 dryrun（真实用户 IR + dryrun-obs mock 回放）

用真实导出 bundle（含子 Agent / 子工作流）配合 `dryrun-obs/capture/mock_llm_server.py` 回放时：

```bash
MODEL_CONFIG_STRATEGY=env \
MODEL_ROUTER_API=http://127.0.0.1:41340/v1 \
IR_LLM_API_KEY=mock-local IR_LLM_MODEL_NAME=deepseek-v4.1-flash \
ALLOW_LOCAL_CODE_EXEC=true LOCAL_CODE_EXEC_MODE=inprocess \
LLM_API_KEY=mock-local LLM_API_BASE=http://127.0.0.1:41340/v1 \
LLM_MODEL_NAME=deepseek-v4.1-flash \
CONTROLLER_IR_BUNDLE_DIR=<bundle 目录> CONTROLLER_IR_ROOT_AGENT_ID=<主 Agent agentId> \
java -jar target/agentcore-ext-studio-dsl-controller-ir-demo-0.1.3.jar
```

- `MODEL_CONFIG_STRATEGY=env`：IR 内 LLM 节点出站 `model` 取 `IR_LLM_MODEL_NAME`。**不开时发的是
  Studio 资产 UUID**，网关/mock 不认 → 意图识别工作流首个 LLM 调用失败。
- `ALLOW_LOCAL_CODE_EXEC=true`：`exec_env=sandbox` 的代码节点在宿主未注册沙箱执行器时回退本地
  （与 Python dryrun 的 `ALLOW_LOCAL_CODE_EXEC` 一致；默认仍 fail-closed）。
- bundle 必须递归包含全部引用的 IR：`configs.workflows[].ir_path`、`configs.agents[].ir_path`，
  以及 `jiuwen.workflowComposite` 节点的 `configs.reference.path`；缺失的节点会在执行期报
  `sub-workflow was skipped at assemble time`。
- 父 `configs.agents[].id` 是引用句柄（Studio 导出为 `sub_controller_<uuid>`），成员 id 取子 IR 的
  `agentId`，两者不一致属正常导出形态（§7 装配已按 Python oracle 处理）。
- **多轮恢复 + 会话历史**：同一 `contextId` 的后续轮沿用稳定 workflow session id，core checkpointer 从 questioner
  挂起点恢复（图状态 / loop 簿记 / questioner 状态），用户回复以 `InteractiveInput` seed 送达；输入为
  JSON 对象/数组时自动复用挂起工作流的意图（对齐 Python 平台恢复轮携带的 `inputs.intent=LATEST`），
  自然语言输入仍重新意图识别。
- **会话历史（Python `agentBuilder:conversation` 等价物）**：demo 默认装配
  `RedisConversationHistoryStore`（SPI `ConversationHistoryStore`，另有 `InMemoryConversationHistoryStore`）：
  - key `studio-dsl:conversation:<conversationId>`，JSON `messageList`，TTL 24h；
  - 请求前按 conversationId 加载并注入 `conversation_history`（请求自带时优先），本轮结束把控制器
    聚合历史（7000 中间帧，含 user/assistant 与 `agent_id`）写回；
  - `WorkflowGraphControllerWorkflowExecutor` 把历史升格为 core `ModelContext` 传给图执行，
    LLM/questioner 节点因此能看到前几轮消息（此前 `workflow.stream(..., null)` 使 history 恒空）；
  - A2A 调用方仍不需要携带 history（与 Studio 平台 dryrun 调用方一致，历史由宿主服务端维护）。
  - 注意：离线 mock 回放的指纹仍可能与 Studio 平台语料不同（平台写入历史的时点/条数与 A2A
    宿主不同，例如恢复轮平台历史里同一 query 可能出现两次）；需要精确回放时补语料，否则用真实 LLM。

### Redis 配置（统一装配，与 EDPA 同源）

studio-dsl 运行期（IR 工作流的 ConversationVals / Questioner trace / KB 缓存）经 `StudioDslRedisAccess` 取**统一 Redis 实例**（对齐 Python 侧 Redis 必配）。demo 在 `application.yml` 配置 `openjiuwen.service.middleware.checkpointer.type=redis` 激活 agent-runtime 适配层的 `RuntimeRedisClient` 自动装配（连接参数 `middleware.redis.default.*`），宿主 `ControllerIrRedisConfiguration` 启动期 install、关闭期 uninstall——demo 不自建任何 Redis 连接。

| 变量 | 说明 | 默认 |
|---|---|---|
| `REDIS_HOST` | Redis 地址（远程实例如 agent-studio deploy 的 infra redis） | `localhost` |
| `REDIS_PORT` | 端口 | `6379` |
| `REDIS_DB` | database 编号 | `0` |
| `REDIS_TIMEOUT_MS` | 连接/命令超时 | `5000` |
| `REDIS_PASSWORD_ENCRYPTED` | 平台密文密码（本地无密码 Redis 留空） | — |

Redis 不可达时首次 A2A 请求报 `STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE`（缺装配）或 Jedis 连接错误（实例不可达）——这是硬依赖，与 LLM 同级。

## 沙箱代码执行（可选）

代码节点默认 `exec_env=local`。设置 `DEMO_CODE_EXEC_ENV=sandbox` 后，demo 启动时会：

1. 从 `SECURITY_SANDBOX_*` 安装 studio-dsl 沙箱执行器；未配置 `SECURITY_SANDBOX_SERVER`
   （或 `-Dstudio.dsl.sandbox.server=...`）则启动失败并给出指引；
2. 把 classpath/外部 bundle 复制到临时目录，并把所有 `jiuwen.code` 组件的
   `configs.exec_env` 改写为 `sandbox`（原 bundle 不变）。

```bash
DEMO_CODE_EXEC_ENV=sandbox \
SECURITY_SANDBOX_SERVER=http://<sandbox-host>:<port> \
SECURITY_SANDBOX_TYPE=jiuwenbox \
SECURITY_SANDBOX_SCOPE=custom \
LLM_API_KEY=... \
java -jar target/agentcore-ext-studio-dsl-controller-ir-demo-0.1.3.jar
```

可选变量：

| 变量 | 说明 | 默认 |
|---|---|---|
| `SECURITY_SANDBOX_TYPE` | `aio` / `jiuwenbox` / 已注册 connector 类型 | `aio` |
| `SECURITY_SANDBOX_SCOPE` | `system` / `custom` | `custom` |
| `SECURITY_SANDBOX_TIMEOUT` | 网关/执行超时（秒） | 300 |
| `SECURITY_SANDBOX_IDLE_TTL` | 空闲回收（秒） | 600 |
| `STUDIO_DSL_SANDBOX_EXTRA_PARAMS` | launcher `extra_params` JSON | 空 |

e2e 脚本在 `DEMO_CODE_EXEC_ENV=sandbox` 时会额外断言启动日志包含
`studio-dsl sandbox executor installed`，且运行日志不出现
`falling back to local execution`；未设置 `SECURITY_SANDBOX_SERVER` 时脚本直接失败。

## 构建

前置：本地 m2 需具备 `agent-runtime-java:0.1.4` BOM、`agent-service-adapters-agentcore:0.1.4`、`agent-core-java:0.1.17`；本仓库依赖 `agent-core-ext-studio-dsl:0.1.3` 需先 install（**§7 控制器 IR 装配代码在本仓库分支**，m2 里的 0.1.2 若缺 `BundleControllerIrSource` 等类即为旧版本，务必重装）。

```bash
# 1. install studio-dsl（含 ir/controller 包最新代码）
mvn -f common/agent-core-ext-java/pom.xml clean install -pl agent-core-ext-studio-dsl -am

# 2. 构建 demo（务必 clean：maven 增量编译会假绿，旧 class 可能掩盖编译错误）
mvn -f common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-controller-ir-demo/pom.xml clean install
```

## 启动

```bash
# 默认端口 18191，可用 DEMO_PORT 覆盖
mvn -f common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-controller-ir-demo/pom.xml spring-boot:run
# 或：java -jar common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-controller-ir-demo/target/agentcore-ext-studio-dsl-controller-ir-demo-0.1.3.jar
```

无 `LLM_API_KEY` 时启动日志（随后进程退出）：

```
ControllerIR LLM mode: 无 LLM_API_KEY —— 装配期模型映射强校验会失败…
controller-ir demo 需要真实 LLM：请设置环境变量 LLM_API_KEY（可选 LLM_API_BASE/LLM_MODEL_NAME）…
```

## 验证

### 端到端验收脚本（推荐）

```bash
# real 模式（自动加载 demo/.env 的 LLM 参数；复用已构建 jar 加速）
# Redis 前置由脚本保障：REDIS_HOST:REDIS_PORT（默认 127.0.0.1:6379）可达则复用，
# 否则拉起本地 docker 容器（a2a-redis，已存在则 start，否则 run redis:7-alpine）；
# 探测+拉起均失败时自动降级 no-redis 契约（DEGRADED 提示）。
SKIP_BUILD=1 ./common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-controller-ir-demo/scripts/local-e2e.sh

# 无 key 模式（确定性）：断言 fail-fast 契约 —— 启动即失败且日志携带 LLM_API_KEY 指引
# （把 .env 移开后再跑；不触碰 Redis）

# 无 Redis 模式（确定性）：REDIS_MODE=none 显式指定——demo 启动/装配不受影响
# （Jedis 懒连接），断言首个 A2A 请求以 Redis 连接错误快速失败（HTTP 500 +
# 服务端日志 Redis get failed: Failed to connect to）。进程参数强制 middleware.redis
# 指向不可达端点，环境里有无 Redis 均成立；real 期望下 Redis 不可用会自动降级到本模式
REDIS_MODE=none SKIP_BUILD=1 ./common/agent-core-ext-java/agent-core-ext-studio-dsl/example/agentcore-ext-studio-dsl-controller-ir-demo/scripts/local-e2e.sh
```

4 个场景 + 中断恢复：问候（闲聊工作流，断言**非空 LLM 答案**）/ 理财工作流 / 贷款工作流 / 中断恢复（同 contextId 第二轮）/ 流式+非流式双入口。均断言工作流真实执行（`workflow_name` 帧）且**无内部执行错误**（`控制器流式执行失败` / loop 引擎报错）；最终态为 `TASK_STATE_INPUT_REQUIRED`——IR 里各业务工作流 `action_after_completion=WaitUserInput`，每轮执行后控制器等待用户输入是**设计语义**而非失败（理财/贷款的 loop+QA 工作流每轮以 INPUT_REQUIRED 结束；恢复轮次命中 core 0.1.16 loop 簿记缺陷并被控制器折叠进中断路径，详见已知注意点 11）。启动日志断言装配结果（`controller IR 装配完成: root=71abe847-…`）。

### 手工 curl（流式，帧可见）

```bash
curl -N -X POST http://127.0.0.1:18191/a2a/ \
  -H 'Content-Type: application/json' -H 'Accept: text/event-stream' \
  -d '{"jsonrpc":"2.0","id":"2","method":"SendStreamingMessage","params":{"message":{"role":"ROLE_USER","contextId":"demo-1","parts":[{"text":"手机银行理财功能怎么用"}]}}}'
```

## 设计说明

| 文件 | 职责 |
|---|---|
| `ControllerIrGroupFactory` | 装配入口：bundle 定位/物化、主 IR 按 agentId 定位、`StudioIrSdk.loadAgentGroupFromBundleResult(bundleDir, agentId, ctx, hostOverlay)`（bundle 映射 merge 环境 overlay）、`withMemberFactory` 注入 controller 成员、图执行器接线（`WorkflowGraphControllerWorkflowExecutor(IrWorkflowGraphAssembler(mapping), session)`）；`requireLlm()` 无 key 启动即失败；支持 root agent id 覆盖 |
| `BundleResources` | classpath `bundle/` 解析为真实目录（fat jar 下按 manifest 条目物化到临时目录，不硬编码 IR id）；支持 `CONTROLLER_IR_BUNDLE_DIR` 目录覆盖 |
| `IrWorkflowGraphAssembler` | IR 默认图装配（SDK §4.1，demo 直接使用）：`WorkflowContext.workflowIr` → §4 `IrWorkflowAssembler` 装配 core `Workflow` 图（loop 折叠/分支意图路由/并行/子工作流全部由 §4 装配器承担），本类零装配逻辑；构造注入合并后的模型映射（§7 挂载校验 `requireResolved` 用） |
| `WorkflowGraphControllerWorkflowExecutor` | 图执行器（SDK §5，demo 直接使用）：逐 chunk 合成 `{type,index,data}` 控制器帧（`message_end`/`workflow_end`/`controller_interrupt`/`partial_content`），中断 checkpoint + resume 重放（`InteractiveInput` seed），最终答案候选 answer → result → raw_output |
| `LlmSupport` | 环境变量读密钥（绝不进代码）；`modelOverlay(modelIds)` 构造带 provider/header 的 §7 host overlay；`intentInvoker()` 控制器意图分类（仅真实 LLM）；支持 `LLM_EXTRA_HEADERS` |
| `IrResumingAdapter` | 每次请求前 `modelMapping.applyToAgentSession(session)`（session model_map 注入点），其余生命周期委托 `ResumingGroupHandlerAdapter` |
| `ControllerIrHandlerConfiguration` | `@Bean AgentHandler`：`JiuwenCoreAgentHandler(IrResumingAdapter)`；装配在 bean 创建期完成（无 key 在此失败）；经参数依赖 Redis installer 保证 install 先于 bundle 装配 |
| `ControllerIrRedisConfiguration` | 统一 Redis 装配（EDPA 同源）：从 agent-runtime 适配层自动装配取 `RuntimeRedisClient` 并 `StudioDslRedisAccess.install`，关闭期 uninstall；缺失统一实例即启动失败并给出指引 |
| `InMemoryGroupStateStore` | conversationId → `AgentGroupState` 内存存储 |
| `scripts/local-e2e.sh` | 端到端验收：构建/启动/健康探测/场景断言/无 key fail-fast 断言/cleanup（模板：multiagent-demo） |

## 已知注意点

1. **agent-core-java 0.1.16 jar 分叉**：`AgentGroupSessionApi`、`BaseTeam extends BaseGroup` 仅存在于 0.1.16 jar；git develop(0.1.14) 不兼容。demo 只使用 jar API，pom 显式 pin `agent-core-java.version=0.1.16`。
2. **m2 里的 studio-dsl 0.1.3 可能缺 §7 或与 core 版本不一致**：`mvn install -pl agent-core-ext-studio-dsl` 必须重新构建（§7 类：`BundleControllerIrSource`、`ControllerIrAssembleContext`、`loadAgentGroupFromBundleResult`、`IrWorkflowGraphAssembler`、`WorkflowGraphControllerWorkflowExecutor`）。
3. **bundle manifest key 必须精确匹配控制器 IR 的 `ir_path`**（含 `_时间戳.json` 后缀）；`BundleControllerIrSource` 只做精确 key → 相对路径 → 前缀/后缀宽松匹配，`_时间戳` 缺失即 `CONTROLLER_IR_REFERENCE_MISSING`。
4. **装配结果必须经 `withMemberFactory` 注入成员 factory**：`ControllerIrGroupFactory.newGroup` 为每个 AgentConfig 注入 `ControllerMemberAgent` factory（内含图执行器），否则运行期 `lazyLoadMember` 抛 "Undefined config or member class"。
5. **IR LLM 节点无内嵌 key**：运行期客户端解析走 session `llm_extra_configs.model_map`（§4）；图执行下 workflow session 从 Agent session 创建（`WorkflowSessions.createWorkflowSession`），`model_map` 随全局状态拷贝进入图执行——注入时机必须落在 Agent session 已存在、Workflow session 创建之前（`IrResumingAdapter` 每次请求前 `applyToAgentSession`）。
6. **mvn 必须 clean 构建**（增量编译假绿）。
7. **`WorkflowConfig.workflowIr` 含注入字段**：`ir_path`/`is_published` 来自加载上下文（oracle async_ir_load 语义），不是 IR 文件内容。
8. **意图识别**：Java 控制器运行时始终走 LLM 分类器（`intentInvoker`），IR 里的 `intent_identification: WORKFLOW` 以 `intentIdentification_…` 条目挂载为 intentWorkflow（configName 用条目 id），不会替代 LLM 分类路径。
9. **loop 类型归一化随 §4 装配器内置**（demo 无链层）：Studio 导出用驼峰 `loopType`（`numLoop`/`arrayLoop`/…），core `LoopComponent` 词汇为 `number`/`array`/`always_true`/`expression`——SDK `StudioLoopGroupAssembler.normalizeLoopType` 在装配期完成映射（未知值原样小写透传），含 loop 的工作流（理财/贷款）图执行直接可用。
10. **LLM 答案浮出（raw_output）随 SDK 内置**（demo 无链层）：Studio LLM 节点输出 id 是 `raw_output`，`WorkflowGraphControllerWorkflowExecutor` 最终答案候选 answer → result → raw_output 回退；图执行下节点作用域 input refs 按组件 id 解析（`${start.systemFields.query}` 等，§4 装配器接线），不需要链路径的扁平模板改写。二者内置后，工作流答案由执行器合成保证。
11. **业务工作流是交互式**（IR 语义）：各业务 workflow `action_after_completion=WaitUserInput`，每轮执行后控制器中断等待用户输入（INPUT_REQUIRED）——设计语义而非失败。图执行 + 真 session 下理财/贷款的 loop+QA 工作流实测（本条按 Task 13 e2e 实测修订，2026-09-22）：(a) 新轮次（s2/s3）QA 节点输出不被 e2e 断言——s2/s3 以 INPUT_REQUIRED 结束且无内部错误（`控制器流式执行失败` / loop 引擎报错均不出现），e2e 不做答案非空断言，链时代「QA 节点输出为空」的表述未在图执行下复测、不再沿用；(b) 恢复轮次（s4 r2）命中 core 0.1.16 loop 簿记缺陷：loop 图在 body 处恢复、轮次初始化（`first_in_loop` 写 `round=[]`）被跳过，`endRound` 抛 `"error results in round process"`（包装为 101041 loop condition execution error）；控制器将该错误折叠进 INPUT_REQUIRED 中断路径，e2e s4 断言（r2 工作流执行 + INPUT_REQUIRED + 无内部错误）仍然通过，但 loop 不会越过回复消费继续推进——属 core 0.1.16 行为，SDK 侧无修复路径（core 只读）。闲聊工作流为 LLM 直答，答案非空可断言。
12. **Redis 是运行期硬依赖**（studio-dsl 统一装配，对齐 Python Redis 必配）：工作流执行链路（ConversationVals / Questioner / KB）经 `StudioDslRedisAccess.requireRedisClient()` 取统一实例，宿主未 install 即所有 A2A 请求报 `STUDIO-DSL-REDIS-CLIENT-UNAVAILABLE`。demo 经 `ControllerIrRedisConfiguration` 装配（配置见上文 Redis 配置节）；`checkpointer.type=redis` 同时把 runner 的 A2A task/checkpointer 持久化切到同一 Redis 实例（与 EDPA 一致）。Jedis 懒连接：nokey 模式（无 `LLM_API_KEY`）在 Redis 未就绪时仍按 LLM 指引 fail-fast，不受影响；no-redis 模式（`REDIS_MODE=none` 或降级）下首个 A2A 请求在 A2A task store 即以 Redis 连接错误快速失败（HTTP 500 空体，早于工作流执行）——e2e 以强制不可达端点（127.0.0.1:1）保证该契约不依赖环境 Redis 状态。
