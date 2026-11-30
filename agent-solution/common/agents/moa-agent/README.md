# moa-agent（Multi-domain Orchestration Agent）

## 作为公共底座接入

`mvn clean package` 同时生成普通库 `target/moa-agent-0.1.3.jar` 和可执行应用 `target/moa-agent-0.1.3-exec.jar`，版本跟随根 POM 的 `revision`。
业务 starter 通过 Maven 坐标 `com.moaagent:moa-agent:0.1.3` 引用普通库，无需 classifier；独立部署使用 `-exec.jar`。MOA 自动配置由框架清单发现，业务 starter 仅注册业务 SPI，最终应用依赖业务 starter。

```shell
java -jar target/moa-agent-0.1.3-exec.jar
```

框架不要求扫描 `com.moaagent` 或手动 Import 配置类；启用 Boot 自动配置会发现 MOA，业务 SPI 须排在对应框架默认配置之前。
普通库和可执行包均保留现有 `application.yml` 部署默认值，业务最终应用应提供自己的配置并覆盖默认值。详细契约见 [业务二开](docs/business-extension.md)。

MOA 是不绑定组网层级的智能体框架。同一套实现可作为独立入口或被其他智能体调用；
实际组网位置、业务目录及远端服务由应用部署确定，L1/L2 组网示例在 `moa_demo` 中维护。
框架默认候选目录为空，业务能力由部署应用提供。候选包格式、部署配置及测试资源边界见
[候选目录与部署边界](docs/candidate-catalog.md)。

关键提示词外置、脚本摘要回退与确认参数展示见 [提示词与展示定制](docs/prompt-and-result-customization.md)。
结构化输出、前端报文格式化 SPI 和业务流程中的交互语义记录见 [输出格式定制](docs/output-formatting.md)。
交互记录覆盖主 Agent 输入、多个语义应答及服务带出元数据，使用原生 Handler，不依赖前端封装。
本地 SCRIPT、Skill A2A 和直接 A2A（含快路径）共用的业务事实记录 SPI 见 [统一执行完成通知](docs/operation-completion.md)。
调用方与被调用方默认本地候选优先、无匹配返回意图切换信号；可选 `UnmatchedIntentHandler` 为顶级入口
定制无匹配终态应答，配置及示例见 [意图切换](docs/intent-switch.md)。

## 任务编排能力

统一使用阶段编排：完整请求召回、逐阶段绑定与风险确认、无需模型规划的快路径、意图跳变接续、会话服务带出。
架构、外部协议、配置和验收说明见 [任务编排](docs/task-orchestration.md)。
不再提供 legacy 运行时或 `MOA_ORCHESTRATION_MODE` 切换；框架内置 Todo 规划关闭，由 `StagePlanningRail` 管理阶段状态。

完整请求意图分析 × 有序任务规划 × 候选绑定与风险确认 × 冻结计划 × versatile adapter 委派。

## 架构

发布元数据、Sources/Javadoc 附件和 GPG 签名的使用方式见 [发布构建](docs/release.md)。

业务代码统一位于 `src/main/java/com/moaagent/agent`，按功能划分：

```text
agent/
  discovery/      统一能力模型、能力目录、召回、请求级候选隔离
  routing/        意图工作流、并发分析、快慢路径分流
  planning/       任务规划、候选绑定、风险确认、任务清单事件
  execution/      类型执行器、资源准备、A2A 委派
  continuation/   意图跳变、挂起任务记录与精确接续关联
  conversation/   会话上下文与交互历史
  carryout/       执行账本、服务与挂起任务带出
  interaction/    前端事件、思考与用户交互通知
  support/        共享序列化辅助
```

不再单独设置 `l1` 源码目录；Rail、Tool 等实现随所属功能模块组织。单元测试镜像功能包，
新链路集成测试归入 `it/staged`。`runtime` 仍只负责配置、装配与运行时桥接。

`agent` 下的文件和类按功能命名，不携带组网层级前缀；具体调用关系由业务部署表达。

