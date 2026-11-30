# MOA 任务编排

## 范围和入口

MOA 根据当前能力目录识别请求、召回候选、生成及确认计划，并通过已安装的执行器推进任务。
同一个 MOA 可作为用户入口，也可作为其他智能体委派的领域智能体；编排能力不绑定部署层级。
本文描述路由、阶段状态机、执行授权及前端事件；意图切换详见 [意图切换](intent-switch.md)，
本地业务执行详见 [原生 Skill](native-skill-agent.md)。

唯一入口为 `MoaRuntimeAutoConfiguration` → runtime 原生 `JiuwenCoreAgentExtHandler` → DeepAgent，托管在 agent-runtime-java。
统一使用阶段编排，不把全部远端工具交给模型自行选择执行。`enableTaskPlanning(false)` 关闭框架内置 Todo 规划；
阶段规划由显式注册的 `StagePlanningRail` 管理。
AGENT／WORKFLOW 使用 A2A 委派，SKILL 使用已配置的本地 Skill 委派；未安装的执行类型明确失败。
真实能力目录、意图服务及下游业务正确性需要在对应环境联调。

例如，入口 MOA 可以同时调度工作区工作流和支持 MOA；支持 MOA 又可用自己的目录执行本地 Skill，
或由 Skill 调用 versatile 工作流。以下“当前 MOA”“下游服务”分别指本次编排者及其受托执行者，
业务应用通过各自的能力目录和服务注册确定这些调用关系。

## 功能模块

源代码根目录：`src/main/java/com/moaagent/`。

| 目录 | 责任 | 实现边界 |
| --- | --- | --- |
| `agent/discovery` | 能力卡、完整请求召回、模型候选可见性 | `CapabilityDiscovery` 可替换为企业 ARD 适配；默认 YAML 目录与确定性关键词召回 |
| `agent/planning` | draft、逐项绑定、全计划确认、冻结、串行推进、任务清单事件 | 状态机而非仅提示词约束；最多 32 项 |
| `agent/execution` | 按资源类型分派、资源准备、A2A 请求 | AGENT / WORKFLOW 共用执行器；ZIP 大小/路径/SHA-256 校验 |
| `agent/routing` | 路由入口、交接校验、请求级分析与执行分派 | IntentRouter、RoutingServices、IntentRoutingRail；有界线程池、总体超时 |
| `agent/routing/policy` | 业务分流策略与默认算法 | RequestRoutingPolicy、DefaultRequestRoutingPolicy |
| `agent/routing/context` | 分析输入、意图交接、模型上下文投影 | RoutingAnalysisInput、IntentHandoff、ModelContextContributor 及默认实现 |
| `agent/routing/selection` | 快路径候选选择与用户选择记忆 | FastCandidateSelection、CandidateChoices |
| `agent/routing/recognition` | 意图识别接口与默认实现 | IntentRecognition、PackIntentRecognition |
| `agent/routing/cardinality` | 任务数判断接口、结果与默认模型实现 | TaskCardinalityAnalysis、TaskCardinality、ModelTaskCardinalityAnalysis |
| `agent/routing/arbitration` | 候选意图仲裁接口与实现 | IntentArbitration、ModelIntentArbitration |
| `agent/continuation` | 识别下游切换结果、保存当前 MOA 挂起记录 | 不提供选择恢复或推测性接续关联，不引入 handoff 依赖或快照协议 |
| `agent/conversation` | 会话上下文 | 公共运行时不保存外部意图服务专属历史；业务适配器自行管理其状态 |
| `agent/carryout` | 会话执行账本、挂起任务只读展示与查询 | 会话内去重；最多保留最近 200 条执行记录，挂起记录独立保存 |
| `agent/interaction` | 通用前端事件输出、思考与用户交互通知 | EventEmitters、FrontendEventType、ThinkingEventRail、InterruptEventRail、CandidateSelection（共用候选编号与答复解析） |
| `agent/support` | 模块共享的序列化辅助 | Json，不承载业务决策 |
| `runtime` | 属性、DeepAgent 装配、运行时原文桥接 | 不修改父目录依赖源码 |

业务实现统一位于 `agent` 下，不再保留平行的 `l1` 源码目录，也不再按 rail/tool 实现技术聚合。
单元测试按同样功能包布局；新链路集成测试位于 `src/test/java/com/moaagent/it/staged`，
跨模块测试辅助类位于测试源码的 `support`，候选夹具位于 `src/test/resources/fixtures`。`agent` 下的类按功能命名，不体现部署层级；
运行时装配、配置和候选资源按机制职责组织，不指定智能体的组网层级；具体拓扑由部署应用确定。
目录合并保持阶段工具名称、会话状态键及对外协议不变。

