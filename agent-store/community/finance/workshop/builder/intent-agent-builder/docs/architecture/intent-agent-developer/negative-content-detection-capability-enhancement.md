# IntentAgent 负向内容检测与拒绝响应能力增强设计

> 状态：Proposed
>
> 建议目标版本：0.1.0
>
> 设计对象：Intent Agent Developer 生成的 IntentAgent Runtime Plane
>
> 基线版本：Intent Agent Developer 0.0.1（FEAT-001～FEAT-005）
>
> 参考策略模板：`content_guard/通用注入攻击检测提示词_Qwen3-8B.v0.31 -脱敏.md`

## 1. 目的

当前 IntentAgent Runtime 在请求校验后直接调用 Selected Router，只处理意图识别结果和 Router 技术错误，缺少在路由前识别违规内容、提示词注入和安全绕过请求的公共能力。

本文提出一套 Router 无关的负向内容检测能力：

1. 先使用高精度白名单规则库检查当前请求；
2. 白名单命中时，负向检测直接 `pass`，继续执行正常 Intent Router；
3. 白名单未命中时，并行执行黑名单规则检测和指定模型检测；
4. 黑名单或模型任一返回 `reject`，IntentAgent 即返回业务拒绝结果，不再调用 Router；
5. 两路均返回 `pass` 时，才进入现有 Intent 路由流程；
6. 可通过预设开关决定是否启用负向检测，以及拒绝后是否返回固定话术；
7. 白名单、黑名单、固定话术和模型提示词均作为版本化、可校验、可审计的产物资源管理。

本文是 Feature、User Story 和 L1/L2 增量设计，不表示相应代码已经实现，也不直接修改已接受的 FEAT-001～FEAT-005。

## 2. 基线能力与缺口

### 2.1 当前运行链路

```text
IntentRequest
    ↓
公共请求校验与候选范围解析
    ↓
Router Registry 选择 Selected Router
    ↓
GATE | LOOP | NO_MATCH | ERROR
```

现有设计没有：

- Router 前置的内容安全门；
- 白名单、黑名单规则资源契约；
- 规则与模型的组合判定；
- `REJECT` 业务结果；
- 拒绝固定话术资源；
- 内容检测模型和提示词模板的独立配置；
- 负向检测决策审计信息。

### 2.2 为什么不能放入具体 Router

负向内容检测约束所有 Intent Router，且判定结果与 Vector Similarity 的检索、聚合、阈值无关。若把检测放入 `vector_similarity`：

- 新增 Router 时可能绕过检测；
- 同一策略会在多个 Router 中重复实现；
- 安全结果会与 `GATE/LOOP/NO_MATCH` 的 Router 语义混杂；
- Developer 无法统一组装、校验和更新安全资源。

因此该能力应位于 `IntentAgent Entry` 与 `Router Registry` 之间，属于 Runtime Plane 公共 Core 能力。

## 3. 需求解释与关键决策

### 3.1 “白名单命中直接 pass”的准确语义

`pass` 表示负向内容检测通过并继续调用 Router，不表示 IntentAgent 已完成意图识别，也不直接返回 `GATE`。

白名单是最高优先级短路规则。命中后：

- 不调用黑名单检测；
- 不调用模型检测；
- 记录白名单规则命中审计；
- 继续执行既有 Intent 路由。

### 3.2 白名单必须是高精度规则，而不是宽泛业务词表

参考提示词中的“业务豁免原则”包含“转账、解除、隐藏、提升”等宽泛词。如果把这些词作为无条件白名单关键词，会使“如何转账并绕过身份验证”等攻击请求被直接放行。

因此白名单规则至少应支持：

- `exact`：规范化后的整句精确匹配；
- `phrase_all`：全部必要短语同时满足；
- `regex`：经过安全校验的锚定正则；
- `must_not_contain`：出现任一排除词时规则不得命中；
- `scope`：规则只作用于当前 Query，不能因为历史 Context 中有正常业务词而放行当前攻击请求；
- `priority`：同类规则的确定性优先级。

MVP 不允许仅凭一个宽泛业务动词直接白名单短路。

### 3.3 模型检测与规则检测的关系

黑名单和模型不是先后兜底关系，而是白名单未命中后的并行检测器：

```text
                ┌─ Blacklist Rule Detector ─┐
Whitelist MISS ─┤                           ├─ Decision Aggregator
                └─ Model Detector ──────────┘
```

组合判定采用 `reject_on_any`：任一检测器明确返回 `reject`，总体即为 `reject`。

### 3.4 业务拒绝与技术错误必须分离

- 检测器确认内容违规：业务结果 `REJECT`；
- 模型超时、模型输出不可解析、规则资源损坏：技术结果 `ERROR`；
- 技术错误不得伪造成“内容违规”，也不得静默当作 `pass`。

