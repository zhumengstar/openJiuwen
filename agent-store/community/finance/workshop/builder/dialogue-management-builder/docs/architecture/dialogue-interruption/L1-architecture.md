# Dialogue Interruption L1 架构（FEAT-003：全局风险中断与特殊通话处置）

## 1. 模块功能

dialogue-interruption 是**安全快速通道**：在 FEAT-002 常规决策之前对用户话语
做全局特殊事件求值——投诉、语音信箱、号码错误、非本人、身份无法确认五类事件
命中即短路常规策略，切换到事件配置的受控处置节点与审核话术。零 LLM、零网络、
确定性可重放。

不做事件后的会话状态机与重拨策略（FEAT-004/005），不做 WebUI 呈现（FEAT-005）。

## 2. 输入输出

| 方向 | 内容 |
|---|---|
| 输入 | 用户话语；全局事件配置（版本化 global_events.json）；FEAT-001 运行绑定与存储；FEAT-002 意图引擎/配置/记忆（供被中断策略审计与常规路径委托） |
| 输出 | InterruptedDecisionRecord（DecisionRecord 子类，扩展 event 与 interrupted 字段）；未命中事件时返回 FEAT-002 原生 DecisionRecord（零变化） |

## 3. 组件设计

| 组件 | 文件 | 职责 |
|---|---|---|
| GlobalEventConfig | `interruption.py` | 版本化事件配置：event_id/priority（≥100，恒高于意图优先级）/patterns/action/node_id/cluster_id/profile_tag；event_id 唯一，priority 允许并列 |
| GlobalEventSystem | `interruption.py` | 确定性话语求值：命中事件按 (priority 降序, event_id) 排序 |
| InterruptEngine | `interruption.py` | decide_with_interrupts 包装器：命中 → 短路中断处置；未命中 → 委托 FEAT-002 decide()（旁路零变化） |
| InterruptedDecisionRecord | `interruption.py` | DecisionRecord 子类：扩展 event（事件 ID/优先级/证据）与 interrupted（被中断的原胜出意图与候选）字段 |

```mermaid
flowchart LR
    U["用户话语"] --> IE["GlobalEventSystem 事件求值"]
    IE -->|"命中"| INT["中断处置：事件节点/簇话术"]
    IE -->|"未命中"| DEC["FEAT-002 决策（原样委托）"]
    INT --> GATE["FEAT-001 输出门禁"]
    DEC --> GATE
    GATE --> REC["InterruptedDecisionRecord（含 event + interrupted 审计字段）"]
```

## 4. 关键语义（owner 已确认）

- **任意业务阶段一致中断**：事件命中与业务阶段无关；同话语在任何阶段产生一致
  的处置动作与话术；
- **多事件裁决**：按 priority 取最高，其余 `priority_lower`；并列按 event_id
  字典序稳定裁决；
- **跨层优先级分层**：事件优先级空间 ≥100 恒高于 FEAT-002 意图优先级（≤20），
  全局事件恒压过常规意图（安全优先）；
- **失败关闭**：处置节点未登记/缺失/动作与节点能力不一致/无可用处置话术 →
  稳定错误码失败关闭，不使用替代自由文本；
- **审计**：中断轮记录 event（事件 ID/优先级/证据）与 interrupted（被中断的
  原胜出意图与候选），处置输出含 FEAT-001 五层版本追溯；
- **记忆兼容**：事件命中同样累积画像标签（如 complaint→complaining）并重置
  连续无命中计数；处置话术放行后计入已用序列。

## 5. 数据样例

`data/sample/global_events.json`：五事件按优先级 105~101（投诉/语音信箱/
号码错误/非本人/身份无法确认）；配套合成话术 SK-VM-001/SK-WRN-001/SK-IDU-001
（approved，含语音绑定）、节点 ND-VOICEMAIL/ND-WRONG-NUMBER/ND-ID-UNCONFIRMED
（special_global），投诉与非本人复用 FEAT-001 既有节点；两样例流程各含
voicemail/wrong_number/id_unconfirmed/safe_end/complaint/not_owner 特殊阶段
（保证处置节点在运行 Manifest 内被钉住）。

## 6. 安全边界

- 事件求值与处置选择全部确定性（正则+排序），无模型参与；
- 审计字段只含结构化事件信息与候选，无凭据/绝对路径/真实身份；
- 处置节点未登记或配置不一致 → 失败关闭，零替代文本。

## 7. 与其他模块的关系

- 叠加于 FEAT-002 决策层之前（包装器），FEAT-002 模块零修改；
- FEAT-004 分层低时延通道以本中断引擎为安全快速通道（关键中断不依赖大模型）；
- 处置话术与节点全部经 FEAT-001 治理与门禁。