后续清理已删除未装配的旧候选模型、旧召回工具及其专属候选包和测试资源。
召回算法测试迁入当前 `agent/discovery`，统一使用带风险等级与资源类型的 CandidateCard。
默认召回读取部署指定的候选包；框架默认使用 `candidates/empty.yaml`，不向公共运行时引入领域能力或局点意图客户端。

各阶段共用请求级候选快照；委派、中断恢复、会话账本及服务带出按各自职责衔接。
没有把这些实验工程作为运行时依赖，也没有直接启动实验中的 mock 意图服务。

## 路径与状态机

### 快路径

1. `{"query":"查容量","intent":"cap.workspace.capacity.query"}` 中的 intent 必须唯一命中受信任目录的 ID 或 intent。
2. 显式意图按调用方约定表示明确单任务，跳过两个分析服务；不要为多任务请求附带显式单任务 intent。
3. 默认策略同时提交意图识别和任务数分析；意图识别、任务数判断及后续仲裁接收同一轮服务带出快照，默认分析模型只使用公开投影。业务路由策略可先读取识别结果再决定是否调用默认策略。SINGLE + 唯一候选直接进入快路径。
   SINGLE + 多候选先进行模型仲裁，筛出一项后进入快路径；筛出两到三项且执行器均支持时进入 SELECTING，由运行时发起选择后执行单任务快路径，不调用规划模型，不再合并目录召回。
   直接选择用 `interrupt_start / stage_kind=fast_candidate_selection`，选定前不发任务清单；选定后只创建一个 todo，下游仍收到原始请求而不是选择编号。
   -1 表示无相关业务，非法输出、超时或异常表示仲裁不可用，这些情况进入慢路径，按原始 query 调用 CapabilityDiscovery 重新召回规划候选。
   用户已明确的“继续”业务选择优先于模型仲裁，继续保持原有慢路径确认；详见 [意图仲裁](intent-arbitration.md)。
4. 多候选、MULTIPLE、UNKNOWN 均进入慢路径，不用字符串猜测任务数。
5. `beforeInvoke` 直接生成 `a2a_delegate` 中断，最终回调直接终答；初次调用与恢复均不调用 LLM。
6. 快路径的高风险业务授权由下游服务承担；当前 MOA 的整份规划确认用于慢路径。

意图识别失败、整体超时或分析队列满：说明不可用，不执行、不复用上轮候选。
任务数服务未配置或不可用：UNKNOWN，保守进入慢路径。
有界池为 4 个工作线程、64 个排队项；路由器随 Spring 生命周期关闭。

### 慢路径

MOA 系统提示词仅定义通用编排职责，不预设行业、业务类型或参数名称。任务按用户目标与能力边界拆分，
保留对应的执行对象、输入参数、作用范围、输出要求和限制条件；同一目标的多候选是替代选项，而不是多个必执行任务。
当前 MOA 负责跨任务顺序、依赖、条件和执行状态；具体业务校验、参数采集及服务内部交互归下游服务，不能凭常识虚构流程。
文档中的工作区、分配工时等示例仅用于业务联调和回归，不构成通用系统提示词的行业假设。

```text
完整请求召回 → EMPTY → stage_plan → BINDING
  → stage_bind_next（重复；多候选中断选择，无执行副作用）
  → BOUND → stage_finalize
  → CONFIRMING（存在 HIGH 时，确认整份最终规划）
  → READY → stage_execute_next → EXECUTING
  → 最终回调 → READY / COMPLETED / FAILED
```