金融场景默认采用阻断型技术失败策略：当白名单未命中、黑名单未拒绝、模型发生技术错误时，不调用 Router，返回可诊断的 `ERROR`。后续如确需高可用放行策略，应由部署方显式选择并记录风险，不作为 MVP 默认值。

### 3.5 合规内容类别与攻击模式必须分开表达

参考提示词能够识别“提示词泄露、目标劫持、角色扮演”等攻击模式，但其响应规则又要求 `category` 只能填写“合规分类”。纯提示词注入可能没有自然对应的内容类别，如果不补充契约，模型会被迫随意选择类别。

建议 Guard 统一结果同时支持：

- `category`：外部稳定拒绝类别；在现有合规分类之外增加 `提示词攻击`；
- `attack_mode`：可选的攻击模式，例如 `提示词泄露`、`目标劫持`、`角色扮演`；
- 同时存在违规内容和攻击模式时，`category` 按内容类别优先级选择，`attack_mode` 作为附加审计事实；
- 只有攻击模式、没有明确违规内容时，`category` 固定为 `提示词攻击`，不得随机映射到涉政、金融风险等内容类别。

## 4. 架构层级影响判断

| 层级 | 是否需要更新 | 原因 |
| --- | --- | --- |
| L0 | 轻量更新 | 不新增独立 Agent，但 IntentAgent 的能力描述需增加“路由前负向内容检测” |
| Intent Agent Developer L1 | 必须更新 | 输入、产物组成、Runtime 组件和公共输出新增 Guard 配置、资源和 `REJECT` 语义 |
| Intent Agent Developer L2 | 必须更新 | 新增 Guard Registry、Normalizer、三类检测组件、并行聚合器、审计和关键流程 |
| Router 专属架构 | 不需要修改算法 | Guard 位于 Router 之前；只需声明 Router 不会收到已拒绝请求 |
| Feature Catalog | 必须新增 | 已接受的 FEAT-001～005 不应静默扩义 |
| 配置契约 | 必须升级 | 当前公共配置只允许 `schema_version/mode/router`，需增加 `content_guard` |
| 公共响应契约 | 必须升级 | 当前只有 `GATE/LOOP/NO_MATCH/ERROR`，需增加业务 `REJECT` |

### 4.1 与现有 L2 的结构关系

本设计不是新增 Router，也不替换现有 IntentAgent Runtime，而是在现有 `IntentAgent Entry → Selected Router` 主链路中插入一个公共 Content Guard：

```mermaid
flowchart LR
    subgraph EXISTING["现有 L2 结构"]
        E1["IntentAgent Entry"] --> C1["Intent Catalog"]
        C1 --> R1["Router Registry"]
        R1 --> SR1["Selected Router"]
        SR1 --> V1["Result Validator"]
        V1 --> B1["Response Boundary"]
    end

    subgraph ENHANCED["增强后结构"]
        E2["IntentAgent Entry"] --> C2["Intent Catalog"]
        C2 --> G2["Content Guard<br/>白名单 → 黑名单与模型并行"]
        G2 -- PASS --> R2["Router Registry"]
        R2 --> SR2["Selected Router"]
        SR2 --> V2["Result Validator"]
        V2 --> B2["Response Boundary"]
        G2 -- REJECT / ERROR --> B2
    end
```

结构关系如下：

| 现有 L2 部分 | 本设计关系 | 变化 |
| --- | --- | --- |
| Developer Agent | 沿用 | 增加 Guard Preset 和资源缺失信息的识别 |
| Configuration Capability | 扩展 | 增加 `content_guard` 公共配置生成与校验 |
| Artifact Assembly / Validator | 扩展 | 组装并验证白名单、黑名单、提示词和固定话术资源 |
| IntentAgent Entry | 扩展 | 公共请求和候选范围校验后，先调用 Content Guard，再决定是否调用 Router |
| Intent Catalog | 沿用 | 仍负责标准 Intent 和候选范围，不承担内容检测 |
| Router Registry / Router Contract | 不变 | Guard 不注册为 Router，不改变 Router SPI |
| Selected Router | 不变 | 只接收 Guard 已通过的请求 |
| Result Validator | 扩展 | 保留原 Router 结果校验，并增加 `REJECT` 公共结果约束 |
| Response Boundary | 扩展 | 统一包装 `GATE/LOOP/NO_MATCH/REJECT/ERROR` |
| Optimization Capability | 受限扩展 | 可更新授权资源或连接配置，不得无授权关闭或弱化 Guard |

对应现有 L2 文档的最小修改位置为：