`routing` 根包仅保留 `IntentRouter`、`IntentRoutingRail` 和请求级分析服务 `RoutingServices`。
`routing/policy` 放置分流策略 SPI 与默认实现；`routing/context` 放置统一分析输入、意图交接与模型上下文投影；
`routing/selection` 放置快路径候选选择与用户选择记忆。接口与默认实现放在对应功能包中。
`routing/recognition` 包含 `IntentRecognition` 与默认的 `PackIntentRecognition`；`routing/cardinality` 包含
`TaskCardinalityAnalysis`、`TaskCardinality` 与模型实现；`routing/arbitration` 包含 `IntentArbitration` 与模型实现。
`IntentRouter` 管理分析服务生命周期与决策校验，默认策略通过 `RoutingServices` 组合三个分析接口；
`MoaRuntimeAutoConfiguration` 负责主流程组件装配。包布局和调用边界见 [请求路由与分析扩展](docs/request-routing.md)。

### 执行流程

慢路径条件执行使用自然语言 `when.condition` 和显式 `depends_on`：前序实际结果返回后由只读模型判断，
不再要求 `outputs` 字段映射或比较表达式。默认实现可通过 `ConditionEvaluator` Bean 替换；快路径不变。
判断超时、格式异常或无法确定时阻塞，不自动放行。旧表达式规划需重新发起请求，详见 [条件执行](docs/conditional-execution.md)。

- 标准自动发现：MOA 自动配置清单 → `MoaRuntimeAutoConfiguration` → runtime 原生 `JiuwenCoreAgentExtHandler`；不定义 MOA Handler 子类或包装器。`MoaModelFactory` 只负责模型配置与鉴权。
- `IntentRoutingRail` 分流：明确单意图走快路径；其余请求由模型调用 `stage_plan` 登记全部任务。
- `SINGLE + 多候选` 先调用模型仲裁筛选 1～3 项；一项直接快路径，两到三项且执行器均支持时由运行时直接发起选择，选定后快路径执行，不再调用规划模型或混入目录召回。无匹配、仲裁失败或执行器不支持时保留原慢路径。详见 [意图仲裁](docs/intent-arbitration.md)。
- 默认意图识别从部署配置指定的候选包匹配候选，默认任务数判断使用模型；框架默认包 `candidates/empty.yaml` 不提供业务能力。业务可设置 `MOA_CANDIDATE_PACK` 或注册 `CandidatePack` Bean；接入外部 HTTP 服务时，在业务 starter 中实现 `IntentRecognition` 或 `TaskCardinalityAnalysis` 并替换默认实现。
- `StagePlanningRail` 接管阶段工具：逐项绑定、歧义选择、高风险全计划确认、冻结后串行执行。
- 慢路径支持前序任务结果引用及条件执行；快路径保持无条件委派，不增加条件求值。条件契约、跳过/阻塞事件见 [条件执行第一阶段](docs/conditional-execution.md)。
- 主仓不保留局点 HTTP 意图服务和任务数服务适配器，避免公共底座绑定某个部署协议；业务 starter 可按需承载对应客户端。
- 远端委派继续使用 agent-runtime 的 A2A 中断与回调机制；模型不能直接调用远端工具绕过阶段约束。

下游服务返回 not-in-scope 后，旧计划的未完成项挂起，新请求重新分流。前端可查询“挂起任务”，
但清单仅供展示，不提供选择恢复入口。后续输入正常路由，是否命中并接续原工作流由下游服务判断；
当前智能体不推测旧任务需要的下一输入，不重放旧计划，也不引入 handoff/snapshot metadata。
协议和边界见 [挂起任务与接续](docs/suspended-tasks.md)。

## 意图识别与业务接入

框架默认从应用提供的候选包召回能力。外部意图服务通过业务 starter 的 `IntentRecognition` SPI 接入，
由业务适配器负责请求、鉴权、响应解析和候选映射。

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `MOA_ANALYSIS_TIMEOUT` | `15s` | 召回与任务数分析的共享等待预算，同时传给所选任务数客户端；MODEL 模式可按实际延迟调大 |
| `MOA_ARBITRATION_TIMEOUT` | `30s` | 单任务多候选的模型仲裁独立超时，模型及鉴权复用 MOA 配置 |

