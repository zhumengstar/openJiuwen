# 统一执行进度话术与阶段时延画像

## 边界

基座提供默认中性文案、生命周期、画像选择和播放机制；默认开启，不展示模型推理，
不修改规划、业务判断、确认、中断续接或业务 answer。阶段耗时是估计值，不是调用超时或模型请求参数。

主流程接入 ROUTING_ANALYSIS（召回与任务数的并行等待）、ROUTING_ARBITRATION、MODEL_MAIN、
CONDITION_EVALUATE。条件缓存命中不启动播放。规划补充 CAPABILITY_DISCOVERY（慢路径能力召回）、
TASK_BINDING（当前任务候选处理）、TASK_DISPATCH（真正远端委派前的短提示）。
本地 Skill 统一使用 SKILL_PROGRESS，覆盖接手后的首轮模型等待、内部读取资料、多轮模型及本地操作处理；
不再以 MODEL_SKILL、SCRIPT_BEFORE、SCRIPT_RESULT 分层播报，也不再由父任务发 TASK_DISPATCH/TASK_RESUME。
以上旧阶段枚举仍保留，但不作为本地 Skill 的自动播报入口。
远端下游服务接手后由其自身负责交互，不增加本地 A2A 等待播放器。
当前不覆盖客户端断连即时回调、首个可见 token 自动接管或跨父子全局竞争。

## 两个独立 SPI

### 规划阶段和任务展示上下文

技术阶段仍用于选择时延画像，业务推进状态通过只读 attributes 提供，不增加前端事件类型：

| 字段 | 含义 |
| --- | --- |
| plan_phase / plan_revision | 当前服务端规划状态和版本 |
| task_count / task_index | 任务总数及从1开始的当前任务序号 |
| todo_id | 当前任务标识 |
| task_display_name / candidate_name | 已绑定或唯一候选的能力资产名称 |
| candidate_id | 对应能力标识 |
| action | model_wait、recall、select、evaluate、start、resume |

PlanningNarrationContext 负责从规划提取白名单字段，通过宿主注入模型话术 Rail。
不发送用户 query、业务 answer、metadata、条件原文或 plan.snapshot()。
名称去除控制字符、合并空白并最多展示48个码点及省略号；多候选和未知任务仅给序号，不猜测名称。
能力名称来自部署端资产，应由业务确保适合直接展示，不在该字段中配置工作区等敏感信息。

- 模型等待：MODEL_MAIN 携带 EMPTY/BINDING/BOUND/READY 等实际状态，分别表达规划、准备绑定、
  核对最终规划及准备下一项；READY 仍不能宣称业务已经执行。
- stage_plan：正常拆分等待由模型阶段覆盖；能力召回的真实等待单独使用 CAPABILITY_DISCOVERY。
  慢路径在路由入口按原始 query 召回；独立使用规划器时先调用 beginRequest(session, query)。stage_plan 不从模型拆分结果重新召回，缓存复用不重复调用召回。
- stage_bind_next：校验状态并选定当前任务后，TASK_BINDING 包围候选处理；候选选择中断发出前结束。
- stage_finalize：快速状态变更仍依靠 todolist_*，不人为延长播放；高风险确认由 interrupt_start 展示。
- stage_execute_next：条件检查使用 CONDITION_EVALUATE，只有条件通过且资源准备成功才发 TASK_DISPATCH。
  该短提示只输出首句并同步收尾，不用同步工具作用域伪装完整 A2A 等待。
- 本地 Skill 启动及恢复由 Skill 自己决定展示；父任务不重复播报。远端业务 answer 回调不发“重新执行”提示。

同一受管请求中，相同 MODEL_MAIN 展示上下文只播放一次；下一任务、下一阶段或新恢复请求可再次展示。
去重仅属于展示层、最多记录256项，随请求结束释放，不写入 checkpointer，不控制执行或业务幂等。
工具回执重放和状态查询不触发新的规划话术，真正的候选处理与条件判断仍保持各自生命周期。
ThinkingEventRail 不再维护旧固定阶段文本；阶段话术统一由 Provider/Coordinator 输出，关闭 narration 不恢复旧文本。
基座默认 Provider 提供中性兜底文案，业务可通过 ProgressNarrationOverride 只覆盖部分阶段；
ProgressNarrationOverride 未命中时继续使用默认文案。若业务直接注册 ProgressNarrationProvider，
则完全替换基座 Provider，返回 empty 表示静默，不再自动使用默认文案。