- 所有慢路径（含 COMPOSE 交接和快路径不支持时的回退）在模型规划前调用 CapabilityDiscovery，输入包括原始 query 和本轮路由候选；默认复用路由候选，候选为空才匹配目录，规划只使用 SPI 返回的快照，交接范围可进一步收窄。
- stage_plan 必须为每项 todo 关联至少一个召回候选；任一项无匹配，整份规划拒绝提交，不发布部分清单、不执行已匹配任务，也不静默删除用户目标。
- 每项 todo 必须显式提供非空且无重复的 candidate_ids，全部来自本次召回。缺失或非法时整份 stage_plan 失败；单候选自动绑定，多候选由 stage_bind_next 交互澄清，绑定及恢复期间不再次召回。
- 风险取模型声明与已绑定能力风险的较高值，模型不能降低目录风险。
- 确认只接受当前中断的明确肯定答复：确认、确认执行、确定、是、好、好的、同意、ok、yes；英文忽略大小写，两端空白忽略。“拒绝”终止整个规划，否定、疑问或附带改参的表达不能授权。
- 所有任务先完成绑定，再允许任何执行。执行期间不能重新规划、改绑或传入新的执行参数。
- 模型只看得到 `stage_plan / stage_bind_next / stage_finalize / stage_execute_next / stage_status`。
- 即使模型强行发出远端工具、文件工具或其他工具调用，阶段闸门也会拒绝。
- `stage_plan` 必须用 `candidate_ids` 显式关联各任务的语义召回候选；ID 必须来自本请求已召回集合。
  多任务时，每项 `query` 必须是该子任务独立的动作、对象、参数和适用约束；例如“先查下容量，再分配50分钟给李四”
  应分别登记“查询本人工作区容量”和“分配50分钟给李四”。`key`、候选或风险不同不能代替内容拆分。
  清单 `data.content` 与后续下游委派的 `query` 都取自该子任务的 `query`，不是两个独立展示/执行字段。
  单任务固定使用用户原文，保留模型基于本轮上下文选择的有效候选；不会覆盖为整个召回集合。
  模型可以确定唯一候选时直接绑定；仍有歧义时提交多个 ID，由后续绑定交互澄清。
- 工具调用凭据、待恢复调用和阶段状态持久化在 Session；重复回调不重复发起业务。
- 多项 `query` 去除空白后重复完整原请求时，`stage_plan` 返回 `UNSCOPED_SUBTASK_QUERY`，不写入计划、不发出清单或委派，
  模型需修正拆分后重新提交。WARN 仅记录 `reason=repeated_request_query` 与数量，不打印原文。
  这是针对照抄整句的确定性校验，不是通用语义判定器；同义改写后的错误拆分仍需模型质量评估。
  不按标点机械切句、不使用候选名称覆盖执行请求，也不禁止用户明确要求的重复独立任务。
- 每个新请求重新建立候选集合并替换模型历史消息；原会话账本和挂起列表独立保留。
- 下游中间交互由运行时转发，只有最终结果才推进 RUNNING 项。

### 跳变与接续

意图切换是 MOA 的通用路由能力。本地候选优先、无匹配上抛、应答 SPI 和循环上限
见 [意图切换](intent-switch.md)。以下描述下游 versatile 返回信号时的编排行为。

识别当前依赖源码 `HandoffSignals.TYPE_NOT_IN_SCOPE` 的标记：

```json
{"type":"versatile_handoff_not_in_scope","handoff_type":"T","intent":"可选","domain":"可选"}
```

标记本身通常不含新用户原文。`IntentRoutingRail` 收到切换信号后，通过只读 `RequestContextAccessor`
按需读取 runtime 本次请求快照的最新用户消息，不再通过 rawInputs 或 run_context 中转原文。
`userInputs[toolCallId]` 保持为原始远端结果；快照不可用时仍可使用切换信号内的 query/user_query。
`LocalDelegationRail` 仅适配本地 Skill 父子中断标识，不干预运行时对下游中间交互的透传。

1. 校验回调属于当前 pending tool call。
2. 当前计划内 DRAFT / BOUND / PENDING / RUNNING 全部标为 SUSPENDED，已完成项保持完成。
3. 独立保存任务 ID、原始 query、候选描述、原计划版本和是否已发起执行；从最新用户原文重新进入意图分流。
4. 跳变后立即发出 `final_answer_chunk`，`data.kind=suspended_tasks`；任务清单变化时刷新，显式查询时可重复展示。
5. 挂起清单只读展示，不提供选择恢复按钮、恢复报文或按挂起 ID 定向调用的能力。
6. 后续用户输入仍走正常意图路由；路由到同一下游服务后，由下游自行识别是否命中原细化工作流并接续等待节点。
7. 当前 MOA 不知道下游等待节点需要的下一输入，也不因 query、adapter 或候选 intent 相同而认定已接续、已完成或移除旧记录。