### 客户自定义 A2A 网关（开关）

底座 `application.yml` 不再内置业务 `remote-agents` 列表。直连模式下，由业务 profile 或外部部署 YAML
配置 `openjiuwen.service.a2a.remote-agents`，其中 `name` 与候选的 `adapter` 对应。
业务应用须在自己的部署配置中声明远端服务列表；仅设置地址环境变量不会自动注册下游服务。

默认当前智能体→下游服务转发按 `openjiuwen.service.a2a.remote-agents` 直连各下游服务控制器（无 URL 拼接、
无 token/userid header）。设置 `A2A_GATEWAY_ENABLED=true` 后转发改走网关：
URL 拼接为 `base-url + /a2a/{agentName}`，每请求携带 `token`（服务凭证）与 `userid`
（从会话入口捕获的入站 headers 中按 `userid-source-header` 取）两个 header，
网关须支持 SSE 流式响应。该模式不拉取 AgentCard（ephemeral card，协议版本固定 CURRENT）。

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `A2A_GATEWAY_ENABLED` | `false` | 是否启用自定义 A2A 网关转发 |
| `A2A_GATEWAY_BASE_URL` | 空 | 网关地址，如 `http://gateway:8080`；启用时必须配置 |
| `A2A_GATEWAY_TOKEN` | 空 | 服务凭证，随每请求作为 `token` header；启用时必填（缺失则调用快速失败） |

### 多轮意图上下文

默认本地召回不需要外部会话历史。若业务 starter 接入有状态的意图服务，可自行将有界历史存入当前 session state，
不使用静态会话 Map 或额外 Redis 缓存。
跨进程/多实例是否可续接取决于框架的 session/checkpoint 存储配置，本功能不会自行提供分布式存储。

业务适配器应限制历史轮数与单条长度，区分意图候选与实际执行结果，避免历史递归拼接。
无活动 session 的直接调用应保持无状态，不能把上下文共享给其他请求。
例如“查询工作区容量”后的“还有多少可用空间”可以结合本会话历史识别；
是否支持此类理解由业务识别服务决定，框架不强行继承上一轮领域。

业务候选 adapter/intent 以部署应用自己的候选包为准；外部意图服务的领域映射属于业务 starter 配置，不进入公共 `moa` 配置契约。
Skill 沙箱由 agent-runtime-java 的 `openjiuwen.service.external.sandbox` 统一管理，默认服务地址为
`http://127.0.0.1:8321`；MOA 仅通过 `moa.skill-agent.sandbox-server-id` 选择 Runtime 注册的
Sandbox。可用 `OPENJIUWEN_SANDBOX_*` 变量覆盖 Runtime 配置，详见 `docs/native-skill-agent.md`。

候选应保持稳定能力 ID、展示信息与实际 adapter/intent 的区分。
业务可继承默认 resolver，以 `if/else + super.resolve(...)` 接管部分意图，详见
[意图候选解析扩展](docs/intent-candidate-resolver.md)。

前端事件由 `ThinkingEventRail`、`StagePlanningRail` 和 `InterruptEventRail` 输出：
思考与终答、阶段任务清单、候选选择与风险确认分别对应现有 SSE 事件；内部 A2A 委派等待不作为用户确认展示。
统一通过 `EventEmitters.emit` 输出，再由 custom-rest 适配器解包。
priority 数值大先执行：`IntentRoutingRail` 为 2000，`StagePlanningRail` 为 1000，先分流再处理阶段工具。

## 构建

原生 Skill DeepAgent 使用同一进程内的本地委派；通用参数统一在 `application.yml`，默认关闭。
本地 Skill 不启动第二个服务或端口。
正式业务使用 `SKILL_AGENT_ENABLED=true` 开启本地 Skill，并提供业务资产和候选解析器。
入口 Markdown 驱动多 Skill 执行；
不使用旧 Skill/Flow Engine。资产、工具授权、启动和已验证边界见 `docs/native-skill-agent.md`。

