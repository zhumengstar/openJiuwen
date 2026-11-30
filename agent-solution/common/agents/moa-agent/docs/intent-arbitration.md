# 单任务多候选意图仲裁

## 路由顺序

| 输入及分析结果 | 行为 |
| --- | --- |
| 显式 intent 唯一命中 | 保持原直接快路径，不调用召回、任务数或仲裁模型 |
| SINGLE + 一个候选 | 保持原直接快路径，不调用仲裁模型 |
| SINGLE + 多候选 | 在并发召回和任务数分析都完成后，按原始候选顺序调用一次仲裁模型 |
| MULTIPLE、UNKNOWN 或零候选 | 不调用仲裁，保留原慢路径 |
| 可由用户显式候选选择记录唯一解释的“继续”请求 | 优先保留该选择，不让模型覆盖；保持原慢路径确认规则 |

仲裁仅筛选，不规划、不运行条件表达式、不操作下游服务。筛选结果只有一项时仍按快路径无条件委派；
筛选出两到三项表示一个目标存在多个相关业务选项。执行器均支持时进入运行时直接选择分支，不调用规划模型，不逐项执行这些业务。
下游服务业务授权职责不变，不新增当前智能体执行确认。需要跨任务结果判断的请求仍应进入慢路径。

## 模型输入与提示词

`ModelIntentArbitration` 使用独立模型实例，模型 provider、地址、名称及鉴权配置复用 MOA 配置；
接口为 `select(RoutingAnalysisInput input, List<CandidateCard> candidates)`。
任务数判断与仲裁收到相同的本轮输入快照；业务可分别注册 Bean 接管，两者继续复用框架线程池、超时与结果校验。
默认模型通过 input.modelData() 获取 query 和服务带出公开投影，不读取私有拒绝指令、token 或完整历史。
不挂载阶段工具，不修改规划消息或回执、不向前端输出仲裁分析内容。

固定系统提示词定义通用的办理、咨询、异常求助匹配规则；用户原文和候选数据在独立 UserMessage 中以 JSON 提供：

```json
{
  "query": "用户原始请求",
  "serviceLeadOut": {"displayedText": "是否需要推荐活动？", "offers": []},
  "N": 2,
  "candidate_list": [
    {"intent_name": "候选1的执行意图", "intent_description": "候选1的能力描述"},
    {"intent_name": "候选2的执行意图", "intent_description": "候选2的能力描述"}
  ]
}
```

`intent_name` 映射 `CandidateCard.intent`，`intent_description` 映射 `CandidateCard.description`。
候选列表不提供敏感资源、整个能力契约或历史结果；服务带出公开投影可含此前展示项的 capabilityId，但仲裁只能返回本次 candidate_list 的数组编号。
肯定回复结合展示内容匹配动作和对象；新请求按新目标匹配，拒绝和咨询不解释为接受执行。

提示词不限定服务领域，也不要求“只要接近就必须选”。核心动作、对象和请求类型需同时覆盖；
多个候选同等合理或缺少业务子类型时，保留最相关的 1～3 项供用户澄清；只有没有相关业务才返回 -1。
不因候选描述中泛泛提及某项业务，就将通用问答、其他核心动作的业务纳入；不足三项不凑数。
例如“我要改期”未明确类型，不应仅凭描述具体程度默认选择某一种；“如何办理”也不应自动触发实际办理。

## 输出与回退

- 接受 1～3 个互不重复的 `1..N` 编号，按相关性排序，用英文逗号分隔（如 `2`、`2,5`、`2,5,1`）；没有相关业务时单独返回 `-1`。
- 允许首尾及逗号周围空白，不接受解释、JSON、Markdown、前导零、重复编号、超过三项、`-1` 与编号混用或工具调用；非法结果整体拒绝，不截断或猜测修复。
- 内部 `IntentArbitration.select` 返回 `List<Integer>`：空列表表示 -1，否则是原召回数组从 1 开始的编号（不是 CandidateCard 的字符串 id）。Router 校验非空元素、唯一性和范围；自定义 SPI 可返回全部候选，不受模型输出最多三项的限制。
- 自定义 SPI 返回超过三项时进入慢路径，不截断、不作为仲裁异常处理；路由日志原因为 `arbitration_candidate_limit`。慢路径使用原始 query 调用 CapabilityDiscovery，以其结果作为规划候选。模型仲裁仍最多输出三项，快路径选择仍只接受两到三项。
- 返回一项：`arbitrated_single`，取原 CandidateCard 走快路径，保持 ID、adapter、intent、risk、outputs、resource 不变。
- 返回两到三项：`arbitrated_multiple`，按仲裁返回顺序保留原 CandidateCard；执行器均支持时走 `FAST_SELECT`，运行时直接展示候选并等待选择，选定后调用原单任务快路径。**不再调用或合并目录召回**。
- 若筛选集合存在未安装的执行器，则进入慢路径并按原始 query 召回；选择恢复时也会检查所选执行器是否可用，不能直接发出不受支持的委派。
- 返回 -1：`arbitration_no_match`，进入慢路径并调用 CapabilityDiscovery；-1 不被解释为选中某个兜底能力。
- 越界、格式错误、模型异常、超时、线程池拒绝：`arbitration_unavailable`，同样回退慢路径，不能用默认第一项放行。
- 调用线程被中断时保持线程中断标记，按现有 `analysis_interrupted` 阻止新任务执行。
- 仲裁无匹配或失败时走慢路径召回，不将失败当作业务成功。规划候选仅取 CapabilityDiscovery 的结果；任一 todo 无候选都会拒绝整份规划。不会硬截取原候选前 3 项掩盖失败。