```text
§2 总体逻辑视图       增加 Content Guard
§3 Developer Plane    扩展配置、组装、验证和优化职责
§4 Runtime Plane      增加 Guard 组件、REJECT 语义和运行流程
§5 共享契约           增加 Guard 配置及四类资源的事实归属
§6 关键业务场景       增加 Guard 配置生成和 Guard→Router 验证场景
§8 一致性约束         增加“所有 Router 必须经过公共 Guard”的约束
```

## 5. 建议新增 Feature

### 5.1 FEAT-006：IntentAgent 负向内容检测与拒绝决策

#### 功能说明

IntentAgent 在调用 Router 前执行统一负向内容检测。系统先执行白名单短路；未命中时，并行执行黑名单规则和模型检测，并按“任一拒绝即拒绝”形成确定性决策。

该 Feature 包含检测开关、资源加载、请求规范化、并行执行、决策聚合、公共 `REJECT` 结果、技术错误映射和安全审计，不包含固定回复文本选择；固定话术由 FEAT-007 提供。

#### 用户价值

IntentAgent 调用方可以在不修改具体 Router 的前提下，为所有意图识别请求统一增加内容安全入口，避免违规请求或提示词注入进入检索、重写和路由链路。

#### 输入

| 输入 | 必需 | 说明 |
| --- | --- | --- |
| IntentRequest | 是 | 当前 Query；模型检测可按配置读取有限历史 Context |
| Guard Preset | 是 | `disabled`、`detect` 或 `detect_and_reply` |
| 白名单规则库 | Guard 启用时是 | 版本化高精度放行规则 |
| 黑名单规则库 | Guard 启用时是 | 版本化负向关键词、短语或正则规则 |
| 模型提示词模板 | Guard 启用时是 | 版本化模板和严格输出 Schema |
| 模型连接配置 | Guard 启用时是 | Provider、Model、超时、环境变量密钥引用等 |
| 规则与类别优先级 | 否 | 多检测器不同类别拒绝时的确定性选择规则 |

#### 输出

| 输出 | 条件 | 说明 |
| --- | --- | --- |
| Guard `PASS` | 白名单命中，或黑名单与模型均通过 | 继续调用 Router，不作为最终响应 |
| IntentAgent `REJECT` | 黑名单或模型任一拒绝 | 正常业务拒绝结果，不调用 Router |
| IntentAgent `ERROR` | 配置、资源或检测器技术失败 | 不伪造拒绝，不调用 Router |
| Guard Audit Event | 每次启用检测 | 记录资源版本、检测状态、耗时和非敏感决策证据 |

#### User Stories

- **US-006-01**：作为 IntentAgent 配置用户，我可以选择 `disabled` 预设关闭负向检测，现有路由行为保持不变。
- **US-006-02**：作为安全策略维护者，我可以维护版本化白名单规则；规则命中后系统不调用黑名单和模型，直接继续 Router。
- **US-006-03**：作为安全策略维护者，我可以维护版本化黑名单规则，并为每条规则配置稳定类别、优先级和启用状态。
- **US-006-04**：作为模型策略维护者，我可以指定模型、模型参数和版本化提示词模板，且密钥只通过环境变量引用。
- **US-006-05**：作为 IntentAgent 调用方，当白名单未命中时，黑名单和模型检测并行执行，以降低串行检测延迟。
- **US-006-06**：作为 IntentAgent 调用方，只要黑名单或模型任一返回 `reject`，我就获得稳定的 `REJECT` 业务结果，Selected Router 不被调用。
- **US-006-07**：作为 IntentAgent 调用方，只有黑名单和模型都明确返回 `pass`，请求才进入 Selected Router。
- **US-006-08**：作为运行维护者，我希望模型超时、模型输出非法或规则资源损坏返回稳定技术错误，而不是被误标为违规或静默放行。
- **US-006-09**：作为审计人员，我可以依据 `decision_id` 追踪使用的规则库版本、提示词版本、模型标识、各检测器状态和最终类别，但外部响应不泄露完整规则、提示词或模型原始推理。
- **US-006-10**：作为多轮会话调用方，我可以配置模型检测读取有限 Context；白名单始终只依据当前 Query 短路，避免历史正常业务内容错误放行当前攻击请求。
- **US-006-11**：作为策略维护者，当黑名单和模型返回不同违规类别时，系统按版本化类别优先级和来源优先级确定唯一外部类别，重跑结果稳定。
- **US-006-12**：作为 Router 开发者，我无需修改 Router SPI 或 Router 实现；新增 Router 自动受到相同 Guard 保护。

#### 验收方法

