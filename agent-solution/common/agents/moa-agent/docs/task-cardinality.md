# 任务数判断及并发顺序

## 配置与职责

主仓默认直接使用模型判断任务数，不读取或访问外部 cardinality URL。模型预算由以下配置控制：

```yaml
moa:
  orchestration:
    analysis-timeout: 10s
    cardinality-max-tokens: 1024
    cardinality-thinking-enabled: false
```

如果某个业务仍依赖外部任务数服务，应在业务 starter 中实现 `TaskCardinalityAnalysis`，并通过业务自动配置
在 `MoaRuntimeAutoConfiguration` 之前注册 Bean；外部 URL、鉴权和响应协议均属于业务配置。

MODEL 模式的输出预算由 `moa.orchestration.cardinality-max-tokens` 配置，环境变量
`MOA_CARDINALITY_MAX_TOKENS`，默认 1024，必须为正整数。它替代原先固定的 32 token，
避免将最终分类词很短误认为推理过程也只需要极小预算。仍只接受 SINGLE/MULTIPLE/UNKNOWN 正文，
不使用推理内容作为分类结果，不改变 HTTP 模式，也不自动延长 `analysis-timeout`。
`cardinality-thinking-enabled` 默认关闭，仅向该专用模型请求注入 `enable_thinking=false`；
不会改变主 Agent 的 thinking 配置。provider 未关闭 thinking 时，支持独立 `reasoning_content`，
或 content 开头一个完整、非嵌套的 `<think>...</think>` 块；后者由 `BusinessResultExtractor` 移除后
仍严格校验整个分类正文与 32 字符上限。只含思考、未闭合、嵌套、重复或非协议化的说明仍降级为 UNKNOWN，
不从思考块或独立 reasoning 字段推断分类结果。

| 模块 | 职责 |
| --- | --- |
| TaskCardinalityAnalysis | 任务基数分类接口，不管理线程和路由 |
| 业务侧 `TaskCardinalityAnalysis` | 可选的外部任务数服务适配器，不属于主仓 |
| ModelTaskCardinalityAnalysis | 模型判断原请求的目标数，严格解析 SINGLE/MULTIPLE/UNKNOWN |
| IntentRecognition / PackIntentRecognition | 从候选包进行默认本地召回，不依赖任务数判断 |
| IntentRouter | 直接组合召回、任务数、仲裁三个接口，保持并发提交、等待预算、仲裁触发及路由职责 |

接口为 `classify(RoutingAnalysisInput input)`。input.query() 保留当前用户原文，
input.serviceLeadOut() 是本轮已展示对话的只读快照。框架在线程池提交前创建快照，不依赖 ThreadLocal 获取上下文。
业务实现可读取完整快照；默认模型及 demo HTTP 客户端使用 input.modelData()，
仅传 query 和 serviceLeadOut 的公开投影，不传 token、declineResponse 等私有字段。

模型使用独立实例，复用 MOA 的 provider、模型名、地址、认证和自定义头配置；调用不带工具、候选或完整会话历史。
自定义任务数判断可提供 `routing.cardinality.TaskCardinalityAnalysis` Bean；自定义召回可提供
`routing.recognition.IntentRecognition` Bean，两者独立装配。原组合接口 `IntentAnalysis` 及其实现 `WorkflowIntentAnalysis`
已移除，扩展代码需改为对应的独立接口，不保留兼容转发层。
默认召回使用部署目录；业务可通过独立 SPI 接入规则、关键词或向量检索等实现。

## 模型分类规则

- 数的是用户要求完成的目标，不是候选数量、句子数量、参数数量或下游服务内部步骤。
- 同一能力针对不同对象分别执行、先查询再操作、跨任务条件判断，均判为 MULTIPLE。
- 一个目标的替代选项或类型尚未明确可判 SINGLE，由后续仲裁/澄清处理；不能把候选多等同于任务多。
- 带筛选条件的查询不等同于跨任务条件执行；咨询步骤也不意味着执行那些步骤。
- 结合已展示的服务理解承接回复；肯定一个明确服务可判为 SINGLE。当前 query 提出新目标时按新目标分析，不强行绑定旧服务。
- 忽略被否定的待办目标；原文及本轮上下文仍不足以确定目标数量时返回 UNKNOWN。
- 严格只接受 SINGLE/MULTIPLE/UNKNOWN（允许首尾空白），不接受数字、S/M 缩写、JSON、解释或工具调用。
- 模型无回复、非法输出、调用异常返回 UNKNOWN，不能默认 SINGLE。不会用模型结果改写用户原请求。