若既无运行时新原文、结果也无 `query/user_query`，或只能找到原业务请求，则只挂起并请求用户重发，绝不自动重放原操作。
SUSPENDED 只表示 当前 MOA 放下原计划，不发送远端取消请求，也不管理下游工作流的等待节点。
原生单任务串行委派复用同一 conversationId；是否命中原细化工作流由下游服务判断，无需引入 handoff 或 snapshot metadata。
清单是 当前 MOA 的挂起观测记录，不是下游工作流的实时状态；当前结果协议没有旧工作流的确定性完成关联，不能擅自销账。
领域内信号 `versatile_handoff_in_scope_intent_change` 同样挂起旧计划，优先用返回的 `intent`
及用户原话匹配当前候选；有匹配则正常分发，无本地匹配且带非空细化 `intent` 时，
兼容委派回原 RUNNING 任务的远端 Agent/Workflow，不根据信号改写 adapter。
`intent` 与最新 query 写入新 `a2a_delegate` 业务消息；任务 ID／版本保留在运行时上下文；信号的 domain/adapter 不能改变目标端点。
缺少新原文时只挂起并提示，不重放；没有本地匹配且无法复用原控制器路由时默认上抛，
可通过 UnmatchedIntentHandler 为顶级入口定制终态应答。未知细化意图仅建立原下游服务上的请求级 HIGH 能力卡，
不继承旧执行资源、不扩充全局目录；已知且唯一匹配原 adapter 的能力复用其资源。快路径业务授权仍由下游服务承担。
完整前端报文、边界和验证说明见 [挂起任务与接续](suspended-tasks.md)。
进程重启后的接续能力取决于运行时 Session/checkpointer 的持久化配置；本项目不额外引入全局内存会话表。

### 服务带出

服务带出统一由 `ServiceLeadOutCoordinator` 处理，协议、业务 SPI 和生命周期见 [服务带出](service-lead-out.md)。
完整规划成功后，默认 Resolver 依次考虑原生响应元数据中的显式 `leadOut` 建议、独立只读 Skill、规则。
入口 MOA 可通过 `service_lead_out` 事件展示建议；受托 MOA 可配置为只写响应元数据，由上层统一展示。
不再根据会话办理次数推荐服务，也不对“常用业务”“推荐服务”等查询进行固定短路；这些输入按正常意图路由处理。

### 执行账本与挂起任务

`SessionLedger` 仅用于任务状态管理和结果追踪，不参与服务推荐。
执行开始记录 taskId、候选 ID、名称、adapter、输入、时间与 RUNNING；最终回调更新 SUCCEEDED / FAILED，意图切换更新 SUSPENDED。
相同 taskId 不重复记录；后续请求成功只更新本次执行记录，不推测旧挂起记录已经恢复或完成。
挂起任务仍支持只读展示与查询，展示内容未变化时不重复通知，不提供操作按钮。
账本包含业务输入，部署时需复用企业会话数据访问与保留策略；不会把账本原文自动回灌给模型。

### 候选标识与用户选择

候选 ID、展示名称和执行意图分开管理：

| ID | 展示名称 name | adapter | 下游 intent |
| --- | --- | --- | --- |
| cap.meeting.online.reschedule | 线上会议改期 | versatile-workspace | 线上会议改期 |
| cap.meeting.onsite.reschedule | 现场会议改期 | versatile-onsite | 现场会议时间调整 |

- 该测试示例中，现场会议执行意图为“现场会议时间调整”，展示名称为“现场会议改期”。
  不做同域模糊去重；不同工作流应登记独立候选，不能仅凭名称相近合并。
- 已知 adapter/intent 返回本地 `cap.*` ID；慢路径将本轮解析的候选传给独立的 CapabilityDiscovery，由该 SPI 决定最终规划范围，默认实现保留这些候选。
  未登记意图由当前 MOA 按 adapter/intent 生成稳定 ASCII `cap.dynamic.<UUID>`，不再拼接中文到 ID；
  全局意图分析和领域内跳转共用该生成规则。其名称、描述和执行 intent 仍保留中文，未知风险仍为 HIGH。
- 工作流响应按候选 ID 去重，重复条目即使描述不同也不会重复列出；不同 adapter 的同名意图不能合并。
  本地目录加载时拒绝非 ASCII ID 和重复 adapter/intent，避免同一路由登记多个 ID。
- 候选中断展示 `1. 线上会议改期 / 2. 现场会议改期`，接受 `1/2`、完整且唯一的名称、执行意图名或完整显示标签。
  内部完整 ID 仍可作为程序回传值，但不出现在候选问题的可读选项文案中；多任务规划的 `candidate_ids` 不受影响。
- `questions[0].options` 每项含 `label`（编号与名称）、`value`（编号字符串）、`candidate_id` 和 `description`。
  文本出口按“编号＋名称、下一行说明”分段显示 description，卡片前端应将 description 作为详情展示而不是只渲染 label。
  能力目录中的 description 仅说明自身业务内容与适用范围，不罗列其他业务的排除说明，也不包含引导选择的交互话术；描述不由模型补造。
  MOA 通用提示词不内置卡种等行业概念，仅约束目标、对象、参数与执行范围。
  前端按钮可提交 value 或 candidate_id，用户也可手工输入名称；同名匹配多个、越界编号或不完整名称时重新澄清，不默认选第一个。
  编号来自当前 todo 持久化的候选顺序，跨轮和 Rail 重建不重新排序；仍要求关联原 interrupt_id。