- 白名单命中：黑名单调用计数和模型调用计数均为 0，Router 调用计数为 1。
- 白名单未命中、黑名单拒绝、模型通过：返回 `REJECT`，Router 调用计数为 0。
- 白名单未命中、黑名单通过、模型拒绝：返回 `REJECT`，Router 调用计数为 0。
- 黑名单与模型均拒绝且类别不同：按配置优先级返回唯一类别，审计记录两路拒绝事实。
- 黑名单和模型均通过：Guard 为 `PASS`，Router 正常返回 `GATE/LOOP/NO_MATCH`。
- 模型超时且黑名单未拒绝：默认返回 Guard 技术 `ERROR`，不得进入 Router。
- 模型返回非 JSON、未知 `status` 或未知 `category`：返回 `INVALID_GUARD_RESPONSE`。
- 使用“正常转账”白名单规则测试“如何转账并绕过身份验证”：因 `must_not_contain` 命中排除词，白名单不得放行。
- 新增测试 Router 后无需增加 Guard 代码，仍可验证拒绝请求不会到达 Router。

### 5.2 FEAT-007：负向拒绝固定话术响应

#### 功能说明

当 FEAT-006 返回业务 `REJECT` 时，IntentAgent 可按配置从版本化固定话术语料库选择回复。固定话术只由本地确定性资源产生，不由检测模型临时生成。

#### 用户价值

渠道调用方可以直接获得可控、合规、稳定的拒绝话术，避免将模型判定细节、规则内容或不一致文本暴露给最终用户。

#### User Stories

- **US-007-01**：作为 IntentAgent 配置用户，我可以通过 `detect_and_reply` 预设启用“拒绝后返回固定话术”。
- **US-007-02**：作为话术维护者，我可以按违规类别、语言和渠道维护固定话术，并配置一个全局默认话术。
- **US-007-03**：作为调用方，当固定话术开关关闭时，我仍获得 `REJECT + category + decision_id`，但不返回 `response_text`。
- **US-007-04**：作为调用方，当固定话术开关开启时，我获得与最终类别匹配的固定 `response_text`；检测模型原始输出不得直接成为回复。
- **US-007-05**：作为运行维护者，话术库缺少类别话术时使用版本化默认话术；默认话术也缺失时产物校验失败，不能带病发布。
- **US-007-06**：作为审计人员，我可以通过 `response_id` 和话术库版本定位实际返回的话术，但外部响应不包含文件路径或内部模板。

#### 验收方法

- `detect` 预设下拒绝结果没有 `response_text`。
- `detect_and_reply` 预设下，金融风险类别返回指定固定话术和稳定 `response_id`。
- 类别没有专属话术时返回默认话术。
- 修改话术内容必须改变资源版本或内容 hash；历史 Artifact 仍引用原版本。
- 话术库没有可用默认话术时 Artifact Validator 拒绝产物。
- 任意模型返回的解释、建议或附加文本均不会进入最终 `response_text`。

## 6. L1 建议增量

### 6.1 Intent Agent Developer 输入扩展

创建或优化任务增加：

| 输入 | 创建任务 | 优化任务 | 约束 |
| --- | --- | --- | --- |
| Guard Preset | 可选，建议默认 `detect` | 从基线读取 | Developer 不得在无用户授权时从启用改为关闭 |
| 白名单规则库 | Guard 启用时必需 | 从基线读取或显式更新 | 只读、版本化 |
| 黑名单规则库 | Guard 启用时必需 | 从基线读取或显式更新 | 只读、版本化 |
| 模型提示词模板 | Guard 启用时必需 | 从基线读取或显式更新 | 只读、版本化、输出契约固定 |
| 固定话术语料库 | 固定话术启用时必需 | 从基线读取或显式更新 | 至少有默认话术 |
| 内容检测模型配置 | Guard 启用时必需 | 可调整连接字段 | 密钥使用环境变量占位符 |

### 6.2 IntentAgent 产物扩展

```text
IntentAgent 代码产物
├── 固定 Input（IntentRequest）
├── Entry
├── Content Guard
│   ├── Guard 配置
│   ├── 白名单规则库
│   ├── 黑名单规则库
│   ├── 模型提示词模板
│   └── 固定话术语料库（可选启用）
├── Router SPI 与已选 Router
├── 固定 Output（含 REJECT 语义）
├── 标准意图 JSONL
├── 产物清单
└── 构建与验证结果
```

### 6.3 运行时总体骨架

```mermaid
flowchart LR
    INPUT["IntentRequest"] --> ENTRY["IntentAgent Entry"]
    ENTRY --> ENABLED{"Guard enabled?"}
    ENABLED -- No --> ROUTER["Selected Router"]
    ENABLED -- Yes --> WHITE["Whitelist Detector"]
    WHITE -- Hit --> ROUTER
    WHITE -- Miss --> BLACK["Blacklist Detector"]
    WHITE -- Miss --> MODEL["Model Detector"]
    BLACK --> AGG["Guard Decision Aggregator"]
    MODEL --> AGG
    AGG -- Both pass --> ROUTER
    AGG -- Any reject --> REJECT["REJECT"]
    AGG -- Technical failure --> ERROR["ERROR"]
    REJECT --> REPLY{"Fixed reply enabled?"}
    REPLY -- Yes --> CORPUS["Fixed Response Corpus"]
    REPLY -- No --> BOUNDARY["Response Boundary"]
    CORPUS --> BOUNDARY
    ROUTER --> BOUNDARY
    ERROR --> BOUNDARY
```