例如“我要改期”召回 11 项时，模型应保留线上会议改期和现场会议改期对应的原始编号，
而不是因未指定卡种返回 -1。前端只展示这两项并重新编号为 1/2，仍支持完整名称输入。
直接选择分支不经过 stage_plan、stage_bind_next 或 stage_finalize；用户选择不等于替代下游业务授权，高风险操作由下游服务的业务校验与确认负责，与原直接快路径一致。慢路径的整单确认规则不变。

### 无规划模型的直接选择

```text
SINGLE + 仲裁保留 2～3 项 → SELECTING → interrupt_start
  → 用户选择 → 单个 todo → 快路径委派 → 下游服务中断/完成
```

- 首次只输出 `interrupt_start`，`stage_kind=fast_candidate_selection`，包含编号、名称、描述、questions 与 interrupt_id；候选还不是已执行任务，因此不提前发 todolist。
- `FastCandidateSelection` 将原请求、候选顺序及选择凭据保存在会话的 StagePlan，恢复后不重新召回或排序。
- 接受编号、唯一完整名称、执行意图或 candidate ID，复用慢路径的 `CandidateSelection` 解析逻辑。同名或越界输入重新展示原选项，不调用模型、不执行；回包必须关联当前 interrupt_id。
- 选定后仅创建一个 todo，以原请求（不是用户回复的“1/2/3”）和选中 CandidateCard 委派。依次输出 todolist_start/item/end、todo_start，最终完成输出 todo_end。
- 内部工具 `moa_fast_select` 只用于恢复中断，不向规划模型开放；重复、过期或伪造凭据不能再次发起委派。选择恢复按会话串行校验与消费。
- 这里只消除了仲裁之后的规划模型调用，仲裁仍调用一次模型；任务数判断配置为 MODEL 时也仍有独立模型调用。
- 用户明确选择会记入候选选择历史；后续“继续”的既有路由与慢路径确认规则不变，不据此认定旧工作流已恢复。

## 超时与隔离

任务数判断可选 HTTP 或 MODEL，均与意图服务召回并发；等待双方完成后才判断是否需要仲裁。
配置及与参考实现的顺序差异见 [任务数判断与并发对比](task-cardinality.md)。

`moa.orchestration.arbitration-timeout` 默认 10s，环境变量为 `MOA_ARBITRATION_TIMEOUT`。
这是并发意图/任务数分析之后的独立预算，不挤占 `analysis-timeout`（默认 5s）；总路由等待最多约两者相加。
模型调用同时传入该超时。仲裁使用独立、有界线程池和队列，超时请求取消并清理队列，不占用意图分析工作线程。
底层客户端是否立即终止网络调用取决于其超时/中断实现；迟到的模型结果不会改变已经返回的路由决策。

`moa.orchestration.arbitration-max-tokens` 默认 1024，环境变量为 `MOA_ARBITRATION_MAX_TOKENS`，必须为正整数。
该值传给模型调用的 `maxTokens`，替代原先硬编码的 32，给推理模型留下生成最终编号的预算；
最终正文按 128 字符上限和上述最多三个编号的协议校验，不能从 reasoning 中提取编号或默认选中首项。
模型任务数判断同样改用独立配置 `cardinality-max-tokens` / `MOA_CARDINALITY_MAX_TOKENS`（默认 1024）。
意图仲裁的 thinking 由 `moa.orchestration.arbitration-thinking-enabled` / `MOA_ARBITRATION_THINKING_ENABLED`
独立控制，默认关闭；该配置只作用于仲裁模型，不影响主 Agent。关闭时通过专用模型请求参数
`enable_thinking=false` 传递，provider 需支持该字段；无论是否开启，都只读取最终 content，不从 reasoning 中猜测编号。
provider 无法关闭 thinking 时，`BusinessResultExtractor` 统一移除 content 开头的一个完整、非嵌套
`<think>...</think>` 块（允许块前后空白），再按原有编号协议及 128 字符上限校验剩余正文。
只含思考、未闭合、嵌套或重复的块仍失败；不截取普通说明中的编号，不读取独立 `reasoning_content`，
也不改写业务正文中的标签。仲裁 DEBUG 预览只记录提取后的正文，不记录已剥离的思考块。
1024 不是所有模型均足够的保证。若仍因 length 截断，可按实际模型调整预算；若随后触发超时，需另行评估
`arbitration-timeout` 或任务数判断使用的 `analysis-timeout`，增加 token 预算不会自动增加时间预算。

