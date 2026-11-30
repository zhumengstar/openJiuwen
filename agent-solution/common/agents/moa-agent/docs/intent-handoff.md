# 服务带出接续与分粒度交接

## 职责

调用方与被调用方仍使用各自原生 Session/checkpointer，不传完整 history，不新增意图改写模块。
原生中断、非终态计划优先于新的服务带出；本次改动不新增全局 resume gate，原有下游意图切换信号继续生效。
下游服务使用 RESPONSE_METADATA 只返回建议，当前智能体使用 FRONTEND 展示并登记待承接状态，避免重复引导。

客户对唯一有效的已展示入口肯定，或点击该 capabilityId 后，当前智能体确定公开入口及 adapter。
目标 adapter 不必等于建议来源 Agent。明确目标进入标准 IntentRouter 显式路径，不再经过业务专用 selectedCapabilityId 召回。
否定只关闭建议，回复“好的，如果您有其他需要，请尽管吩咐”，不调用下游服务，不要求重新取得业务执行引用。
混合新请求关闭旧建议后重新路由；多条建议的裸肯定仍先要求客户选择。

## 候选目录配置

已有候选默认 TARGET，adapter/intent 表示明确公开能力。组合 Skill 也可作为明确公开能力，内部多步执行不等于领域 compose。
只有 kind=AGENT 可声明 SELECT 或 COMPOSE：

```yaml
candidates:
  - id: cap.support.arrange
    name: 支持安排
    risk: LOW
    kind: AGENT
    versatile: {adapter: support-service, intent: 支持安排}
    handoff:
      mode: COMPOSE
      candidateCapabilityIds: [cap.support.capacity, cap.support.activities]
```

- TARGET：目标下游服务从自身目录校验唯一目标后执行，不重复猜测领域；不存在、歧义或与 envelope intent 冲突时拒绝。
- SELECT：下游服务 IntentRecognition 接收原始 query 和自身 Session；候选范围只作约束，不等于客户选定。未命中时对最多 32 个可执行候选发起原生选择中断，后续按编号或名称续接，不因范围只有一项就直接执行；无可展示范围时请客户明确具体服务。
- COMPOSE：下游服务进入慢路径规划，即使只有一个候选也不转为明确目标快路径。
- candidateCapabilityIds 是目标下游服务的目录 ID，不是父层的领域入口 ID；留空表示目标下游服务的完整本地目录。非空范围含失效 ID 时拒绝交接。

不按候选数量或 kind=AGENT 猜测粒度，必须由可信目录声明。父层确定公开入口与子层具体办理是两个阶段。

## 请求契约与最小投影

新请求 context 使用 moa.intent_handoff，沿用 runtime 标准 metadata 传输，不改业务 payload 内部协议。

```json
{
  "mode": "SELECT",
  "query": "好的",
  "targetIntent": "",
  "candidateCapabilityIds": ["cap.support.capacity"],
  "serviceLeadOut": {
    "sourceAgent": "source-agent",
    "sourceTask": "v1-todo-1",
    "displayedText": "需要查询最新配额容量吗？",
    "offers": [{"capabilityId": "cap.support.capacity", "title": "查配额", "hint": "查询最新容量"}]
  }
}
```

TARGET 的 targetIntent 使用现有候选 intent，并保留标准 envelope.intent；SELECT/COMPOSE 不带明确 intent。
query 是客户当前应答，不以展示话术替换。serviceLeadOut 只投影来源、最终展示文案及本次所选展示项摘要，限制字段和长度。
契约只应用于 query 匹配的本轮输入；客户提出不同的新意图时忽略旧交接上下文，不让旧目标覆盖或阻断新请求。
Cookie/token、完整父层 history、完整业务结果、其他请求 metadata 不进入该投影。
客户身份、办理批次、业务参数和认证仍由现有业务请求上下文通道提供，不能仅凭“展示话术+好的”执行需要这些参数的业务。
子层继续委派时重建下一跳契约，不让父层 COMPOSE/SELECT 模式误继承到叶子。

跨 Agent 服务带出交接统一使用 `moa.intent_handoff`；发送端和接收端使用同一份结构化契约。
本地 __moa_service_lead_out_route__ 仅用于当前智能体委派定位，不作为跨层授权。

## 意图及规划上下文