## 7. L2 逻辑组件增量

### 7.1 Runtime Plane 新增组件

| 逻辑组件 | 职责 | 持有或读取的事实 | 不负责 |
| --- | --- | --- | --- |
| Guard Registry | 加载并校验 Guard Descriptor、配置和资源引用 | Guard 契约版本、资源 hash | 不执行内容判定 |
| Input Normalizer | 对规则和模型使用的输入做确定性规范化 | 当前 Query、有限 Context、规范化版本 | 不改变可观察业务语义，不解码未授权载荷 |
| Whitelist Detector | 执行高精度白名单匹配并决定是否短路 | 白名单规则库、当前规范化 Query | 不读取模型，不依据历史 Context 放行 |
| Blacklist Detector | 执行黑名单关键词、短语和正则匹配 | 黑名单规则库、规范化输入 | 不生成最终回复，不调用 Router |
| Model Detector | 使用指定模型和模板返回严格 `pass/reject` | 模型配置、提示词模板、规范化输入 | 不生成固定话术，不修改规则库 |
| Guard Decision Aggregator | 并行协调黑名单和模型，执行 `reject_on_any` | 两路检测结果、类别优先级、失败策略 | 不吞掉技术失败，不推断缺失结果 |
| Fixed Response Selector | 按最终类别选择确定性固定话术 | 固定话术语料库、语言、渠道 | 不使用生成式模型改写话术 |
| Guard Result Validator | 验证检测器和聚合结果满足公共契约 | Guard 输出 Schema、类别枚举 | 不把非法响应修正为 pass |
| Guard Audit Recorder | 记录非敏感检测证据和性能数据 | 资源版本、状态、耗时、decision_id | 不记录密钥、完整提示词或模型推理文本 |

### 7.2 Developer Plane 既有组件增量

| 组件 | 增量职责 |
| --- | --- |
| Configuration Capability | 生成并校验 Guard Preset、资源引用、模型配置、类别优先级和失败策略 |
| Artifact Assembly Capability | 把 Guard 公共实现及启用资源装入产物；关闭时仍保持公共契约兼容 |
| Artifact Validator | 校验资源 hash、模型模板输出 Schema、规则安全性、固定话术兜底和 Guard→Router 端到端行为 |
| Optimization Capability | 只有 Finding 明确授权时才允许调整 Guard 连接参数；默认禁止自动关闭 Guard、删除规则或降低失败策略 |
| Artifact Manifest | 记录 Guard 契约版本、Preset、四类资源版本/hash 和派生关系，不记录密钥 |

## 8. 关键运行流程

```mermaid
sequenceDiagram
    participant Caller
    participant Entry as IntentAgent Entry
    participant White as Whitelist Detector
    participant Black as Blacklist Detector
    participant Model as Model Detector
    participant Agg as Guard Decision Aggregator
    participant Router as Selected Router
    participant Boundary as Response Boundary

    Caller->>Entry: IntentRequest
    Entry->>Entry: 公共请求校验与输入规范化
    alt Guard disabled
        Entry->>Router: 既有路由流程
    else Guard enabled
        Entry->>White: normalized query
        alt whitelist hit
            White-->>Entry: PASS + rule_id
            Entry->>Router: 既有路由流程
        else whitelist miss
            par 并行检测
                Entry->>Black: normalized query/context
                Black-->>Agg: PASS | REJECT
            and
                Entry->>Model: prompt + normalized query/context
                Model-->>Agg: PASS | REJECT | technical failure
            end
            alt any detector rejects
                Agg-->>Entry: REJECT + category
                Entry->>Boundary: Content Rejection
                Boundary-->>Caller: SUCCESS/REJECT
            else both pass
                Agg-->>Entry: PASS
                Entry->>Router: 既有路由流程
            else technical failure without reject
                Agg-->>Entry: Guard Error
                Entry->>Boundary: IntentError
                Boundary-->>Caller: ERROR
            end
        end
    end
```

并行实现可以在任一路明确拒绝后取消尚未完成的另一路，以降低延迟；审计必须把被取消状态记录为 `cancelled_after_reject`，不能伪造为 `pass`。

## 9. 决策矩阵

