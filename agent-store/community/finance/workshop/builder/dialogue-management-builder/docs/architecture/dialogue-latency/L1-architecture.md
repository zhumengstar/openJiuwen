# Dialogue Latency L1 架构（FEAT-004：分层低时延决策与安全降级）

## 1. 模块功能

dialogue-latency 把决策组织为三条时延特征不同的通道并施加预算纪律：安全快速
（FEAT-003 中断，零大模型，恒不超时）、常规理解（FEAT-002 规则引擎）、复杂
理解（大模型模拟位）。每轮产出六阶段确定性时延瀑布，复杂通道超预算时**只
降级到 approved 澄清话术**并记录原因；运行级统计 P50/P95 与超时/降级率。

概念机的阶段时延为**确定性模拟值**（无真实 ASR/TTS）；真实大模型接入时仅替换
复杂理解阶段的实现，预算/降级/统计接口不变。

## 2. 输入输出

| 方向 | 内容 |
|---|---|
| 输入 | 用户话语；全局事件求值（FEAT-003）；态势（FEAT-002）；运行绑定与存储；latency_config.json（通道预算与阶段模拟值） |
| 输出 | LatencyDecisionRecord（通道/六阶段瀑布/预算超时标记/降级标记与原因 + 原决策字段）；运行级 LatencyMetrics（P50/P95/超时率/降级率） |

## 3. 组件设计

| 组件 | 文件 | 职责 |
|---|---|---|
| LatencyConfig | `latency.py` | 版本化配置：三通道 budget_ms 与阶段模拟值（六阶段：断句/识别/复杂理解/态势/策略/话术选择/播放准备） |
| route_channel | `latency.py` | 纯函数路由：事件命中→safe；单一强意图→regular；弱/模糊/多候选→complex |
| simulate_latency | `latency.py` | 按配置构造瀑布；total=阶段和；budget 比较 → exceeded |
| percentile/summarize | `latency.py` | 线性插值分位数；运行级 P50/P95/超时率/降级率 |
| LatencyDecisionRecord + decide_with_latency | `latency_decision.py` | 包装器：safe→FEAT-003 中断照旧；regular→FEAT-002 decide()；complex 超预算→受控降级（approved 澄清话术 + budget_exceeded + 门禁放行） |

```mermaid
flowchart LR
    U["用户话语"] --> IE["FEAT-003 事件求值"]
    IE -->|"命中"| SAFE["safe 通道：中断处置（恒不降级）"]
    IE -->|"未命中"| SIT["FEAT-002 态势裁决"]
    SIT -->|"强意图"| REG["regular 通道：原样决策"]
    SIT -->|"弱/模糊/无命中"| CPLX["complex 通道"]
    CPLX -->|"预算内"| DEC["按 FEAT-002 语义产出"]
    CPLX -->|"超预算"| DEG["受控降级：approved 澄清话术 + budget_exceeded"]
    SAFE --> GATE["FEAT-001 门禁"]
    DEC --> GATE
    DEG --> GATE
```

## 4. 关键语义（owner 已确认）

- **通道路由纯函数**：事件命中→safe；单一强意图→regular；弱/模糊/多候选→
  complex——与预算无关，预算只影响 complex 是否降级；
- **超预算受控降级**：`degraded=true`、`degrade_reason=budget_exceeded`，降级
  话术来自 approved 澄清簇并经门禁放行——不长时间沉默、不自由生成；
- **预算与模拟时延可配置**：版本化 latency_config.json，修改即改变降级行为；
- **旁路一致**：无降级轮次决策语义与 FEAT-002/003 完全一致（VER-407）。

## 5. 数据样例

`data/sample/latency_config.json`：safe（无预算，两阶段）；regular（预算
1500ms，六阶段合计 900ms——恒在预算内）；complex（预算 800ms，七阶段合计
1900ms，其中 `complex_understanding` 模拟位 1000ms——默认演示降级路径）。

## 6. 安全边界

- 降级话术只来自 approved 澄清簇并经门禁放行，零自由文本；
- 瀑布/统计/审计字段不含凭据、宿主绝对路径、真实客户身份；
- 模拟时延明确标注为模拟位，不宣称真实线路时延。

## 7. 与其他模块的关系

- 叠加于 FEAT-002（常规决策）与 FEAT-003（中断）之上，模块零修改；
- FEAT-005 工作台展示逐轮瀑布与运行指标；FEAT-006 评测高时延路径与降级率。