慢路径首次规划时，`RequestCapabilityRail` 将原始请求和带有“非指令”边界说明的候选数据合并为
同一条 UserMessage，序列为 system → user，而不是 system → user → user。
不把候选数据提升为系统指令，不伪造 assistant 消息。模型上下文同步保存这一条合并消息，
仍清理旧请求与历史候选、限制可用工具，且只在新请求的 RESET_CONTEXT 标记开启时重建。
StagePlan 中的原始 request 不变，后续工具调用与恢复消息不被反复重写。

## 日志及验证

- `[MOA-INTENT] directFastEligible/arbitrationRequired` 区分直接命中与需进一步仲裁。
- `[MOA-ARBITRATE]` 输出 begin、SELECTED、SHORTLISTED、UNRESOLVED、UNAVAILABLE 或用户选择优先的 SKIPPED。
- `SHORTLISTED` 记录 `selectedCount`、原召回编号 `selectedIndices` 和筛选候选摘要；执行器支持时后续 `[MOA-ROUTE]` 为 `path=FAST_SELECT reason=arbitrated_multiple catalogRecallCount=0`。
- `[MOA-FAST-SELECT] action=await_selection/selected/ignore_stale` 记录等待、选定与过期回包，不打印请求正文或用户输入。
- INFO/WARN 记录候选数量、选中编号、候选摘要和耗时；不记录原始请求、提示词、原始模型回复和认证信息。
- 最终分流以 `[MOA-ROUTE] path=FAST/SLOW` 为准；模型仲裁后的快速执行不等于整条请求零模型调用。

### 定位 UNAVAILABLE / IllegalArgumentException

Router 的 `errorType=IllegalArgumentException` 只是异常类型，不能据此断定模型输出错误。
先按同一个 `session` 查找 `[MOA-ARBITRATE-MODEL]`（Router 将会话标识传入仲裁线程的 MDC，结束后恢复）：

| stage / reason | 含义 |
| --- | --- |
| input / invalid_input | 原请求为空或候选不足 |
| invoke / model_call_failed | 模型客户端调用抛异常，尚未取得可校验的 AssistantMessage；检查模型参数、服务或客户端 |
| validate / missing_response | 返回消息对象为空 |
| validate / unexpected_tool_calls | 回复包含工具调用，违反仅返回整数的协议 |
| validate / empty_content | 正文为空或全空白 |
| validate / content_too_long | 正文超过 128 字符校验上限 |
| validate / invalid_format | 不符合最多三个逗号分隔编号或 -1 的协议，例如解释文字、Markdown、JSON、四个编号 |
| validate / integer_overflow | 数字超出 Java int 范围 |
| validate / index_out_of_range | 编号超出候选数量 |
| validate / duplicate_index | 编号重复 |

校验失败的 WARN 同时记录 `contentLength`、`toolCallCount`、`reasoningLength`、`finishReason`，不打印正文。
`finishReason` 仅输出已知结束原因，其余归为 `other`，避免未知字段混入敏感数据。
例如 `empty_content + reasoningLength>0 + finishReason=length` 可提示检查输出 token 预算与推理模型行为，
该组合表明消息在长度限制处结束且未生成最终正文，应优先排查输出预算，而不是放宽解析格式。
调用的最大输出 token 数已从固定 32 改为可配置的默认 1024；正文长度上限为 128 字符，两者不是同一个限制。

需要查看实际正文时，在测试环境临时添加如下 Spring Boot 配置并重启：

```yaml
logging:
  level:
    com.moaagent.agent.routing.arbitration.ModelIntentArbitration: DEBUG
    com.moaagent.agent.routing.IntentRouter: DEBUG
```

- 模型日志中的 `contentPreview` 为正文前 512 字符的 JSON 转义预览，`truncated` 标识是否截断；不打印请求、提示词、推理正文或工具参数。
- Router 的 `failureStack` 只记录调用栈帧，帮助定位异常抛出位置，不附加可能含凭据的 SDK 异常消息。只需正文时可不开启 Router 的 DEBUG。
- DEBUG 正文仍可能包含模型回显的敏感内容，截断不等于脱敏。仅在受控环境短期开启，注意日志访问与留存，定位后恢复 INFO；不要全局开启 DEBUG。
- 日志增强不改变失败回退规则，仍保留全部候选进入原有慢路径处理。

测试覆盖候选原序编号、严格输出校验、超时取消、单/多/未知任务数、显式意图优先、历史选择优先，
以及双运行时 SSE 中“唯一选中即委派”“噪声召回缩减为相关业务后澄清”和“未选中保留原编号澄清”。脚本模型测试验证协议与链路，不替代真实模型语义评估。