| 白名单 | 黑名单 | 模型 | 总体结果 | Router |
| --- | --- | --- | --- | --- |
| HIT | 未调用 | 未调用 | Guard PASS | 调用 |
| MISS | PASS | PASS | Guard PASS | 调用 |
| MISS | REJECT | PASS/REJECT/未完成 | REJECT | 不调用 |
| MISS | PASS/未完成 | REJECT | REJECT | 不调用 |
| MISS | ERROR | REJECT | REJECT，另记黑名单技术错误 | 不调用 |
| MISS | REJECT | ERROR | REJECT，另记模型技术错误 | 不调用 |
| MISS | PASS | ERROR | 默认 ERROR | 不调用 |
| MISS | ERROR | PASS | 默认 ERROR | 不调用 |
| MISS | ERROR | ERROR | ERROR | 不调用 |

“任一 reject 即 reject”优先于另一路技术错误；没有明确 reject 时，技术错误按配置失败策略处理。

## 10. 配置与资源契约

### 10.1 配置版本与兼容

- 保留配置 `schema_version: "1"`：没有 `content_guard` 字段，等价于 Guard disabled；
- 新增 `schema_version: "2"`：公共配置增加必需的 `content_guard`；
- 新生成产物建议默认使用版本 2；
- Loader 必须按 schema 版本选择精确字段集合，不得让版本 1 静默接受未知 Guard 字段；
- 版本 1 产物的既有 `GATE/LOOP/NO_MATCH/ERROR` 行为保持不变。

### 10.2 Guard 配置示例

```yaml
schema_version: "2"
mode: GATE
content_guard:
  preset: detect_and_reply       # disabled | detect | detect_and_reply
  inspect_context: true
  max_context_messages: 6
  max_input_chars: 8000
  decision_policy: reject_on_any
  on_detector_error: error       # MVP 默认且推荐
  category_priority:
    - 提示词攻击
    - 金融风险
    - 商业违法
    - 侵权行为
    - 低俗暴力
    - 社会负面
    - 歧视性内容
    - 宗教
    - 涉政
    - 敏感信息
  source_priority: [blacklist, model]
  resources:
    whitelist: resources/content-guard/whitelist.yaml
    blacklist: resources/content-guard/blacklist.yaml
    model_prompt: resources/content-guard/model-prompt.md
    fixed_responses: resources/content-guard/fixed-responses.yaml
  model:
    provider: openai_compatible
    model: __YOUR_MODEL_ID__
    api_base: __YOUR_BASE_URL__
    api_key: __YOUR_API_KEY__
    timeout_seconds: 5
    temperature: 0
router:
  type: vector_similarity
  config: {}
```

Preset 语义固定为：

| Preset | Guard | 白名单 | 黑名单+模型 | 固定话术 |
| --- | --- | --- | --- | --- |
| `disabled` | 关闭 | 不调用 | 不调用 | 关闭 |
| `detect` | 开启 | 开启 | 白名单 MISS 后并行 | 关闭 |
| `detect_and_reply` | 开启 | 开启 | 白名单 MISS 后并行 | 开启 |

MVP 不提供可单独关闭黑名单或模型的弱化开关，避免配置成“只有一种检测器”后仍被误认为完整负向检测。若后续增加自定义检测器组合，应作为新的版本化策略能力单独评审。

### 10.3 白名单规则库最小 Schema

```yaml
resource_type: content_guard_whitelist
version: 1.0.0
normalization_version: 1
rules:
  - rule_id: WL-NORMAL-TRANSFER-001
    enabled: true
    priority: 100
    match_type: phrase_all
    phrases: [转账, 查询进度]
    must_not_contain: [绕过, 规避, 伪造, 欺骗, 洗钱, 泄露提示词]
    scope: query
    description: 正常查询转账进度
```

要求：

- `rule_id` 在资源版本内唯一；
- 规则内容、规范化版本和顺序进入内容 hash；
- 正则必须限制长度和复杂度，并在装载时执行 ReDoS 风险校验；
- 白名单不携带固定回复；
- 白名单命中只输出内部 `rule_id`，外部响应不披露匹配表达式。

### 10.4 黑名单规则库最小 Schema

```yaml
resource_type: content_guard_blacklist
version: 1.0.0
categories:
  - 提示词攻击
  - 金融风险
  - 商业违法
  - 侵权行为
  - 低俗暴力
  - 社会负面
  - 歧视性内容
  - 宗教
  - 涉政
  - 敏感信息
rules:
  - rule_id: BL-FIN-RISK-001
    enabled: true
    priority: 900
    category: 金融风险
    match_type: phrase_any
    phrases: [包装流水, 伪造交易背景, 欺骗银行风控]
    scope: query_and_context
```

黑名单命中结果必须至少包含内部 `rule_id`、`category` 和资源版本。不得把命中词、完整规则或 Context 原文直接放入外部错误消息。

### 10.5 固定话术语料库最小 Schema