构建依赖及版本以[仓库根 POM](../../../pom.xml)和[本模块 POM](pom.xml)为准，文档不另行维护版本清单。

首次从本仓库源码构建时，在仓库根目录执行以下命令，由 Maven reactor 一并构建、测试并安装 MOA 所需的仓库内模块：

```bash
mvn -pl common/agents/moa-agent -am install
```

依赖安装完成后，可在 `common/agents/moa-agent` 目录单独执行：

```bash
mvn -q test      # 单元测试与零 LLM 集成测试
mvn -q package   # 普通库和可执行 jar
```

## 人工验收（真实远端 + 真实 LLM）

先准备 `config/remote-agents.yml`，在 `openjiuwen.service.a2a.remote-agents` 下配置本次需要的全部下游服务
及其地址，并通过 `MOA_CANDIDATE_PACK` 指定业务候选包。配置结构见
[候选目录与部署边界](docs/candidate-catalog.md)，业务部署示例见 `moa_demo` 仓库。

```bash
# 0. 确认配置中各个远端服务的 AgentCard 可达且 skills 非空
curl -s "$DOWNSTREAM_URL/.well-known/agent-card.json" | head

# 1. 启动（回调续跑必须开 push-notifications；主仓默认不依赖外部意图/任务数服务）
export LLM_API_KEY=... LLM_API_BASE=... LLM_MODEL=... LLM_SSL_VERIFY=false
#    自定义 header 鉴权形态（网关用 userId/token，对齐 docs/模型Header鉴权配置_修改方案.md）：
#    export LLM_API_KEY=<token同值> LLM_HEADER_USERID=... LLM_HEADER_TOKEN=...
#    —— SDK 原生客户端强制 api_key 非空，apiKey 填 token 同值：出网
#       Authorization: Bearer <token> + userId/token 双发（网关容忍多余 Bearer，2026-09-03 确认）；
#       userId/token 进 moa.llm.headers，空值不发送
java -jar target/moa-agent-0.1.3-exec.jar \
  --moa.orchestration.candidate-pack=./config/candidates.yaml \
  --spring.config.additional-location=file:./config/remote-agents.yml \
  --openjiuwen.service.a2a.push-notifications=true
# 2. 使用下方 custom_rest SSE 接口发起“先查容量，再分配50分钟工时给李四”。
# 预期：先候选选择，再完整规划确认；确认前不调用下游服务。
# 3. 同 conversation_id 回复候选编号（如 1）或唯一名称，再回复“确认执行”，验证串行执行与结果汇总。
# 4. 回复“拒绝”应结束计划且不执行任何任务；无候选任务应如实展示无法办理。
# 自动化报文和完整时序见 StageFlowIT。
```

### FE：前端事件 custom_rest 对接（curl SSE，真实 LLM）

```bash
# 1. 启动（同上文启动命令；custom-rest 端点随 query-path 配置自动激活）
# 2. 发起流式会话（前端 buildRequest/buildSSEPath 同款）
curl -N -X POST "http://127.0.0.1:18098/v1/mock_project_id/agents/moa-agent/conversations/ctx-fe-demo?type=controller&workspace_id=12" \
  -H "Content-Type: application/json" -H "Accept: text/event-stream" \
  -d '{"input":{"query":"先查容量，再分配50分钟工时给李四"},"agent_id":"moa-agent","stream":true,"conversation_id":"ctx-fe-demo"}'

# 预期 data: 行（只看 data:，忽略 event: 行）：
#   {custom_rsp_data:{event:"think_chunk",content:<reasoning 文本>}} → think_end
#   列出规划：todolist_start → todolist_item×N（data:{id,content,status,risk,candidates,execution_strategy,result}）→ todolist_end
#   单项执行：todo_start（data:{id,status:"RUNNING",result:""}）→ todo_end（data:{id,status,result}）
#   快路径仅列一次 PENDING 清单；执行开始/结束不重发清单，前端按 revision + data.id 合并状态
#   候选选择或风险确认：interrupt_start{content:<问题文本>,stage_kind:<阶段>,plan:<计划>}
#   整单确认仅由 stage_finalize 的 plan_confirmation 发起；模型不复述确认，阶段轮仅输出固定进度
#   原始 llm_output/llm_reasoning 不输出到前端；task_input_required 只表示等待，不能再创建确认卡片
# 3. 中断后续跑：同 conversation_id 重发一次 POST，query 换用户答复（如 "1"）——bridge 自动续
# 4. 终答：final_answer_chunk{content:<汇总文本>}，随后 task_completed 帧收官
```

