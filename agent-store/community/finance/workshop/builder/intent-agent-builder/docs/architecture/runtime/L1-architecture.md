# IntentAgent Builder Runtime L1（场景差异）

IntentAgent Builder 遵从跨 Builder 的 [公共 Runtime L1](../../../../base/docs/architecture/runtime/L1-architecture.md)、
[Builder Agent 行为契约](../../../../base/docs/architecture/contracts/agent-behavior.md)和
[Builder Session 契约](../../../../base/docs/architecture/contracts/builder-session.md)。本文只记录 Intent 场景差异。

## 1. Agent 组成

WebUI 的唯一业务入口是 Intent Agent Orchestrator。Orchestrator 编排四个专业 Agent：Intent Ingestion、
Data Factory、Intent Agent Developer 和 Evaluation。五个 Agent 在 `0.1.1` 采用单机多进程和静态服务地址，
各自复用 Python openJiuwen Runtime，并维护隔离的持久化 Session。

Agent 数量和名称是 IntentAgent Builder 的场景设计，不是公共 Base 对其它 Builder 的要求。

## 2. 工作区目录

IntentAgent Builder 在公共 Workspace Context 下约定：

```text
{workspace_root}/{builder_session_id}/
├─ requirements/   # Intent Ingestion
├─ testsets/       # Data Factory
├─ agents/         # Intent Agent Developer
├─ evaluations/    # Evaluation 运行结果
└─ reports/        # 用户可读评测报告
```

WebUI 后端负责工作区文件浏览和用户明确发起的文件操作；Agent 只通过可信 Workspace Context 和相对路径访问。

## 3. 待测 Intent Agent

Developer 产物提供健康检查、规定的网络调用入口以及基础/可选诊断信息。Orchestrator 请求范围受限的运行控制
按一个 Evaluation Run 拉起一个实例，再把稳定入口转交 Evaluation；Evaluation 不自行管理进程。

Manifest/hash 用于记录实际运行身份和用户修改漂移，不作为准入门槛。`agents/` 授权路径仍是硬边界；一个
实例可供同一 Run 的多个测试集复用，但不得跨 Run 复用。

完整启动、健康检查、停止和最小异常清理进入 Runtime FEAT-003 的 L2 与实现，本 Feature 只复用公共 Base
路径安全和契约模型。

## 4. 部署差异

部署配置使用 YAML，声明五个常驻 Agent 的监听地址、四个专业 Agent 的静态服务地址、持久化状态根和共享
工作区根。待测 Intent Agent 使用临时端口或配置端口段，不进入常驻 Agent 静态地址表。

本期不建设动态注册发现、中央 Agent Manager、多机 Workspace Service 或远程文件数据面。

## 5. 关联设计

- [IntentAgent Builder L0](../L0-architecture.md)
- [Evaluation Agent L1](../evaluation-agent/L1-architecture.md)
- [WebUI L1](../webui/L1-architecture.md)
- [Finance Builder Base L2](../../../../base/docs/architecture/L2-architecture.md)
