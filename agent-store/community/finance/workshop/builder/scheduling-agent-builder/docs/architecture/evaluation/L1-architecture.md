# Scheduling Agent Evaluation L1 架构

## 1. 模块功能

Evaluation 是 Scheduling Agent Builder 的评测模块。它对候选 Scheduling Agent 执行确定性评测：
按预设场景（种子日历 + 用户操作 + 期望终态）驱动对话，收集操作轨迹与日历终态，
用确定性断言器判定，输出结构化报告。

## 2. 输入输出

### 输入

| 输入 | 来源 | 说明 |
|---|---|---|
| 评测样本集 | 评测维护者 | JSON 格式的 `SchedulingEvaluationSample` 列表 |
| 候选 Agent 客户端 | 评测调用方 | 实现 `CandidateAgentClient` 协议（脚本化桩或真实 Agent 适配器） |
| schedule-it 端点 | 部署方 | 日历后端（用于 reset/seed/查询终态） |
| 认证服务端点 | 部署方 | mock auth（用于获取用户 token） |

### 输出

| 输出 | 说明 |
|---|---|
| `evaluations/{run_id}/result.jsonl` | 逐样本结果（sample_id、category、assertion_results、operation_trace） |
| `reports/{run_id}/summary.json` | Run 级汇总（样本数、分类统计、断言通过率） |

## 3. 组件设计

```mermaid
flowchart TB
    SAMPLES[Sample JSON] --> ENGINE[Execution Engine]
    AUTH[mock auth] -->|tokens| ENGINE
    ENGINE -->|reset + clock + seed| SIT[schedule-it-system]
    ENGINE -->|drive turns| CAND[Candidate Agent]
    ENGINE -->|request trace| SIT
    ENGINE -->|collect per participant| SIT
    GW[collaboration gateway] -->|rooms delta| ENGINE
    ENGINE --> ASSERT[Assertion Engine]
    ASSERT --> REPORT[Report Writer]
    REPORT --> OUT1[result.jsonl]
    REPORT --> OUT2[summary.json]
```

| 组件 | 文件 | 职责 |
|---|---|---|
| Sample Model | `models.py` | Pydantic 模型：Scenario/Turn/Expected/ScheduleAssertion |
| Execution Engine | `engine.py` | 单样本流水线：reset → clock → seed → drive → collect |
| User Simulator | `user_simulator.py` | 脚本驱动用户对话；反问检查点确定性验证（关键词+疑问语境，非 LLM） |
| Assertion Engine | `assertions.py` | 确定性断言：终态字段/操作序列（有序子序列）/协作/无幻觉 |
| Report Writer | `report.py` | result.jsonl + summary.json |

## 4. 时钟注入

`SCHEDULING_FROZEN_CLOCK` 环境变量（ISO 8601）使 schedule-it 与 scheduling-agent-solution
返回固定时间（无时区后缀按 UTC 解释）：

- 未设置或为空 → 真实时钟，既有行为完全不变；
- **格式非法 → 显式配置错误，不静默回退**：schedule-it 在 `__main__` 启动时校验并退出，
  两处运行时调用点（`repository.utc_now` / `gateway_collaboration._utc_now`）同样抛出
  `ValueError`，防止环境变量拼写错误导致评测静默解冻、结果不可复现；
- **按样本冻结**：引擎在样本开始时调用 schedule-it `POST /__test/clock` 设置
  进程内冻结值（优先于环境变量），样本结束或下一次 `__test/reset` 自动清除，样本间不泄漏；
  非法值返回 400，引擎 fail loudly。

## 5. 评测端点鉴权（test mode + evaluator 凭据）

schedule-it 的 `__test/reset|request_logs|clock` 与 gateway 的 `__test/rooms` 都会
读改**跨主体全局状态**（全量清库、全局轨迹、进程时钟、全量房间），业务用户 token
不足以解锁：

- **test-mode 门禁**：服务仅当显式设置 `SCHEDULE_IT_TEST_MODE=1` /
  `COLLABORATION_GATEWAY_TEST_MODE=1` 时才暴露这些路由；未设置时一律 404，
  与不存在的路由不可区分；
