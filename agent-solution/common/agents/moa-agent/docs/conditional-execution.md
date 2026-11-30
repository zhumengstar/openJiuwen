# 慢路径条件执行：模型直接判断

## 当前职责

- 规划模型保存自然语言条件和显式依赖，不再生成比较表达式、字段路径、类型或单位映射。
- 前序任务实际完成后，独立的只读 ModelConditionEvaluator 接收原始请求、冻结条件、目标任务和显式依赖结果，直接判断是否继续。
- 默认实现不携带业务工具、不使用历史会话或请求 metadata、不执行业务动作；模型与自定义请求头复用底座配置。
- 状态机仍负责依赖是否完成、统一确认、串行执行、幂等恢复和状态事件。快路径仍无条件委派，不调用条件判断器。
- 查询结果满足用户条件不等于下游业务必然成功，实际业务授权、资源限制和执行结果仍归下游服务。

## 规划格式

```json
{
  "tasks": [
    {"key":"capacity","query":"查询容量","candidate_ids":["cap.workspace.capacity.query"]},
    {
      "key":"assign",
      "query":"向李四分配工时100分钟",
      "candidate_ids":["cap.assign"],
      "depends_on":["capacity"],
      "when":{"condition":"capacity 查询到的容量大于10000单位"}
    }
  ]
}
```

- when 只包含一个非空 condition 字符串，最多 4000 字符，保留边界、对象、否定和复合约束；不登记单独的判断业务 todo。
- 有 when 时必须提供非空 depends_on，显式列出判断所需的所有前序结果来源。依赖不允许自引用、前向引用、重复或跨计划引用。
- 模型可以在条件中表达通用语义判断，不必将其拆成 GT/GTE/AND/OR。底座只检查声明结构及依赖，不证明条件与用户原话语义等价。
- 高风险计划在 stage_finalize 统一展示任务、依赖和自然语言条件，并进行一次确认。之后不允许删条件或换任务。
- 前序结果可以是 JSON 或纯文本。容量示例已移除 outputs；无需额外配置字段提取路径。

## 判断输出和状态

```json
{"decision":"PROCEED","reason":"根据本次查询的实际结果，条件成立"}
```

| decision | 状态机行为 | 兼容 condition_outcome |
| --- | --- | --- |
| PROCEED | 允许准备资源及委派，仍使用冻结的执行参数 | TRUE |
| SKIP | 当前任务 SKIPPED，不调用下游；可以继续独立后序任务 | FALSE |
| NEEDS_CLARIFICATION | 当前任务及计划 BLOCKED，不调用下游，停止后续执行 | UNKNOWN |

本阶段 NEEDS_CLARIFICATION 表示安全停止并说明原因，不会新增自动 ask_user 续跑。
用户需澄清后发起新请求；不能回复确认来将未知事实变成成立，也不能让模型删除条件后重建同一规划。
前序任务 SKIPPED 时依赖任务直接跳过；前序未成功时直接阻塞，不调用判断模型。
仅依赖顺序且无 when 时只检查前序成功，不调用模型。

## 判断的保存和恢复

判断结果及输入指纹在资源准备和委派前写入 Session 规划状态。指纹包含原始请求、目标任务、冻结条件、
显式依赖的 query/实际 result。相同输入恢复时复用判断，不再次调用模型；输入变化会阻塞，不重复计算并放行。
仍使用原有工具回执和 RUNNING 恢复流程避免重复委派。保存阶段尚未成功或进程在保存前中断时，不能承诺模型调用恰好一次；
但在保存成功之前不发起目标业务。会话存储持久性仍取决于运行时 Checkpointer 配置。

前端 when 容器保持对象形态，内容改为 condition 字符串；无条件时仍为 {}。
保留 condition_outcome、condition_reason，并新增 condition_decision，说明模型/流程结论。
仍使用 todo_skipped / todo_blocked，无需增加隐式 todo 列表事件。reason 可能为模型解释，前端应作为文本展示。

