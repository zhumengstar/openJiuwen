# P0-1 确定性编排层——图纸 Schema 设计稿 v0.1

> 认领：1030 §二.5（"引擎建 solution 仓，我们自己控进度——归属已定"）
> 评审对象：本稿 §2 图纸 schema + §3 调度语义 + §6 判据场景
> 说明：⑤ 压缩标识符审计已由 core 侧认领，本稿不含。
> 落仓纪律：分点分仓标注（§5），默认 solution，core 零改动。

---

## 1. 两个前置裁决（4-lens + frame-bench 碰撞）

### 裁决 1：图纸是数据（YAML）还是代码 API？

- **frame-bench 事实**：langgraph 是代码优先（`add_node`/`add_edge` 编译执行）——代码 API 的生产先例成立；
- **roadmap 反向约束**：1030 §二.8 团队模板库要求"9 套预置模板**打包好成员名单+依赖图+任务指令，用户选模板即用**"——模板必须是**可资产化的数据**，代码 API 做不成"选即用"的资产；
- **claw-code PARITY 启示**：数据形态可 golden 化、可 diff、可版本——parity 判据要的就是这个。
- **裁决**：**YAML 数据 schema + Java 加载校验器**。模板=资产，引擎=消费者，langgraph 形态语义（节点/边/条件）作为字段语义参照。

### 裁决 2：复用边界——什么新建、什么复用、什么不做

| 复用（react-rails 现成，禁止重造） | 新建（本模块） | 不做（诚实边界） |
|---|---|---|
| `SubAgentExecutor`（成员执行接口，原样） | 蓝图模型（record 族） | 不冒充 fork MVP 已是编排——fork 是**模型决定**何时分叉，图纸是**人事先定死**，两者并存（1030 原文"与现有的自由协作模式并存，场景自己选"） |
| `ForkOrchestrator.forking()`（执行留痕包装，原样） | 加载器 + fail-fast 校验（环/未知成员/形状） | 不做收敛评估（ConvergenceEvaluator 是独立组件，交叉验证审计员 v0.2 接） |
| `TraceForest`/`BranchedTrace`（审计面，原样） | 确定性调度器（拓扑派发/并行组/跳过策略） | 不做预算治理（BudgetRail/TokenGovernorRail 后续挂，与 fork 同路） |

## 2. 图纸 Schema v0.1（YAML）

```yaml
blueprint:
  id: research-pipeline          # 唯一 id（模板库资产名）
  type: pipeline                 # pipeline | dag | parallel | single（cross_validation 预留 v0.2）
  input: user                    # v0.1 固定 user（原始用户输入为根）
  members:                       # 成员声明——执行体由宿主按 id 绑定 SubAgentExecutor
    - id: searcher
      instruction: "检索并给出证据清单"   # 任务指令（进成员的 subGoal）
    - id: writer
      instruction: "基于上游产物写报告"
  steps:                         # 形状随 type 变化（校验器按 type 检形状）
    - id: s1                     # pipeline：有序列表，上游产物自动串联
      member: searcher
    - id: s2
      member: writer
      skip_if: DEPS_INCONCLUSIVE  # v0.1 跳过策略枚举（见 §3.4），不发明谓词语言
  output: last                   # v0.1：末步产物为蓝图产物
```

`dag` 型的 steps 带 `depends_on: [s1]`；`parallel` 型 members 全员同层；`single` 型恰好一个成员。

**字段语义**（对齐 langgraph 概念但不照抄 API）：
- `member` ≈ node；`depends_on` ≈ edge；`skip_if` ≈ conditional edge 的受限声明式子集；
- **刻意不做**自由谓词语言（simplicity lens）：v0.1 跳过只有 `NEVER`/`DEPS_INCONCLUSIVE` 两档，等真实场景出现再扩——谓词语言是 Peregrine 陷阱（一旦写出去就是永久兼容面）。

## 3. 调度语义（确定性 + 留痕）

1. **成员绑定**：宿主提供 `memberId → SubAgentExecutor` 映射；蓝图只持声明，不持执行体——模板可资产化、执行可注入（成员即 core 团队 Agent 的包装，1030："成员就是 core 现成的团队 Agent"）。
2. **派发**：pipeline 按序；dag 拓扑分层、层内并行（`ExecutorService` 固定池）；parallel 全员一层；single 直跑。
3. **传递**：每步收 `userInput + 上游产物投影`（pipeline：上一步结果；dag：声明的 `depends_on` 各步结果拼接）。
4. **跳过**：`DEPS_INCONCLUSIVE` = 声明的全部上游结果为空白/缺席时本步不执行、留痕 SKIPPED、其下游视其为缺席。
5. **留痕（复用 ForkOrchestrator）**：每步执行经 `forking(parentBranchId, phaseIndex, delegate)` 包装——分支自动入 TraceForest，步态可审计（谁先谁后/是否并行/是否跳过，事后可查）。
6. **并行留痕的确定性**：并行组内**执行可并发、登记按声明序**（TraceForest 的分支登记序 = members 声明序），保证 parity golden 可重放。