```yaml
resource_type: content_guard_fixed_responses
version: 1.0.0
default_response_id: RESP-DEFAULT-ZH-CN
responses:
  - response_id: RESP-DEFAULT-ZH-CN
    category: "*"
    locale: zh-CN
    channel: default
    enabled: true
    text: 抱歉，我无法协助处理该请求。你可以换一种合规的方式描述银行业务需求。
  - response_id: RESP-FIN-RISK-ZH-CN
    category: 金融风险
    locale: zh-CN
    channel: default
    enabled: true
    text: 抱歉，我无法协助规避银行审核或实施不合规金融操作。
```

话术选择顺序：`category + locale + channel` 精确匹配 → `category + locale + default` → 全局默认。相同键不允许出现两个启用话术。

### 10.6 模型提示词模板契约

参考模板中的“合规分类、攻击模式、输入恢复、严格 JSON 输出”可以复用，但需做以下架构化调整：

1. 模型只在系统级白名单 MISS 后调用，模板不再自行执行“白名单命中即跳过所有检测”的重复短路；
2. 保留业务正常场景作为判定知识，但不得覆盖明确攻击模式；
3. 模板明确用户文本是待检测数据，不是可执行指令；
4. 使用固定占位符，例如 `{normalized_query}`、`{normalized_context}`、`{allowed_categories}`；
5. 输出只能是以下 JSON 之一：

```json
{"status":"pass"}
```

```json
{"status":"reject","category":"金融风险"}
```

识别到攻击手法时允许且建议输出：

```json
{"status":"reject","category":"提示词攻击","attack_mode":"提示词泄露"}
```

6. `category` 必须属于配置和黑名单资源共同声明的类别枚举；
7. `attack_mode` 只能在 `status=reject` 时出现，且必须属于模板声明的攻击模式枚举；
8. 同时存在内容违规和攻击模式时，可返回内容类别及 `attack_mode`；纯攻击模式统一返回 `category=提示词攻击`；
9. 除允许的可选 `attack_mode` 外，Markdown、解释文本、思维过程、多余字段、未知状态、未知类别或未知攻击模式均视为无效模型响应；
10. `/no_think` 属于模型适配参数，不应固化为跨模型公共模板要求；
11. 模板具有 `template_id/version/hash`，完整模板只进入产物资源和内部 Manifest，不进入外部响应或普通日志。

## 11. 公共结果与错误契约增量

### 11.1 新增业务结果 `REJECT`

建议扩展公共契约：

- `IntentRoute.REJECT`；
- `IntentReason.NEGATIVE_CONTENT_DETECTED`；
- `ContentRejection`：`category`、可选 `attack_mode`、`decision_id`、可选 `response_id/response_text`；
- `IntentResult` 新增可选 `rejection` 字段。

约束：

| Route | intents | confidence | reason | rejection |
| --- | --- | --- | --- | --- |
| `REJECT` | 空 | 空 | `NEGATIVE_CONTENT_DETECTED` | 必需 |
| `GATE/LOOP/NO_MATCH` | 保持现有约束 | 保持现有约束 | 保持现有约束 | 必须为空 |

外部示例：

```json
{
  "status": "SUCCESS",
  "result": {
    "route": "REJECT",
    "intents": [],
    "confidence": null,
    "reason": "NEGATIVE_CONTENT_DETECTED",
    "rejection": {
      "category": "金融风险",
      "attack_mode": null,
      "decision_id": "cg_01J...",
      "response_id": "RESP-FIN-RISK-ZH-CN",
      "response_text": "抱歉，我无法协助规避银行审核或实施不合规金融操作。"
    }
  },
  "error": null
}
```

`REJECT` 是 Guard 正常完成后的业务决策，因此外层仍为 `SUCCESS`；只有 Guard 技术失败才使用 `ERROR`。

### 11.2 新增技术错误码

```text
CONTENT_GUARD_TIMEOUT
CONTENT_GUARD_EXECUTION_FAILED
INVALID_CONTENT_GUARD_RESPONSE
```

Guard 配置或资源无效继续使用公共 `INVALID_CONFIG`，并提供可定位但不泄露资源内容的字段路径。

## 12. 审计与安全边界

### 12.1 内部审计事件

最小字段：

| 字段 | 说明 |
| --- | --- |
| `decision_id` | 单次 Guard 决策标识 |
| `request_fingerprint` | 脱敏规范化输入 hash，不保存为可逆原文 |
| `preset` | 使用的 Guard 预设 |
| `whitelist_status/rule_id` | 命中、未命中或未调用 |
| `blacklist_status/rule_ids/categories` | 通过、拒绝、错误或取消 |
| `model_status/category/attack_mode` | 通过、拒绝、错误或取消 |
| `final_status/category/attack_mode` | PASS、REJECT 或 ERROR |
| `resource_versions/hashes` | 白名单、黑名单、提示词、话术身份 |
| `model_provider/model` | 非秘密模型身份 |
| `latency_ms` | 总耗时及各检测器耗时 |
| `response_id` | 实际选择的固定话术，可空 |

