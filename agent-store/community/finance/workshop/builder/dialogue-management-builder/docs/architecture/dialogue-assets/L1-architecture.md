# Dialogue Assets L1 架构（FEAT-001：受审核话术资产与版本治理）

## 1. 模块功能

dialogue-assets 是 Dialogue Management Builder 的治理基座：以三级版本树
（外呼流程版本 → 可复用节点版本 → 话术/模板/语音版本）管理全部审核资产，
提供发布闭包、运行绑定、确定性解析、版本比较、安全回滚与输出门禁。

本模块不实现对话态势、策略选择或降级决策（FEAT-002~004），不渲染真实音频，
不代替银行审批。

## 2. 输入输出

| 方向 | 内容 |
|---|---|
| 输入 | 合成话术/话术簇/受控模板/语音引用（JSON 登记文件）；外部人工审核结论（以 `approved` 状态输入）；结构化门禁请求（运行 ID + NodeRef + AssetRef + 受控变量 + 选择依据） |
| 输出 | 版本化存储、DependencyManifest、RunBinding、OutputRecord（五层版本追溯 + 结构化依据）、GateDenial（稳定原因码） |

## 3. 组件设计

| 组件 | 文件 | 职责 |
|---|---|---|
| Models | `models.py` | 严格 Pydantic 模型：ScriptAsset/ScriptCluster/ControlledTemplate/VoiceAsset/ReusableNode/CallFlow/DependencyManifest；Ref 类型；`draft→approved→retired` 状态机；content_sha256 审计摘要 |
| Errors | `errors.py` | 公开稳定错误码族（UNKNOWN_REF/IMMUTABLE_VIOLATION/OUT_OF_MANIFEST/VAR_*/VOICE_*/NOT_APPROVED/RETIRED/RESOLUTION_FAILED…） |
| Store | `store.py` | append-only 版本化 JSON 存储：按 (kind, id, version) 寻址；登记时计算内容摘要；重复登记即 IMMUTABLE_VIOLATION |
| Render | `render.py` | 受控模板渲染（仅声明变量替换、类型/格式校验、审计摘要）；语音按文本版本匹配解析 |
| Catalog | `catalog.py` | 节点/流程引用校验与发布前提；节点/流程版本 diff；默认流程版本目录（回滚落点） |
| Release | `release.py` | 发布依赖闭包 → 固化不可变 DependencyManifest；运行绑定；沿 Manifest 的完整性校验解析（失败关闭） |
| Gate | `gate.py` | 输出门禁：结构化请求 → Manifest 解析 → 状态/归属/变量/语音校验 → OutputRecord 或 GateDenial |

```mermaid
flowchart LR
    DATA["data/sample/*.json（合成资产）"] --> STORE["store.py 版本库"]
    STORE --> CATALOG["catalog.py 节点/流程目录"]
    CATALOG -->|"publish_flow"| REL["release.py 发布+运行绑定"]
    REL -->|"RunBinding"| GATE["gate.py 输出门禁"]
    STORE --> RENDER["render.py 渲染+语音解析"]
    RENDER --> GATE
    GATE -->|"OutputRecord / GateDenial"| CALLER["调用方（FEAT-002~006）"]
```

## 4. 关键语义

### 4.1 三级版本树

```text
FlowRef(flow_id, version) ─ 精确引用 ─→ NodeRef(node_id, version)
      ─ 精确引用 ─→ AssetRef(asset_id, version)（话术 / 受控模板 / 语音）
```

- 引用即解析，不复制定义；已发布流程固定精确节点版本；
- 节点新版本只有被显式纳入新流程版本才影响后续运行；
- 版本标识 = 每实体单调 `version` + `content_sha256`（审计摘要，不含生命周期状态）。

### 4.2 发布与运行绑定

- 发布前提：依赖闭包完整、全部引用存在、节点与资产 `approved`；
- DependencyManifest 在发布时固化且不可变；运行创建时绑定唯一流程版本 + Manifest；
- 运行期解析只沿 Manifest：新版本发布、默认版本切换均不影响进行中运行；
- 绑定依赖缺失/损坏（content_sha256 校验失败）→ `RESOLUTION_FAILED` 失败关闭。
- 发布闭包包含话术间接引用的模板和语音，按资产种类、ID、精确版本去重并
  固化内容摘要。输出前同时核对登记摘要与发布摘要；不会因同一版本的记录
  被改写并重新计算摘要而接受新内容。模板和语音模型没有独立审核状态，
  其内容由审核话术的精确引用和冻结摘要约束。
- 老依赖快照若没有包含模板或语音，输出返回 `OUT_OF_MANIFEST`，必须显式
  重新发布并绑定完整快照；正在运行的绑定不自动升级、不回退最新版本。

### 4.3 输出门禁

- 只接受结构化请求（运行 ID + NodeRef + AssetRef + 受控变量 + 选择依据）；
- 校验顺序：Manifest 钉住 → 依赖完整性 → 节点归属 → 话术状态 → 变量 → 语音；
- 通过 → `OutputRecord`（流程/节点/话术/文本/语音五层版本 + 结构化依据）；
- 拒绝 → 稳定原因码（`OUT_OF_MANIFEST`/`NOT_APPROVED`/`RETIRED`/`VAR_*`/
  `VOICE_*`/`RESOLUTION_FAILED`），零可播放输出。
- 节点与话术均在每次输出时重查生命周期状态；绑定后停用节点同样立即拒绝。

## 5. 数据样例

`data/sample/*.json` 为合成催收场景概念验证资产，全部显式 `data_marker: synthetic`：
话术 6 条（含 1 条 draft 反样本）、话术簇 4、受控模板 3、语音 5、
可复用节点 4（投诉/非本人/还款提醒/营销通知）、外呼流程 2
（催收与营销共享投诉/非本人节点，演示跨流程复用）。

## 6. 安全边界

- 页面、日志、导出物与错误信息不含凭据、宿主绝对路径、真实客户身份；
- 成功输出只含结构化选择依据与版本追溯，不含模型隐藏推理；
- 拒绝记录携带原因码；Builder 不自行批准任何资产。

## 7. 与其他模块的关系

- 被 FEAT-002（态势决策选择话术 ID）、FEAT-003（特殊事件处置话术）、
  FEAT-004（降级话术）通过门禁消费；
- FEAT-005 工作台展示版本与门禁结果；FEAT-006 基于不可变 Manifest 回放评测；
- 仅依赖 `finance_builder_base` 的领域无关能力；零 LLM、零网络。