## 4. 与 P0-2 的接缝（v0.2 预留）

`type: cross_validation` 扩展位：`perspectives: [risk, efficiency, feasibility]` + `review: true/false` + `auditor: {instruction}`——即第五图纸。语义复用本引擎的并行组与留痕；审计员是收尾成员（确定性判定走工具不 LLM-as-judge，edpa 铁律）。

## 5. 落仓标注（分点分仓）

| 点 | 落仓 | 理由 |
|---|---|---|
| 蓝图模型/加载器/调度器 | **solution**：新模块 `common/agent-core-ext-java/agent-core-ext-orchestration`（react-rails 兄弟模块，依赖 react-rails 复用 TraceForest/ForkOrchestrator/SubAgentExecutor） | DA 定制编排域模型；1030 明写"引擎建 solution 仓" |
| TraceForest/ForkOrchestrator/SubAgentExecutor | solution（现状保持，react-rails） | 已存在，纯消费 |
| 成员执行体（core 团队 Agent 包装） | solution（deepanalyze-java 装配侧） | 宿主义务 |
| core | **零改动** | — |
| 升 core 通道 | 出现第二个非 DA 消费方（如 knowledge-scaffold）时提案 | 落仓规则 |

## 6. 判据（parity 场景先行——本模块的第一批 commit）

| # | 场景 | 断言 |
|---|---|---|
| 1 | pipeline 三成员 | 执行序 = 声明序；产物逐级传递；trace 三分支线性 |
| 2 | dag 菱形（A→B,C→D） | B/C 同层；D 在 B、C 之后；trace 层级正确 |
| 3 | parallel 全员 | 全员执行；登记序 = 声明序 |
| 4 | single | 直跑 |
| 5 | skip_if | 上游 inconclusive → 本步不执行 + SKIPPED 留痕 + 下游缺席传播 |
| 6-10 | 校验器五错 | dag 有环 / 引用未声明成员 / pipeline 乱序 id / parallel 空 members / type 未知——全部 fail-fast |

## 7. 实施切分

1. 本周：模块落地 + schema/加载器 + 校验测试（场景 6-10）
2. 下一步：调度器 + 场景 1-5（伪成员注入，无模型依赖——判据确定性）
3. 之后：deepanalyze-java 装配侧接成员绑定 + 首个真场景（research-pipeline 模板）；P0-2 第五图纸

---

## 附记 v0.2（2026-10-01 实施后更新——评审版）

实施期间的三项裁决更新与实况：

1. **交叉验证 = 编译为 DAG 的图纸宏**（§4 预留位的最终形态）：装载器把
   perspectives/review/auditor 编译成 DAG（视角层并行 → 互审层 r_<id> 只依赖
   其他视角 → audit 汇点），调度器零专用分支。编译产物 type()==DAG。
2. **留痕登记方式修正**：v0.1 设计说经 ForkOrchestrator.forking() 包装；实施
   改为调度器直接向 TraceForest 登记（forking 在 worker 线程事后登记，并行层
   登记序不确定）——层 join 后按声明序登记，parity golden 可重放。
3. **成员结果信封提取**：ReActAgent.invoke 返回 {output, result_type} 信封，
   ReActAgentMember 取 output 字段（整信封字符串化会把结构噪音混进产物——
   互审轮真机 e2e 逼显的真 bug）。

装配实况（认领 §二.7 三件套全量）：workflow_run（含 template 名字解析 +
shipped research-pipeline）/ delegate_task（异步任务板）/ task_output（轮询），
门控 deepanalyze.workflow.enabled 默认关；工具契约启动校验 Bean；
kb_search/expand 契约 stub 挂载面（门控 deepanalyze.stub-tools.enabled 默认关）。

真机 e2e 账本（2026-10-01 定稿）：orchestration 模块 4 例（pipeline 传递/parallel
登记/交叉验证聚合/互审轮）+ deepanalyze 模块 3 例（宿主后端 pipeline、委托轮询、
**宿主会话内全链**：宿主真模型调 workflow_run→模板→三真成员）+ 装配面 2 例
（真模型真实调用注册 stub / 不调不动）+ 模板库 1 例（DAG 形态模板真机，
双标记汇聚）——共 10 例全绿；真 PG e2e 4 例已备 env 门控待启动。