前端继续只处理 think_chunk 的 content 增量和 think_end；当前话术生产者只填充必要的
event/content，不要求前端识别 routing.started 等事件。todolist_*、todo_*、interrupt_start 和交互表单
可按各自职责携带必要结构化数据；未使用的 data、createdTime、latency、plugin 等字段不主动填充。

### Skill 业务进度与输出归属

`SkillNarrationRail` 在执行身份经过 `SkillBoundaryRail` 校验后启动展示，早于首次模型响应。
恢复请求如仍有挂起工具／中断，先处理原回调，不把它当作新业务从头播报。
内部 `read_file`、`list_skill`、`skill_results` 不结束并重播同一业务提示；模型结束也不立即收尾。
同一请求内使用业务上下文去重，而不是每次模型调用都重新播一次。新的恢复请求建立新的展示范围。

Skill 上下文仅包含白名单字段，由 Skill 宿主生成，通用播放层不读取 `SkillSession`：

| 字段 | 含义 |
| --- | --- |
| agent_role | skill（主流程为 main） |
| execution_id / todo_id | 当前 Skill 执行实例及父任务标识 |
| action=prepare | 已接手，尚无业务操作回执；可带已绑定整体任务名称，但不预判 Skill 内部下一步 |
| action=continue | 根据已有业务进展继续处理；不意味着操作成功 |
| last_operation / last_operation_name | 最新已校验结果对应的部署操作及展示标题 |
| action=operation | 本地脚本型业务操作正在处理 |
| action=process_result | 下游服务已返回，正在处理该业务回执 |
| skill_operation / operation_display_name | 已授权操作及其部署展示标题 |

Skill 的整体任务名称来自当前智能体已绑定 `CandidateCard.name`，由本地执行请求传入并保存到 Skill 会话，
恢复时沿用同一名称；它不是用户原文，也不是模型自填名称。展示时去控制字符并限制48个码点，
不传入用户 query、结果、metadata 或脚本参数。内部调用统一使用包含任务展示名称的构造方法；展示名称为可选信息，缺失时使用中性兜底，不阻止业务执行。
阶段／action 用于规则与画像选择，是可选诊断信息，不是要展示给用户的技术文案。
例如已绑定“场地筛选预订”时可显示“正在为您准备「场地筛选预订」的办理。”；名称缺失时显示“正在为您准备办理。”。
整体任务名称只说明当前智能体承接的能力，不代表 Skill 内部已选定分配工时、筛选或预订步骤。
模型尚未给出下一动作时只能使用中性文案，不能提前宣称正在分配工时或预订。

生命周期顺序：

1. Skill 接手 → 立即安排完整业务句子的流式展示，不等模型首 token 或工具选择完成。
2. 读取资料／模型循环／前置脚本 → 沿用当前业务提示，不增加内部层级播报。
3. 已校验并准备执行某操作 → 收尾原提示，发子任务状态；SCRIPT 可选择该操作的业务文案。
4. 交给下游服务 → 本地提示已收尾，不跨中断播放等待话术；下游服务自身交互照常。
5. 下游服务回执返回 → 可按 operation 选择中性的回执处理文案；验证后先收尾，再发 todo_end 和业务脚本 message。
6. 后续模型循环 → 按最新已校验业务进展选择提示；ask_user、确认、取消、终结及异常处收尾。

`NarrationOutput` 是每次调用绑定的展示出口，不进入 checkpoint；`SkillNarrationOutput` 负责添加 Skill 协议。
`LocalSkillDelegate` 为本次 advance 创建父流输出端，Skill 的进度、todo、结果 message、交互展示共用此端，
避免进度直达父流但业务展示仍在子流排队导致乱序。真实返回值、中断恢复凭据、checkpointer 不改。
父 conversation_id 和外部 interrupt_id 由宿主输出端统一处理；返回下游服务／用户交互或结束时关闭，拒绝旧定时器迟到输出。
业务脚本 `message` 仍是经过业务校验的结果话术，与进度 Provider 分工不变。本阶段不新增业务结果／交互模板资源。