- **evaluator 专用凭据**：路由只接受 `SCHEDULE_IT_EVALUATOR_TOKEN` /
  `COLLABORATION_GATEWAY_EVALUATOR_TOKEN` 指定的共享密钥（`secrets.compare_digest`
  比较；业务 token / 无凭据 → 403）。该密钥由运维经环境变量注入，auth 服务永不签发，
  因此部署后的业务用户与候选 Agent 都无法读取全局轨迹或冻结进程时钟；
- 引擎侧对应 `SCHEDULING_EVALUATOR_TOKEN`（构造 `EvaluationEngine` 或环境变量），
  缺失时 setup 阶段即以 NOT_EXECUTED 失败并给出配置提示。

## 6. 数据流

1. Engine 以 evaluator 凭据调用 schedule-it `POST /__test/reset`（非 200 立即失败并
   将样本归类 **NOT_EXECUTED**——reset 失败意味着样本从未运行，不是业务错误；同时
   清除请求日志与冻结时钟）
2. Engine 按样本 `scenario.frozen_clock` 设置冻结时钟（若有），再按
   `scenario.seed_schedules` 播种起始日历，快照取 API 回显的 `data.schedule`；
   此阶段（auth 预检/reset/时钟/播种/基线读取）任何失败均归 NOT_EXECUTED
3. User Simulator 按样本 `turns` 逐轮发送消息给候选 Agent；每个反问检查点用确定性
   关键词+疑问语境识别候选是否真的提出预期反问——未反问则检查点 FAIL 且不投喂预设
   答案（missing_topic 反向：候选不应询问主题，应使用默认标题）
4. Engine 读取**真实请求轨迹** `GET /__test/request_logs`（schedule-it 中间件/创建端点
   落库 `schedule_request_logs`：含 query/get、真实顺序、事后撤销的操作），以种子基线
   差分剔除引擎自带的播种请求，`schedule_id` 映射为标题
5. Engine 以每个参与人身份查询终态日历并按 `schedule_id` 合并（schedule-it 按 principal
   过滤，单 token 只能看到部分日历）；时间为解析后的 UTC instant 比较，兼容 `Z` 与
   `+00:00` 写法；`attendee_ids` 语义与 API 一致（不含 convener）；"零变化"断言包含
   `time.start_at/end_at`
6. 协作期望**始终验证、双极性**：Engine 读取 gateway `GET /__test/rooms` 结束快照，
   与会话前基线差分——期望拉房而未拉 FAIL，未期望拉房却拉了同样 FAIL（房间主题写入
   断言详情）；gateway 不可达/拒绝时该断言显式 FAIL（评测栈要求网关在线）
7. Assertion Engine 比对 `expected` 与实际结果（操作序列为**有序子序列**匹配——反序必败）；
   Report Writer 输出结构化报告

## 7. 与其他模块的关系

- **依赖 schedule-it-system**：`/__test/reset`、`/__test/clock`、`/__test/request_logs`
  （test mode + evaluator 凭据门禁，见 §5）、schedules CRUD/查询 API
- **依赖 agent-collaboration-gateway**：`/__test/rooms`（同上门禁，评测只读）
- **依赖 mock auth（scheduling_auth）**：参与人 token 签发（仅业务 API；样本身份必须
  在已登记身份域 E001~E021 内，否则真实栈上无法播种）
- **候选 Agent 通过协议注入**：引擎不感知候选实现（`CandidateAgentClient.send_message`）
- **不依赖 intent-agent-builder**
- **不使用 LLM**（确定性断言与反问检查点均为规则判定，零模型依赖；LLM 评分属 FEAT-002）

## 8. 安全边界

- 评测不修改 intent-agent-builder 代码
- 评测报告不含凭据、完整 Prompt 或绝对路径
- 评测操作仅限当前评测工作区
- `__test` 全局端点双门禁（test mode + evaluator 密钥），业务用户 token 一律 403/404；
  evaluator 密钥只经环境变量注入，不落盘、不入库、不进报告