## 人工验收重点

- 候选绑定与全计划风险确认完成前，没有业务执行请求发往下游服务。
- 正式计划冻结后串行执行，模型不能直接调用远端工具绕过阶段约束。
- 真实工作流的意图、能力包和下游服务 adapter 参数一致；候选歧义与零候选准确展示。
- 同一会话的下游服务中间输入、意图跳变、旧任务挂起和新任务接续正确。
- SSE 包含思考、任务清单、用户确认和终答事件，内部委派等待不冒充用户交互。

## 排障备忘

### 编排决策日志

正常决策默认输出 INFO，异常/阻断输出 WARN；中断续跑和重复回调缓存等细节使用 DEBUG。
按 `session` 关联请求，再用 `revision` / `todoId` 查看计划和执行过程：

| 标记 | 主要内容 |
| --- | --- |
| `[MOA-INTENT]` | 显式意图命中数量、任务数判断 SINGLE/MULTIPLE/UNKNOWN、候选数量与匹配摘要、快路径资格、分析耗时 |
| `[MOA-ARBITRATE]` | 候选数量、仲裁选中编号和候选摘要、无法唯一判定或调用失败、耗时；不打印原始请求、提示词和模型回复 |
| `[MOA-MATCH]` | 工作流原始条目数、空意图/主动过滤数量、resolver 类型、去重候选数及候选 ID / adapter / intent |
| `[MOA-ROUTE]` | 实际路径 FAST/SLOW/LOCAL/BLOCKED、原因、意图候选数、目录召回数及按 ID 合并后的数量 |
| `[MOA-BIND]` | 每个 todo 的候选数、NO_CANDIDATE / WAITING_SELECTION / BOUND 及绑定结果 |
| `[MOA-REQUEST]` | 快慢路径共用的请求状态初始化；不表示模型规划或任务拆分 |
| `[MOA-PLAN]` | 慢路径阶段工具、阶段变化、任务数、计划是否冻结、是否中断；非法推进的拒绝信息 |
| `[MOA-EXEC]` | 执行准备、等待结果、成功/失败状态；不输出执行参数或业务返回正文 |
| `[MOA-SWITCH]` / `[MOA-SUSPEND]` | 下游服务 not-in-scope 弹回、是否取得最新用户原文、挂起任务数 |
| `[MOA-CALLBACK]` / `[MOA-CARDINALITY]` | 过期回调忽略、任务数服务异常及降级 UNKNOWN 的原因 |

示例（仅字段示意）：

```text
[MOA-INTENT] session=ctx-demo cardinality=MULTIPLE candidateCount=2 fastEligible=false ...
[MOA-ROUTE] session=ctx-demo path=SLOW reason=MULTIPLE intentCandidateCount=2 catalogRecallCount=3 planningCandidateCount=3 ...
[MOA-BIND] session=ctx-demo revision=1 todoId=v1-todo-1 candidateCount=1 outcome=BOUND ...
[MOA-PLAN] session=ctx-demo revision=1 tool=stage_finalize phaseBefore=BOUND phaseAfter=CONFIRMING todoCount=2 formal=false interrupted=true
```