共享协调器按 Session 实例隔离请求，Provider 不保存“当前 Skill”，以后不同 Skill Agent 可复用播放设施，
各自注入上下文和输出端；本阶段不实现多资源包注册、Agent 池、动态加载或跨 Agent 的全局展示仲裁。

### 文案与时延

- ProgressNarrationProvider：返回业务完整句子及展示预算/优先级，不含阶段性能估计。
- 话术资源由业务 Provider 或资源位置选择；不再设置全局 `MOA_NARRATION_PROFILE`，规则也不接受 `profile` 字段。
  `profile` 不代表当前意图或任务，删除后可避免把业务分组误解为运行时识别结果。
- StageLatencyProfileProvider：返回整个真实阶段的 expectedDuration 和 continuationAfter。
  可按阶段、候选或 Skill 操作选择本地的跑批/监控快照，不在 resolve 中调用远端服务。

两者使用相同 NarrationContext：requestId、operationId、conversationId、stage 和安全标识属性。
不自动传入 query、模型提示词、answer、metadata 或 Cookie/Token。属性只包含对应入口明确提供的值。
业务 Bean 可按接口覆盖默认实现，不需要同名或 Primary；业务自动配置排在 ProgressNarrationConfiguration 前。
画像每次操作只解析一次，播放期间固定；业务可后台更新快照，新操作才使用新值。
默认实现从配置读取阶段画像；当前没有自动采样、在线学习、按 token 动态预测或内置跑批任务。

## 配置示例

```yaml
moa:
  narration:
    enabled: true
    max-requests: 256
    request-lifetime: 5m
    latency:
      stages:
        ROUTING_ANALYSIS:
          expected-duration: 1s
          continuation-after: 1500ms
        MODEL_MAIN:
          expected-duration: 2500ms
          continuation-after: 4s
```

数值仅为部署示例，需用实际跑批结果替换。expected-duration 是整个阶段的预计耗时；
continuation-after 是允许出现长尾续接句的时点，从阶段开始计时，不得早于 expected-duration。
没有画像时仍立即启动首句，使用保守的1秒预计时长与1.5秒续接阈值，不能把此值当作服务 SLA。
默认基座带有中性进度文案；应用可注册业务 Provider 提供自己的规则资源，
未注册业务 Provider 时使用基座默认文案。

## 完整句子资产

### 两句播完后仍在等待时如何调整

先定位实际阶段，不能仅按最终进入快路径、慢路径或 Skill 来判断：

- demo 的“正在理解您的需求。正在匹配可办理的服务，请稍候。”属于 `ROUTING_ANALYSIS`，不是 Skill 内部模型等待。
- “正在梳理您的办理步骤。正在核对各步骤之间的关系。”属于 `MODEL_MAIN` 的 `plan_phase: EMPTY` 规则。
- 进入 Skill 后准备办理、继续办理等业务进度属于 `SKILL_PROGRESS`。

部署配置 `moa.narration.latency.stages` 控制各阶段时延画像。
业务文案和展示预算由应用的 narration 规则资源提供，修改实际命中的规则即可；
资源路径以部署应用的配置为准。

例如实测主模型阶段经常等待约6秒，可试配（不是新的默认值）：

```yaml
moa:
  narration:
    latency:
      stages:
        MODEL_MAIN:
          expected-duration: 6s
          continuation-after: 8s
```

`continuation-after` 是从阶段开始到允许第二句出现的阈值，不是固定的逐字间隔；增大它会让第二句晚些出现，
也会增加句间静默。`expected-duration` 参与计算句内分片间隔，但单片限制在30～250ms，
不能通过设置很大的预计时长把短句无限拉长；第三句起句间至少等待 `max(500ms, expected-duration)`。

