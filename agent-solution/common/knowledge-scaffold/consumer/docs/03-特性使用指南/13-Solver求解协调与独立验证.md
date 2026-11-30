# 特性 13：Solver 求解协调与独立验证

## 特性概述

Solver 协调层把知识包中的求解 Operation 发布为动态 ToolCard，通过持久化作业、候选集、事实快照、Connector 和独立 Verifier 完成长周期优化任务。模型负责选择和解释，求解后端负责计算，Verifier 决定哪些结果可以成为权威结论。

## 核心能力

- 根据知识包 Operation 和 Solver binding 构建动态 ToolCard。
- 输入 Binder 依据 ToolCard required schema 检查缺失和歧义，可进入 `awaiting_input`。
- 将候选集规范化为内容寻址制品，避免重试时输入漂移。
- 由知识包业务评估器计算业务事实，并冻结为 Fact Snapshot。
- 编译与后端无关的 `ProblemIR`，隔离业务语义、数据库和求解实现。
- Logical Job 持久化运行，支持提交、订阅、轮询、取消和恢复。
- 支持本地进程和 HTTP Connector。
- Verifier 独立复算可行性、目标值、证明等级和结果身份。
- 仅将验证并持久化成功的 `verified_claims` 投影为权威结果。

## 当前实现范围

仓库包含 OR-Tools Solver 服务和 `binary_ordered_route.v1` 问题族示例/实现，覆盖候选选择、有序二元路径求解、结果序列化、存储和验证。契约目录还提供 OpenAPI、JSON Schema、样例和 TCK 一致性测试。

## 工作流程

```text
Agent 调用 Solver ToolCard
  → 绑定/补齐输入
  → 生成候选制品和事实快照
  → 编译 ProblemIR
  → Connector 提交持久化 Job
  → Solver 返回候选结果
  → 独立 Verifier 复核
  → 持久化 Evidence
  → 投影权威结果
```

## 前置条件

- 知识包包含合法 Solver Operation、ToolCard schema 和 binding。
- 对应问题族已注册并有 Connector/Verifier。
- 业务数据源能生成所需候选与事实快照。
- Solver 服务可用，认证、超时和幂等配置正确。

## 边界与注意事项

- 客户端不直接选择脚本、endpoint 或 Solver binding，而是调用知识包发布的 ToolCard。
- Solver Backend 不应访问业务数据库或持有业务凭据，只消费 ProblemIR/快照。
- 重试和回放必须复用同一候选集及事实快照，不能重新读取实时数据后声称结果等价。
- 新问题族需要同时提供 schema、编译、Connector 能力声明、Verifier 和契约测试。

## 主要代码依据

- `consumer/backend/solver_coordination/`
- `consumer/backend/agent/tools/solver.py`
- `consumer/backend/integration/solver_coordination_runtime.py`
- `consumer/backend/integration/solver_fact_providers.py`
- `contracts/solver/`
- `contracts/solver-coordination/`
- `solvers/ortools/`