IntentRecognition 可从 IntentHandoff.incoming(session, query) 读取规范化契约，同时自行编译本 Agent history。
默认 PackIntentRecognition 仍是规则召回，将规范化交接作为本轮匹配输入；不声称它具备模型级历史理解。
接入外部意图服务的业务实现可将契约与本 Agent 的有界会话历史合并为本轮请求。
辅助 history 应区分召回与执行结果，不冒充完整 Core history。
慢路径 RequestCapabilityRail 仅向 ModelCallInputs 添加交接投影，不把投影写回 ModelContext/chatHistory。
已接受的带出和客户原应答作为一组有界交换保存在本 Agent 自己的 session state；同一办理阶段的后续模型调用临时投影为 assistant/user 消息。新的独立请求路由成功时清退这组状态，领域内意图切换也清退；无效目标不记录。它不是长期聊天记录，不能用旧的“好的”影响新请求，也不替代本 Agent 自身的 history。
SELECT/COMPOSE 的本域意图识别使用当前 query、本 Agent 可用的会话 history、规范化带出与原应答；TARGET 由上层确定目标后在下层目录校验并直接执行，不再重猜。若委派任务文字与客户原应答不同，两者分别保留，不能用委派任务覆盖“好的”。
各轮均保留原始 query；规划本身的子任务拆解沿用既有机制，不新增意图改写模块。

COMPOSE 在目录和显式目标冲突校验后直接进入慢路径规划，不依赖本域召回与任务数分析服务的可用性；SELECT 仍要求本域识别。
服务带出后的解释、拒绝、澄清也由 IntentRecognition 返回普通业务能力候选，不是框架特殊回复。IntentRecognitionResult 只含 candidates 和 useServiceLeadOutContext；关联上下文的咨询与办理都记录本次交换，独立请求返回 false 并清退旧交换。SELECT 本域识别返回 false 后，模型投影和后续委派不再包含旧带出；TARGET/COMPOSE 仍按上层已确定的契约执行。

## 安全与测试边界

本地 SKILL 是明确能力时，不再次识别领域意图；它仍需理解本轮带出承接。LocalSkillDelegate 仅从父 MOA 已接受的有界交换创建子会话环境，SkillBoundaryRail 在每次模型调用前临时投影 assistant=实际展示内容、user=客户原应答；执行报文继续保持原格式，不写子会话持久 history，也不复制父 MOA 的完整历史。中断时交换随该次待恢复调用保存，恢复只读取该执行快照；没有确认或新的独立请求不会继承旧交换。MOA 的 RequestCapabilityRail 与 Skill 共用相同的模型投影实现。此处的模型输入轨道是可扩展边界，当前不新增独立 SPI 或意图改写模块。


明确能力仅是路由结果，不是修改配额、预订场地等操作的授权。原有参数收集、风险确认、操作白名单与业务幂等继续生效。
moa.intent_handoff 必须来自可信编排链路；入口网关应限制外部客户端伪造内部编排字段，本次不新增认证协议或 skip_resume_intent_gate 开关。
展示、接受建议、实际执行是不同事件，业务事实只应在对应操作实际成功后更新。

单测覆盖明确 workflow/Skill 路由、跨下游服务、SELECT 范围、COMPOSE 单入口慢路径、无命中澄清、冲突拒绝、真实中断优先和临时投影不写回历史。
完整跨进程当前智能体→下游服务→workflow/Skill、持久化恢复与真实模型仍需部署联调，不以 mock 路由测试替代。

## 本地 Skill 验证

本地 Skill 的带出交换在子会话模型输入中临时投影，不修改其持久 history；中断时同时保存到该执行的父层 pending，恢复不再读取父层可能已变化的接受状态。新增测试直接断言 pending 快照、字段白名单及父状态清退后的独立性。

当前模型调用把已接受的展示内容和客户原应答按 assistant/user 顺序放在原委派输入前；
多轮调用不移动到最新追问前。原委派输入被上下文窗口裁掉时，投影放在保留对话之前、system 消息之后；
历史中重复出现“好的”时优先锚定最近一次同文本委派输入。
该投影只修改当前 ModelCallInputs，不能仅靠无 ID 的文本在任意重复应答中精确重建历史位置。

框架回归覆盖无效 TARGET 不记忆、原应答与委派任务分开透传、assistant/user 投影顺序、
独立新请求清退，以及父状态改变后的中断快照恢复。
相关用例见 `IntentHandoffTest`、`HandoffExecutionTest`、`HandoffProjectionTest`、
`ServiceLeadOutRoutingTest` 和本地 Skill 测试；真实跨进程、checkpoint 恢复和模型效果须在部署环境验证。