当真实耗时明显超过两句覆盖范围时，应在同一规则的 `sentences` 增加有限的中性续接句，
例如“本次处理仍在进行，请稍候。”，并使 `max-duration-ms` 足以覆盖续接时点。
单独增大预算不会生成新内容，增加语句也不会延长真实业务调用。业务完成后只补完已经开始的句子，
不会为播放尚未开始的续接句而阻塞结果；预算耗尽同样仅收尾已开始的句子。
当前不自动循环、不自动生成新话术。内容耗尽后若前端清空已有文字或不显示等待状态，需要另查前端渲染，
不能单凭没有新的 `think_chunk` 判定后端停止执行。

业务 demo 支持：

```yaml
rules:
  - stage: MODEL_MAIN
    max-duration-ms: 15000
    priority: 10
    sentences:
      - "正在整理本次请求，请稍候。"
      - "本次处理仍在进行，请稍候。"
```

每个列表元素是业务明确声明的完整句子，不靠标点猜测边界。不再接受旧字段
segments、delay-ms、interval-ms，避免把真实模型时延误写成话术等待时间。
第一句是主体文案，后续句子仅在阶段仍在运行且达到长尾阈值后出现，不循环重复。
文案必须只描述已经开始的处理，不能预言成功或把未执行步骤写成进度。
最多16句、总长4096字符，框架按约2个Unicode码点拆成增量，保持原文与空白、不拆开代理对。
业务代码可直接使用 NarrationPlan.sentences(sentences, maxDuration, priority)。
只接受 sentences；已移除旧 segments 配置、固定 delay/interval 播放分支和旧构造器。
传输分片是框架内部实现，不是业务可配置的兼容入口；旧字段会在加载资源时明确报错。

## 画像如何掩盖等待

1. 真实操作开始即调度首句，不因 prefix 时延而等待500ms，也不等待话术启动才发出业务调用。
2. 根据 expectedDuration 和当前句片段数计算片段间隔，限制在30~250ms，避免极快刷屏或刻意逐字拖延。
3. 首句完成后，如仍在等待，第二句不得早于 continuationAfter，且至少间隔500ms。
4. 更多续接句之间保留至少 max(500ms, expectedDuration) 的静默间隔；不无限轮播。
5. 内容耗尽后可维持前端等待图标；达到展示预算则收尾。没有业务提供的续接句，不生成新业务话术。

预计时长很长而文案过短时，不保证连续无空白：框架不会把两三个字拉长几十秒。
业务需提供长度合适的中性文案/有限续接句，结合长尾阈值和前端等待状态共同覆盖。
定时器是尽力调度，网络、运行时和前端渲染均会影响真实可见时点。

例如模型首token等待500ms、其后25个token每个80ms，总预计等待为2500ms。
StageLatencyProfile.model(prefix, perToken, outputTokens, continuationAfter) 可生成此画像；
outputTokens 包含首token，公式为 prefix + (outputTokens - 1) * perToken。
实际50~100ms/token存在波动，应选用跑批代表值或直接提供总耗时画像，而不是随机播放间隔。
对于隐藏的工具调用/规划结果，内部开始decode不代表用户能看到内容，因此覆盖整个模型调用。
若业务另外展示真实模型增量，可在流出口显式 stop(session, "visible_output")：补齐已开始句子，
再把展示交给真实输出。当前没有自动接入首token监听，不声称已经支持透明接管。

## 句子生命周期与收尾

模型等待话术仅在未请求强制结束时启动。快路径（包括本地 Skill 委派）恢复完成后，
运行时可能仍触发 beforeModelCall，再根据强制结束信号跳过模型调用；此时不生成等待话术，
也不消费该结束信号。不能仅按规划 COMPLETED 状态关闭话术：慢路径完成业务后仍可能真实调用模型汇总结果。

运行状态在首句未开始、句内播放、句间等待、续接句内播放和关闭间转换。

| 收尾时点/原因 | 处理 |
| --- | --- |
| 正常结束且首句未发出 | 一次输出完整首句，随后 end；不输出续接句 |
| 正常结束且当前句正在播放 | 合并补齐当前句剩余文本，随后 end |
| 已完整输出一句，下一句尚未开始 | 仅 end，不启动下一句 |
| 失败、用户取消信号、被新话术替代、服务超时 | 流仍可写时补齐已开始的中性句子，再 end；未开始时保持静默 |
| 输出写入故障、应用关闭 | 不再尝试补发正文，已开始的展示尝试 end；不保证断流后还能显示完整文本 |