模型规则与测试不是任意自然语言准确分类的保证；真实模型需用业务样例评估，尤其是条件句、替代选项、咨询和否定场景。
快路径仍无条件委派；因此需要当前智能体条件编排的请求必须正确分类进入慢路径。

## 当前 MOA 调用顺序（保持不变）

```text
原始请求
  ├─ 意图召回服务 ───────────────┐
  └─ 任务数判断（HTTP 或 MODEL）─┤ 同时提交，共享 analysis-timeout
                               ↓ 等待双方结果
                     SINGLE 且多候选？
                       ├─ 是 → 模型仲裁 → 快路径 / 慢路径澄清
                       └─ 否 → 原单候选快路径 / 多任务或不确定慢路径
```

先在代码中等待召回 Future、再等待任务数 Future，不意味着请求串行发起；二者在等待前已经同时提交。
仲裁只有在 SINGLE 且多候选时执行，不为了重叠延迟而对 MULTIPLE/UNKNOWN 提前调用。
显式 intent 唯一命中依然跳过召回、任务数与仲裁；“继续业务”的用户明确选择优先规则不变。

## 并发与仲裁边界

默认策略并行执行意图识别和任务数判断，等待二者后仅对 SINGLE 且多候选的请求进行仲裁。
识别使用部署应用的目录或业务 SPI，不绑定某一种本地召回算法、外部 HTTP 服务或业务领域。
仲裁筛选原候选编号，不负责重新规划；多任务和不确定请求交给阶段规划。

Router 生命周期内管理有界线程池，识别及任务数分析与仲裁分池，均有明确等待期限。
任务数客户端错误返回 UNKNOWN，外层分析超时或异常阻止新执行；仲裁错误保留候选走慢路径。
忽略排队、预处理及取消成本时，需要仲裁的时延约为
`max(识别耗时, 任务数耗时) + 仲裁耗时`；无需仲裁时约为 `max(识别耗时, 任务数耗时)`。

## 超时、日志及安全回退

- `analysis-timeout` 默认 5s，是召回与任务数任务共享的等待截止时间（不是各自串行等待 5s），包含线程池排队。
- 所选任务数客户端也收到该 timeout；模型模式如需更长等待，可显式调大 `MOA_ANALYSIS_TIMEOUT`。
- 客户端在截止前返回 UNKNOWN 时，保留召回走慢路径，不仲裁。
- 外层 Future 等待超时仍沿用 `analysis_unavailable`，取消双方任务、阻止新执行，不使用迟到答案放行。
- 模型调用超时与外层等待截止可能竞态，最终取决于先发生者；两种结果都不会放行快路径。
- 仲裁仍有独立 `arbitration-timeout`，默认 10s；总预算约为分析预算加仲裁预算，而非三个串行超时之和。
- `[MOA-CARDINALITY] source=HTTP/MODEL` 记录分类结果、耗时或错误类型，不输出原始请求、提示词和模型回复。
- 未新增模型思考或内容 SSE 帧；MODEL 模式的单候选快路径也包含一次任务数模型调用，不再等于“全链路零模型”。

## 验证范围

测试覆盖来源配置及非法配置、严格分类解析、原请求隔离、错误/中断、日志脱敏、
任务数模型与召回并发、召回完成但任务数未返回时不提前仲裁、外层超时取消，
以及使用模型判断任务数时仍访问真实本地 HTTP 意图 stub 而不访问任务数服务。
默认 HTTP 模式保留既有双运行时 SSE 回归；模型协议测试使用 mock，不声称已完成真实模型语义验收。