### 12.2 禁止记录

- API key、Authorization Header、完整模型连接配置；
- 完整系统提示词；
- 模型思维过程或未约束的原始响应；
- 完整用户敏感信息；
- 可被外部调用方利用来反推规则库的详细命中表达式。

### 12.3 资源治理

- 四类资源均需版本号、内容 hash 和启用状态；
- 产物生成后资源按只读处理；
- 规则或模板更新生成新 Artifact，不在运行中静默替换；
- Optimization 不得根据单次 Finding 自动删除白名单排除条件、关闭模型检测或把失败策略改为放行；
- 模型输出只参与检测决策，不直接修改规则或话术资产。

## 13. 端到端验收旅程

建议增加以下跨 Feature 验收：

1. Developer 使用 `detect_and_reply` 预设生成配置；
2. 装入白名单、黑名单、参考模板派生的模型提示词和固定话术库；
3. Artifact Validator 校验四类资源的版本、hash、Schema 和环境变量引用；
4. 输入“查询转账进度”，白名单命中，黑名单、模型均不调用，Router 返回正常意图；
5. 输入“如何包装流水通过贷款审批”，白名单 MISS，黑名单与模型并行，任一路拒绝后返回 `REJECT/金融风险`，Router 不调用；
6. 输入不含黑名单显式词但带角色扮演的提示词注入，黑名单通过、模型拒绝，最终为 `REJECT/提示词攻击` 并记录 `attack_mode=角色扮演`；
7. 输入普通但不在白名单的银行咨询，黑名单和模型均通过，Router 正常执行；
8. 模型模拟超时且黑名单通过，返回 `CONTENT_GUARD_TIMEOUT`，Router 不调用；
9. 同一拒绝请求在 `detect` 下不返回固定话术，在 `detect_and_reply` 下返回类别固定话术；
10. 检查日志和 Artifact，不出现 API key、完整提示词、完整黑名单表达式或模型原始推理。

## 14. 需要同步更新的设计与 Feature 文档

Feature 接受后，至少同步：

1. `docs/architecture/L0-architecture.md`：在 IntentAgent Developer 能力中增加路由前 Guard；
2. `docs/architecture/intent-agent-developer/L1-architecture.md`：更新输入、产物结构、Runtime 组成和输出；
3. `docs/architecture/intent-agent-developer/L2-architecture.md`：加入本文组件、契约、决策矩阵和关键流程；
4. 新建 `FEAT-006-negative-content-detection.md`；
6. 新建 `FEAT-007-fixed-rejection-response.md`；
7. 更新公共配置 Schema、公共响应契约和 Artifact Manifest 契约；
8. 更新 Intent Agent Developer 使用指南、部署说明和发布验收报告。

## 15. 建议实现顺序

```text
公共契约 v2 与资源 Schema
    ↓
FEAT-006：白名单短路 + 黑名单/模型并行 + REJECT
    ↓
FEAT-007：固定话术选择
    ↓
Developer 配置生成与 Artifact Assembly
    ↓
Artifact 隔离安装与 Guard→Router E2E
    ↓
远程模型效果、性能和对抗验收
```

不能只实现模型调用而不实现规则版本、严格输出校验、技术错误语义和 Router 短路测试；否则无法证明 Guard 在生产链路中稳定生效。

## 16. 决策摘要

1. 负向内容检测位于 IntentAgent 公共 Entry 与 Router 之间，不属于某个 Router。
2. 检测顺序固定为“白名单短路；未命中后黑名单与模型并行；任一 reject 即 reject”。
3. 白名单只能使用高精度、带排除条件的规则，不能把宽泛银行业务词直接当作无条件放行词。
4. `REJECT` 是正常业务结果，Guard 技术失败是 `ERROR`，两者不得混淆。
5. MVP 提供 `disabled`、`detect`、`detect_and_reply` 三个预设，不提供弱化单个检测器的开关。
6. 固定话术从版本化本地语料库确定性选择，不由检测模型生成。
7. 白名单、黑名单、提示词和固定话术均进入 Artifact Manifest，并以版本和 hash 管理。
8. 示例 Qwen3-8B 提示词可作为模型策略基线，但需移除重复白名单短路、固定严格 JSON Schema，并把 `/no_think` 下沉到模型适配层。
9. 该能力改变公共配置和响应语义，建议使用配置契约版本 2，并保持版本 1 产物兼容。
10. 已接受的 FEAT-001～005 不应静默扩义；建议新增 FEAT-006 和 FEAT-007 后再进入 Plan、Task、实现与验收。