补齐在 finish 返回前同步写出，最多一个补齐 chunk 加一个 end；不按原定间隔继续等待，
不在 Skill 流关闭后异步补发。幂等结束，旧句柄不会终止新展示，结束后没有定时迟到帧。
预算耗尽补齐当前句而非所有未来句子；正常收尾不会撤销已执行的业务。

取消能力的边界不变：协调器可以处理 cancelled，但现有 cancel_skill 和客户端断连尚未统一绑定
到这个信号。工具异常回调 interrupted_or_failed 可能是正常 ask_user 中断，并不等于业务失败。
新的更高或同级话术替代旧话术叫展示抢占，不代表业务被抢占；正常召回到仲裁先结束旧作用域。

## 事件与前端

沿用 think_chunk/think_end；前端应追加 content，不能把 chunk 当完整独立消息覆盖。
补齐帧与普通帧仍由服务端按完整句子生命周期写出；当前播放实现字段不主动放入事件负载。
收到 end 应立即渲染全部已接收但尚在动画队列中的文本，然后结束动画，而非丢弃尾句。
进度不是业务最终答案，不写入 answer。错误/取消提示在已开始的中性句子收尾后接管。
Skill 的任务生命周期事件可携带任务渲染所需的结构化标识；本地宿主直接写父请求流。

生产端的统一事件发射器只负责写入调用方提供的 event/content 及必要 payload；Custom REST
出口不再对普通事件做额外字段裁剪，保证吐出逻辑与处理逻辑一致。
`todo_*`、`interrupt_start` 和表单/鉴权事件仍保留 `data`、`questions` 等交互字段，避免影响任务渲染和中断恢复。
外层 `success`、`agent_id`、`conversation_id`、`custom_rsp_data` 仍属于 custom REST 传输协议，不是话术业务字段。

模型等待话术按实际执行生命周期判断，不在 Session 中记录“已输出可见答案”标记。
快路径已经请求强制结束时，不再启动 `MODEL_MAIN` 收尾等待话术，也不消费或改变结束结果。
Skill 的终结操作已有经验证的结果、且只等待执行引擎完成时，不再播报“继续办理”。
慢路径即使已输出 Skill 业务回执，后续任务和真实汇总模型调用仍可播放等待话术；规划进入终态
本身也不代表可以跳过真实汇总，不能仅凭已输出答案或规划终态使剩余请求静默。
独立使用 NativeSkillAgent 未提供宿主输出端时默认写自身流，旧 LocalSkillDelegate 构造保留子流转发兼容。

## 资源与运行时限制

每个Session实例隔离，不能只按conversationId识别请求。单请求只允许一个活动展示，优先级低的不接管。
共享两线程调度器，最大请求数、单操作单定时片段、展示预算与请求寿命限制资源占用。
Provider应快速读取本地快照；业务扩展或播放异常不得修改业务结果。全局关闭会清理调度资源。
MOA custom事件按Session监视器串行写出；不宣称阻塞型writeStream可以零时延返回。

当前 agent-core 的 Runner 和 OperatorStream 在 next() 内预读 hasNext()，仅向子流写进度可能等到模型返回。
本地展示出口绕过这层子流预读；回归在测试模型阻塞未返回时，验证父 RecordingSession 已收到首句话术，
并验证恢复请求、多轮内部工具、结果/进度顺序和交接后无迟到事件。不插入无意义心跳，不修改 agent-core。
这只证明应用内父流可及时接收，不代表端到端 SSE／网关缓冲／前端动画已通过实机验证。
底层运行时及网络仍可能影响用户实际可见时点，须在部署环境独立验收。

## 验证

覆盖画像配置和SPI覆盖、模型总耗时估计、首句不等待prefix、长尾续接阈值、句间结束不输出未来句子、
失败/取消/抢占补齐当前句、首句前正常结束、Unicode原文保持、旧配置拒绝、画像异常回退、
首轮及恢复模型返回前父流可见、内部技术轮次去重、下游服务交接及用户中断收尾、结果/进度顺序、
终态不重播、关闭话术仍保留业务结果、请求隔离、幂等结束、资源预算及无迟到片段。真实业务耗时须另行跑批验证。