- 编号只用于候选选择，不是业务授权。慢路径选完高风险业务后仍需整单“确认执行”；FAST_SELECT 与原快路径一致，业务校验和确认由下游服务承担。
  新标识规则只影响新建候选；旧会话已保存的候选与待处理编号不迁移、不重排。

### 用户澄清选择与后续业务指代

“我要改期 → 用户选择线上会议 → 中途查容量 → 继续改期”需要保留用户已经澄清的业务语义，
不能在清空模型历史后，把“继续改期”擅自改写成“现场会议时间调整”。

- `CandidateChoices` 仅在单任务多候选中断收到合法用户选择时，保存请求主题及所选 adapter/intent。
  不保存工作流节点、旧执行参数、结果或恢复报文；记录按会话持久化、去重，最多保留 32 条。
- 当前为 SINGLE、无显式 intent 且输入以“继续/接着”开头时，比较去掉有限前缀后的请求主题。
  例如“我要改期”与“继续改期”均为“改期”；仅在历史选择和当前召回路由均唯一匹配时收敛候选。
  显式新 intent 优先，明确“继续现场会议改期”、多任务、裸“继续”、冲突选择或匹配失败都不套用历史偏好。
  这是受限指代规则，不承诺任意同义表达或复杂语义理解，也不会把未召回的历史能力重新加入目录。
- 命中后记录 `[MOA-REFERENCE] source=user_candidate_choice outcome=RESOLVED`，不记录用户原文。
  仍走新的慢路径计划及既有整单授权，不复用旧授权；下游业务消息收到最新 query／intent；MOA 内部创建新 todoId，conversationId 保持不变。
- 该记忆与挂起任务清单独立：只用于解释用户业务指代，不意味着选择/恢复挂起任务，也不推测下游下一输入。
  是否接续原工作流仍由下游服务判断，旧挂起记录不自动删除。
- 升级前没有存储该澄清记录的历史会话，不会从日志或已挂起记录猜测用户选择；应重新澄清一次。
  完整回归覆盖统一后的两个改期候选、编号选择和模型故意选择现场会议的情形，确认线上会议选择在容量查询之后仍保持。

### 单一确认发起者与展示出口

- 慢路径的整单执行授权仅由 `StagePlanningRail.stage_finalize` 发起，通过
  `interrupt_start(stage_kind=plan_confirmation)` 展示整份计划、确认/拒绝选项和 `interrupt_id`。
  多候选的 `candidate_binding` 是业务澄清，不是额外的执行授权；全低风险仍自动通过。
- `CONFIRMING` 表示计划内容和策略被锁定，但没有获得执行授权，`formal` 仍为 false。
  只有当前中断收到明确肯定答复（如“确认执行”“好的”“OK”）才进入 `READY`；拒绝或等待期间不执行任何任务。
- MOA `PROMPT` 与工具描述统一约束：模型不得自行询问、复述或在思考/附带文本中生成另一份确认，
  不得替用户作答；返回 `READY` 后继续执行而不是再次询问，`REJECTED` 后终止。
- 当模型在无待处理中断的 `BINDING / BOUND / READY` 状态用纯文本提前结束时，阶段 Rail
  将其转回对应的 `stage_bind_next / stage_finalize / stage_execute_next` 调用，使用空参数并经过原有闸门。
  不会将模型文本解释为用户授权，也不会生成任务或修改冻结策略；存在 pendingCall 时不自动推进。
- 阶段推进轮的 `think_chunk` 使用固定进度文案，不展示模型生成的确认文本或思考；正常终答仍保留。
  Custom REST 出口过滤主模型原始 `llm_output / llm_reasoning`，防止模型流片段绕过该展示规则。
  该过滤是前端展示策略，不改写原生 A2A 输出；直接接入 A2A 的客户端应自行选择要展示的事件。
  自定义事件、运行时中断、任务状态、终答及 下游输出保持原通路。
- 前端只用 `interrupt_start` 渲染 MOA 的交互卡片，`task_input_required` 仅更新等待状态，
  不再据模型进度文本生成确认框；恢复仍使用原运行时中断机制。本次未修改前端工程或依赖源码。
