# Dialogue Decision L1 架构（FEAT-002：对话态势建模与受控决策）

## 1. 模块功能

dialogue-decision 把每一轮外呼对话表达为独立于状态图的对话态势，并产生结构化
受控决策：按业务配置的意图优先级裁决多意图归属，选择沟通动作与审核话术引用，
记录候选与排除原因；最终输出必须经 FEAT-001 输出门禁放行。

本模块是确定性规则引擎：零 LLM、零网络（复杂理解通道与时延预算属 FEAT-004）。
不做全局特殊事件的识别与中断（FEAT-003），不做 WebUI（FEAT-005）。

## 2. 输入输出

| 方向 | 内容 |
|---|---|
| 输入 | 用户话语（合成/脱敏）；运行绑定（FEAT-001 RunBinding）；意图体系配置（版本化 intents.json）；RunMemory 运行记忆；受控变量 |
| 输出 | ConversationSituation 态势快照；DecisionRecord 决策记录（动作/胜出意图/被忽略意图/候选与排除原因/门禁结果） |

## 3. 组件设计

| 组件 | 文件 | 职责 |
|---|---|---|
| IntentSystem | `intent_system.py` | 版本化意图配置（priority/patterns/action/cluster_id/profile_tag）加载与话语匹配，产出候选（intent_id/置信度/证据） |
| Situation | `situation.py` | 态势快照与裁决：强意图（≥阈值）、多意图优先级裁决、并列澄清、零命中 unmatched |
| Memory | `memory.py` | 运行记忆：已用话术序列、连续无命中计数、观测画像标签；新运行重置 |
| Decision | `decision.py` | 动作解析、四层话术选择（usage→画像→duplicate→确定性序）、DecisionRecord、门禁对接 |

```mermaid
flowchart LR
    U["用户话语"] --> ENG["IntentSystem 意图匹配"]
    ENG --> SIT["build_situation 态势裁决"]
    MEM["RunMemory 记忆"] --> SIT
    SIT --> DEC["decision 决策+话术选择"]
    BIND["RunBinding（FEAT-001）"] --> DEC
    DEC -->|"GateRequest"| GATE["FEAT-001 输出门禁"]
    GATE -->|"OutputRecord / GateDenial"| REC["DecisionRecord"]
```

## 4. 关键语义（owner 已确认）

### 4.1 多意图优先级裁决

客户同时表达多个意图时，按意图体系配置的 `priority`（业务可配置，越大越高）
裁决：高优先级者为本次意图，低者记录 `priority_lower` 忽略（即使低者置信度更
高）；最高优先级并列且无单一强意图 → 安全澄清（clarify），候选全保留。

### 4.2 强意图阈值

单一候选置信度 ≥ `strong_intent_threshold`（默认 0.80，可配）才推进；单一弱
候选不推进（走澄清），候选保留在态势中。

### 4.3 连续无命中安全挂断

零命中 → `unmatched` + clarify；**连续无命中达到 `max_consecutive_unmatched`
（默认 2，可配）→ 动作 hang_up**，从 approved 结束话术簇（CL-HANGUP）选择结束
话术，记录 `repeated_unmatched` 语义（连续计数在记录中可追溯）；任一轮命中即
重置计数。

### 4.4 话术选择四层排序

1. **usage**：该动作/簇对本对象未说过 → first 类优先；已说过 → repeat 类优先
   （不符 `usage_mismatch`）；
2. **画像**：profile_tags 与观测画像（命中意图累积，default 除外）相交者优先
   （不符 `profile_mismatch`）；无相交时 default 兜底；
3. **duplicate**：避开上一轮所用话术；无备选允许重复并标记 `no_alternative`；
4. **确定性序**：script_id 字典序——同输入同输出（VER-208 重放一致）。

### 4.5 合规闭环

DecisionRecord 仅结构化字段（策略/候选/原因/引用/门禁结果），无自由文本依据、
无模型隐藏推理；最终话术引用经 FEAT-001 门禁，拒绝即本轮零可播放输出，记录
`gate_denied` + 原因码。

## 5. 数据样例

`data/sample/intents.json`：投诉（优先级 20）/ 还款承诺（10）/ 资金困难（5）/
拖延（5，与困难并列演示安全澄清）四个意图；配套合成话语测试覆盖明确、多意图
裁决、并列澄清、无命中与连续无命中挂断。

## 6. 安全边界

- 态势与决策记录不含凭据、宿主绝对路径、真实客户身份或未脱敏语料；
- 候选/排除原因全部为稳定枚举（`priority_lower`/`usage_mismatch`/
  `profile_mismatch`/`duplicate`/`no_alternative`/`low_rank`）；
- 不向普通用户暴露模型内部推理（本层为确定性规则，天然无隐藏推理）。

## 7. 与其他模块的关系

- 消费 FEAT-001：RunBinding/DependencyManifest/输出门禁/存储（公开接口）；
- 被 FEAT-003 叠加：全局特殊事件将以更高优先级中断本模块的常规决策；
- 被 FEAT-004 叠加：复杂理解通道与本常规通道的时延预算路由；
- 被 FEAT-005/006 消费：态势与 DecisionRecord 是工作台展示与回放评测的输入。


## #50 显式 v2 运行链

原 decide/decide_with_latency 保持旧语义。新 SessionService 读取不可变场景快照，由真实 WorkflowAgent 依次执行 business_guard、mode_decision、output_validation；严格策略按最早缺失的必要条件选节点，提前回答暂存，计划改口撤销旧确认。审核合成样例被装配为版本化资产，仍经过 RunManager 与 gate_output_checked。

图的装配与执行均位于本轮 asyncio 循环内，适配 SDK 构造 Future 的约束，支持主线程连续多轮及网页请求线程。状态和操作结果经 SQLite 的版本条件事务提交。自主模式作为同一策略端口扩展，依照双模式 L2 与会话契约实现。


### 自主策略的模型边界

自主策略使用受保护环境绑定的真实聊天接口。模型输出经过严格 JSON 模型、当前会话客户引用、值与原文上下文检查；更正会撤销旧计划确认，模型的 complete 意见不能越过服务端目标条件。模型故障和校验失败在工作流内形成显式失败状态，跳过后续业务步骤；提交时保留旧事实与调用收据，不触发 SDK 的隐式业务重试。

模型调用记录返回的模型标识，不根据名称推断更细版本。词法边界是合成场景的辅助校验，不能证明任意自然语言安全。


### 2026-10-29 模型语义调整

依用户确认，严格与自主共用 understand_turn：理解完整原文→结构校验→模型语义核验→应用事实与撤回。严格节点由前置条件控制；自主当前行动由模型决定。旧关键词提取器和中断正则已移除。模型理解/核验失败时整批保留旧状态并报告失败。两次调用逐项记成本回执；图节点回执区分complete/failed/skipped。详见双模式L2及共享契约的本次确认条款。