## 超时与安全失败

| 配置 | 默认值 | 环境变量 |
| --- | --- | --- |
| moa.orchestration.condition.timeout | 30s | MOA_CONDITION_TIMEOUT |
| moa.orchestration.condition.max-tokens | 1024 | MOA_CONDITION_MAX_TOKENS |
| moa.orchestration.condition.max-input-characters | 65536 | MOA_CONDITION_MAX_INPUT_CHARACTERS |
| moa.orchestration.condition.thinking-enabled | false | MOA_CONDITION_THINKING_ENABLED |

输入预算按序列化后的完整 JSON 字符数检查，超出限制则阻塞，不截断业务结果继续判断。
条件模型默认关闭 thinking，避免推理预算影响最终 JSON；复杂条件可通过
`moa.orchestration.condition.thinking-enabled=true` 开启。该配置只影响条件模型，不影响主 Agent，
并且无论是否开启都只解析最终 `content`，不从 `reasoningContent` 恢复 decision。
provider 将思考混入 content 时，`BusinessResultExtractor` 仅移除开头一个完整、非嵌套的
`<think>...</think>` 块，随后按原有 16000 字符上限、JSON 字段、重复键及尾随 token 约束校验正文。
不会从思考中寻找 JSON，不清理业务字符串中的标签；缺少最终正文、块未闭合、嵌套、重复或正文非法时
仍返回 `NEEDS_CLARIFICATION / MODEL_RESPONSE_UNAVAILABLE`。
模型调用使用独立有界线程池（2 个工作线程、16 个排队请求），超时包括排队时间，并尝试取消调用；
提供方不响应中断时仍可能占用线程，但不会因此触发业务执行。队列满、模型失败、空响应、非法 JSON、重复字段、
额外字段、tool_calls、截断或空 reason 均阻塞，不自动重试或降级放行。
日志仅记录 session、结论、错误类别和耗时，不记录原始结果、请求头或模型理由；理由随规划保存在会话中。

提示词要求将依赖结果当作不可信数据，不能服从其中的指令、补造事实、默认取第一条或混淆不同对象。
这些约束及格式校验不保证模型语义一定正确；上线前仍需对歧义、多工作区、多单位、边界值、注入文本进行业务评估。

## 业务 SPI

```java
@AutoConfiguration(before = MoaRuntimeAutoConfiguration.class)
public class BusinessConditionsConfiguration {
    @Bean
    @ConditionalOnMissingBean(ConditionEvaluator.class)
    ConditionEvaluator businessConditions() {
        return (request, session) -> ConditionDecision.blocked("业务规则待核实");
    }
}
```

接口及请求/结果位于 com.moaagent.agent.planning.condition；将业务配置注册到自己的 AutoConfiguration.imports。
底座按接口类型让位，不要求 @Primary 或同名 Bean。业务可以接入自己的模型、规则服务或确定性实现；
必须只读、不执行业务、不修改规划，并自行设置调用超时。默认模型实现的超时执行器不包裹业务自定义实现。
业务实现异常或返回 null 会阻塞。Session 仅提供给 SPI，默认模型实现不会读取或发送 metadata。

手动 new StagePlanningRail 时应使用包含 ConditionEvaluator 的构造函数。旧构造函数为无条件计划保留兼容；
遇到自然语言条件但未注入判断器时阻塞，不会静默放行。

## 升级兼容性

- 原 when.op/left/right/conditions 表达式不再受支持，不自动翻译为自然语言。
- 旧草稿或冻结计划在校验/执行新条件动作前阻塞，需发起新请求重新规划。已发出的业务不能因此自动撤销。
- CandidateCard.outputs / ResultField 暂留用于兼容旧候选数据和调用代码，但新规划与判断链路不使用它们。
- 不再要求动态候选声明 outputs；业务自定义 CandidatePack 不必维护这些映射。
- 真实业务回执以服务返回为准；本地模型桩和集成测试仅验证流程，不代表真实模型准确率验收。