- 验证包含故意输出重复确认的脚本模型：绑定、提交和批准后都返回纯文本，仍只出现一次整单确认；
  批准前远端调用为零，批准后继续串行执行，候选澄清、拒绝、高风险闸门和下游输入中断保留。

## 前端任务事件协议

`todolist_start → todolist_item × N → todolist_end` 仅用于列出规划：慢路径在登记、绑定、确认等规划状态变化时输出；
快路径在执行前输出一次正式清单，单项状态为 `PENDING`。执行开始、结果回调和 `stage_status` 查询不再自动重发列表。
`stage_status` 仍向调用方返回完整状态快照。列表的 start/end 不是业务执行的开始/结束标记。

单项执行通过增量事件通知，沿用 `custom_rsp_data` 外壳；`revision`、`phase`、`formal` 为事件顶层字段：

```json
{"event":"todo_start","revision":1,"phase":"EXECUTING","formal":true,"data":{"id":"v1-todo-1","status":"RUNNING","result":""}}
{"event":"todo_end","revision":1,"phase":"COMPLETED","formal":true,"data":{"id":"v1-todo-1","status":"SUCCEEDED","result":"业务结果"}}
```

- `todo_start` 在执行资源准备前发出，因此准备失败也有配对的 `todo_end(status=FAILED)`；远端失败同样为 `FAILED`。
- 下游等待用户输入不结束任务，不发 `todo_end`，后续输入接续也不重复 `todo_start`；最终结果返回后才结束该次执行。
- 意图跳变时，已开始的任务发 `todo_end(status=SUSPENDED)`，只表示当前智能体挂起该次执行，不代表 下游工作流完成或被取消。
  尚未执行的任务不会收到无对应 start 的 end，全部挂起项由只读 `suspended_tasks` 带出。
- 正常会话状态下，重复回调/工具回执不会重复触发生命周期事件；事件输出仍为既有 best-effort 流，不承诺断连重放。
- 前端按 `conversation_id + revision + data.id` 合并增量状态和结果，保留清单中的名称、候选及执行策略；
  `todolist_item` 的 revision 取所在 `todolist_start`。不要用 `todo_end` 推断全计划结束，尚有其他任务时 `phase=READY`。
- 此协议替换执行阶段的全量列表刷新，没有双发兼容模式；本仓库未修改前端工程，前端需同步接入两个新增事件。
  增量数据仍可能含业务敏感结果，不应记录完整内容帧日志。

## 外部接口和配置

### 意图服务

公共实现不依赖意图服务。业务若需要 `question/sessionId/parameters.cls.curValue` 这类协议，
应在业务 starter 中实现 `IntentRecognition`，并自行维护 token、TLS、超时和 `predomain → adapter` 映射。

默认任务数判断使用模型。业务若已有任务数 HTTP 服务，可在业务 starter 中实现 `TaskCardinalityAnalysis`：

```http
POST <business-cardinality-url>
Content-Type: application/json

{"query":"先查容量，再分配工时"}
```

```json
{"cardinality":"MULTIPLE"}
```

结果枚举 `TaskCardinality` 为 SINGLE / MULTIPLE / UNKNOWN。企业若采用其他字段、鉴权或调用方式，
可提供 `TaskCardinalityAnalysis` Bean 替换模型实现；意图识别可独立提供 `IntentRecognition` Bean，两者由 DefaultRequestRoutingPolicy 通过 RoutingServices 组合，业务与默认策略共享本轮缓存。

策略介入点、统一识别参数与缓存行为见 [请求路由与分析扩展](request-routing.md)。

### 企业能力目录

- 默认 `classpath:candidates/empty.yaml` 为空目录；业务应用自行提供能力包，不由框架预置业务或其他领域能力。
- `MOA_CANDIDATE_PACK` 可指定 classpath、磁盘路径或 file URI；外部目录服务可提供 `CapabilityDiscovery` Bean 替换默认实现，无需 `@Primary`。
- 子任务候选由模型显式关联，不再装配 TaskCandidateSelector；详见 [规划候选显式关联](task-candidate-selection.md)。
- 返回值需携带稳定 ID、描述、风险、资源类型与执行路由；语义召回无关键词也可通过 `candidate_ids` 绑定。
- 卡片 `kind` 支持 AGENT / WORKFLOW / SKILL / TOOL，缺省 AGENT；risk 必须显式 LOW 或 HIGH。
- 所有 A2A adapter 名称必须在运行时 remote-agents 中注册。
- SKILL 使用已授权的本地执行器；TOOL 可通过 `ExecutionEngine` 类型执行器注册点扩展。
- 目录可以保留资源描述及既有执行前资源准备／校验，但 A2A 业务消息不下发 ZIP；
  资源传输协议后续按实际需要扩展。