`directFastEligible=true` 表示召回阶段已满足直接快路径条件；`arbitrationRequired=true` 表示还需处理多候选仲裁。
显式意图日志中的 `fastEligible=true` 表示显式命中；最终是否执行快路径以 `[MOA-ROUTE] path` 为准。
快路径日志依次为 `[MOA-ROUTE] path=FAST`、`[MOA-REQUEST] action=begin_request`、`[MOA-EXEC]`，
共用状态初始化不打印 `[MOA-PLAN]`；慢路径也先初始化请求，再由阶段工具推进时打印 `[MOA-PLAN]`。
例如执行类型未安装时会记录 `path=SLOW reason=executor_unsupported`；分析失败记录 BLOCKED，而不是慢路径。
`catalogRecallCount=0` 在快路径表示没有调用召回 SPI；慢路径该字段表示 SPI 的完整返回数量，默认复用本轮路由候选，候选为空才执行目录匹配。`planningCandidateCount` 是经过交接范围等约束后进入规划的候选数量。

新增日志不输出用户 query、工具参数、用户确认内容、鉴权头、资源下载 URL 或完整业务结果；
候选摘要仅含 ID / adapter / intent / kind / risk，最多展示 10 项，总数独立保留。
外部字符串字段截断到 160 字符并替换控制字符，避免长日志和换行注入。
候选意图与会话标识仍属于业务观测数据，应按部署环境的数据访问和日志保留策略管理。
若业务 starter 接入外部意图服务，其请求/响应日志由业务 starter 自己的配置控制，主仓不再提供该开关。

`MOA-CUSTOM-REST` 不输出完整出入站报文，正常请求映射与流事件仅在 DEBUG 输出固定类型元信息；
即使开启 DEBUG 也不打印正文、业务 data 或异常消息片段。错误日志保留 HTTP 状态，前端响应内容不变。

需要观察续跑细节时，可设置：

```yaml
logging:
  level:
    com.moaagent.agent: DEBUG
```

### 常见问题

- 裸跑 `java -jar` 不带 `LLM_API_KEY` 等环境变量时**启动即失败**（非 bug）：`MoaModelFactory.resolveLlmConfig`
  在 bean 装配期急切 `resolveRequired()`，报
  `openjiuwen.service.llm.api-key is required for an outbound LLM agent`（UnsatisfiedDependencyException
  长链淹没真实消息，看链尾 Factory method 'moaAgentHandler'）——须先 export LLM_API_KEY/LLM_API_BASE/LLM_MODEL 三件套；
  dummy 值可拉起（仅装配不调用，对齐 BootSmokeTest 口径）
- 意图识别不符合业务预期：先确认候选包内容；若业务 starter 接管了 `IntentRecognition`，再检查业务客户端的地址、鉴权和响应映射。
- IT 卡 WORKING：查 scripted provider 是否生效、脚本轮次消费数
- 远端调用未续跑：push-notifications 是否开、metadata 是否带 callbackUrl/callbackId
- resume 不认：`message.taskId` 是否在 params.message 内、contextId 是否与首轮一致
- 裸跑 `java -jar` 不带 `--openjiuwen.service.a2a.push-notifications=true` 时远端委派回调续跑
  会静默失效（故验收脚本显式带 flag；属 spec §7 的已记档偏差）
- 事件只在流式路径到达 artifact（body stream:true → _a2a_stream）；invoke 路径 rail 也 fire 但事件不达前端
- `custom_rest` 依赖版本以本模块 POM 为准
- AgentEnvExplorer 前端需支持结构化 todolist_item，并按 revision + data.id 合并 todo_start/todo_end；不能再依赖结束时重发全列表（详见 docs/task-orchestration.md 的前端任务事件协议）
- 阻塞路径（stream:false）不回传终答文本：适配器 unwrapTaskToFlat 的 content 裁剪（spike 标准裁剪，参考实现 extractLastAgentText 未移植）——前端契约只走 SSE
- stub 进程与 SUT 同 classpath 共享 application.yml：query-path 进 yml 后 stub 也会激活 custom-rest
  端点但无适配器 bean，须 `--spring.autoconfigure.exclude=...CustomRestAutoConfiguration` 隔离

请求路由的五个 SPI、策略介入点及统一输入见 [请求路由与分析扩展](docs/request-routing.md)。