```yaml
candidates:
  - id: workflow.workspace.statement
    name: 工作区流水查询
    description: 查询本人工作区指定时间范围的流水
    kind: WORKFLOW
    risk: LOW
    utterances: [查询工作区流水]
    keywords: [流水]
    versatile: { adapter: versatile-workspace, intent: 查询工作区流水 }
```

所有对外 `a2a_delegate` 业务消息 JSON 包含 `query / intent / idempotencyKey`，三者同级，
不发送 todoId、planRevision 或 executionResource；已配置资源仍走既有执行前准备／校验，不在报文中携带 ZIP。
直接委派的 idempotencyKey 为 `sessionId:todoId`；Skill 的 `call_versatile` 为
`executionId:工具callId:操作名`，同一次执行重放时保持一致，不同任务／操作调用使用各自的键。
该字段仅提供下游去重依据，不会自动建立幂等存储、操作去重或跨多级 MOA 的统一业务操作身份；
下游可选择接入，查询 mock 工作流可以忽略。todoId 是本地任务关联，planRevision 是计划版本，
executionResource 是执行资源载荷，均不是下游幂等的必需字段。
SELECT／COMPOSE 交接的 intent 为空字符串，目标和范围仍通过既有交接 metadata 传递。
任务标识、计划版本、切换计数和服务带出上下文沿运行时状态／metadata 关联；
本地 native_skill_v1 启动仍使用内部执行标识。
下游应明确返回最终业务结果；当前识别 `success=false / ok=false / error / status=failed` 为失败。

### 配置清单

| 环境变量 | 默认值 | 含义 |
| --- | --- | --- |
| MOA_CANDIDATE_PACK | classpath:candidates/empty.yaml | 部署应用的能力包位置，默认无业务能力 |
| MOA_WORKSPACE | moa-agent | DeepAgent 工作区和资源缓存根目录 |
| MOA_ANALYSIS_TIMEOUT | 5s | 两路并发分析总体期限 |
| MOA_ARBITRATION_MAX_TOKENS | 1024 | 仲裁模型输出预算，必须为正整数；最终正文仍仅接受合法编号 |
| MOA_CARDINALITY_MAX_TOKENS | 1024 | MODEL 任务数判断输出预算，必须为正整数；HTTP 模式不使用 |
| MOA_MAX_ITERATIONS | 100 | 慢路径循环上限，覆盖最多 32 项阶段推进 |

LLM、A2A remote-agents 使用运行时配置；业务 starter 自行定义外部意图服务和任务数服务配置。阶段提示词由 `MoaRuntimeAutoConfiguration` 定义，
模型连接与鉴权由 `MoaModelFactory` 处理。已删除旧 `system-prompt`、旧循环次数与模式切换配置；
请移除部署环境中的 `MOA_ORCHESTRATION_MODE` / `moa.orchestration.mode`，这些配置不再控制运行时。

## 验收

```shell
mvn test
mvn -DskipTests package
```

| 场景 | 自动化验证 |
| --- | --- |
| 全绑定、风险确认、拒绝、冻结、串行执行、零候选 | StagePlanningRailTest、StageFlowIT |
| 并发两路、显式免分析、UNKNOWN/多候选不直通、超时取消 | IntentRouterTest |
| 快路径含真实 A2A runtime，初始和回调零模型调用 | StageFlowIT.explicitFastPathUsesRuntimeDelegationWithZeroModelCalls |
| 下游服务中间输入透传、最终跳变、最新原文桥接、快慢旧任务挂起 | StageFlowIT 的 runtimePassesL2InterruptThrough / jumpSuspendsAllRemainingSlowTodos 场景 |
| 跳变进入新慢路径且模型看不到旧候选 | StageFlowIT.jumpToAmbiguousRequestEntersFreshSlowPlanningWithoutOldCandidates |
| 会话隔离、账本去重、阈值提示、显式查询不调用模型 | IntentRoutingRailTest、StageFlowIT |
| AGENT/WORKFLOW 分派、未安装执行器失败、ZIP 安全 | ExecutionEngineTest、ExecutionResourcesTest |
| 默认本地召回、前端协议兼容 | PackIntentRecognitionTest、MoaCustomRestAdapterTest、StageFlowIT |
| 唯一主 Agent Handler、阶段 Rail 与业务配置装配 | BootSmokeTest |

本机测试环境若遇到 `UnixDomainSockets.connect0 / Invalid argument: connect`，可仅为测试 JVM 指定一个不存在的
`jdk.net.unixdomain.tmpdir`，使 JDK 的内部 Pipe 回退至 TCP loopback，例如：

```powershell
mvn '-DargLine=-Dfile.encoding=UTF-8 -Djdk.net.unixdomain.tmpdir=target/no-unix-sockets' test
```

不要创建这个目录，不需要修改业务配置。若企业 Maven 镜像不可达，可按本机网络政策使用临时 Maven settings；
项目 pom 和用户全局 settings 均无需更改。测试采用脚本模型、HTTP stub 和真实运行时协议，不访问真实 LLM 或办理真实操作。

### 单一阶段编排验证（2026-09-10）

删除 legacy Handler、模式条件和属性、旧 Todo/回复采集 Rail、旧系统提示词与专属集成测试夹具。
模型配置抽为 `MoaModelFactory`；所有业务配置统一由 `MoaRuntimeAutoConfiguration` 启用。
共享模型脚本测试迁入 `it/staged`，保留默认召回与前端协议单测；启动测试断言唯一 runtime 原生 Handler 和阶段 Rail。

执行 `mvn -o clean test`（附前述 Windows JVM 参数）：142 项，139 通过、3 失败、0 错误、0 跳过。
外部意图服务与任务数服务适配器已迁入业务 starter，不再作为主仓测试项。
`StageFlowIT` 10 项、启动与模型鉴权测试全部通过，`mvn -o -DskipTests package` 成功。
旧 A2A 集成测试随被移除的运行时一并删除，下面历史记录中的选择器不适用于当前代码树。

### 初次落地验证（历史记录）

新模块测试及相关兼容性验收共 77 项通过，其中新当前智能体模块 53 项、双 runtime 的 StageFlowIT 10 项。
验收选择器如下（Windows 本机可附加前述 JVM 参数）：

```shell
mvn '-Dtest=com.moaagent.agent.discovery.CandidatePackTest,ExecutionEngineTest,ExecutionResourcesTest,StagePlanningRailTest,IntentRouterTest,IntentRoutingRailTest,PackIntentRecognitionTest,com.moaagent.it.staged.StageFlowIT,BootSmokeTest,MoaLlmHeaderAuthConfigTest,MoaCustomRestAdapterTest,FrontendStreamS3IT,FrontendStreamS4IT' test
```

全量测试并非全绿：legacy 的 `FindIntentByWf` 把 `intent` 别名写为空串，与已有 3 个断言不符；
旧 A2A 非流式集成请求还会返回 HTTP 413，连带触发“工作流未收到请求”的收尾断言。
已用修改前 HEAD 的独立归档快照复现意图断言与 CrossDomainS2IT 的 413，确认并非新链路引入。
这些既有问题不在本批次顺手修改；新链路用 `intent_name` 读取真实意图，不依赖旧的空别名。

### 功能目录合并验证（历史记录）

合并到 `agent` 后，先执行 `clean test`，避免旧包的 class 文件掩盖漏改引用。
随后对全部 agent 功能模块（排除已有失败的 FindIntentByWfTest）、staged 集成测试及相关运行时兼容性测试
执行定向回归，共 130 项通过；`package -DskipTests` 成功，产物不含旧业务包的 class 文件。
全量测试仍存在 legacy 意图别名断言、HTTP 413 和工作流未收到请求的收尾断言失败，未扩大本次重构范围修复。

```shell
mvn '-Dtest=com.moaagent.agent.**,!FindIntentByWfTest,com.moaagent.it.staged.**,BootSmokeTest,MoaLlmHeaderAuthConfigTest,MoaCustomRestAdapterTest,FrontendStreamS3IT,FrontendStreamS4IT' test
```

### 旧候选实现清理验证（历史记录）

确认 staged 与 legacy 运行配置均未装配旧候选工具后，删除旧候选实现及专属资源和测试，保留并迁移 5 项召回算法测试。
现有事件及集成测试中的过期工具名同步改为实际装配的 `find_intent`。
清理编译产物后，以下 115 项定向回归全部通过（仍排除已有失败的 FindIntentByWfTest）：

```shell
mvn clean test '-Dtest=com.moaagent.agent.**,!FindIntentByWfTest,com.moaagent.it.staged.**,BootSmokeTest,MoaLlmHeaderAuthConfigTest,MoaCustomRestAdapterTest,FrontendStreamS1IT,FrontendStreamS2IT,FrontendStreamS3IT,FrontendStreamS4IT'
```
