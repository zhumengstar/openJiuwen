---
title: 接入本地 Agent 框架
description: 将异构框架接入 AgentHandler，并保持领域、协议和生命周期边界。
audience: both
status: verified
snippets: ../snippets/handler_fixture.py、../snippets/framework_adapter_contract.py
---

# 接入本地 Agent 框架

本页讲异构框架接入的实施步骤、排错与验收。`AgentHandler` 的当前签名、取消语义和实现义务统一维护在 [AgentHandler SPI 二开指导](../spi/agent-handler.md)，本页不作为第二份接口事实源。

## 适用场景 / 不适用场景

**适用**：已有 `openjiuwen` agent-core Agent、AgentScope Agent 或其他企业自研本地 Agent 执行引擎，需要同时暴露 A2A/REST、统一取消、Task 状态和生命周期时，实现 runtime adapter。

**不适用**：

- 只是调用模型一次并返回字符串 —— 不要为它伪造完整框架适配器；实现最小 Handler 并明确声明不支持流式、工具与恢复。
- 用的就是 agent-core 的 ReAct / Workflow / DeepAgent —— 不必自己写适配器，runtime 已提供通用适配器 `AgentCoreHandler`，见 [ReAct 指南](react-agent.md)。
- Agent 在另一个进程或主机 —— 用 [Versatile 对接](versatile-agent.md)。

## 最小装配契约

```text
ServeRequest
  -> FrameworkHandler：输入、会话、生命周期和取消适配
  -> translator：框架原生事件转 QueryChunk
  -> AgentHandler 当前版本契约
  -> A2A 或 REST 组合根
```

[`handler_fixture.py`](../snippets/handler_fixture.py) **仅作为测试 fixture**，不进入生产 Handler；[`framework_adapter_contract.py`](../snippets/framework_adapter_contract.py) 应**新增**为 `service/framework/translator.py` 的起点并按目标框架补全。先用前者确认 SPI 方法和领域对象，再完成真实 engine 与 translator，不能把两个片段直接当作已完成的框架适配器。

## 能力点逐个展开

### 输入归一

从 `ServeRequest` 读取 message、conversation、resume 和上下文；不要把整个 request 作为框架私有对象传递，避免 adapter 对象被序列化进 TaskStore。

### 输出归一

定义 native event → `QueryChunk` 的映射表：文本、thought、tool start/result、final answer、interrupt、error。未知事件必须记录并有明确的丢弃或失败策略。

### 工具和中断

工具调用要保留 call id、参数、结果和错误；框架的交互对象转换为 `QueryChunk.of_interrupt`，恢复时从 `ServeRequest.for_resume` 重新进入 adapter。

### 取消和异常

客户端停止消费时，adapter 必须停止上游迭代并释放 session、HTTP、线程或进程资源。不要捕获所有异常后产出空终答；错误类型和原始原因要进入可脱敏的 error data。

### 生命周期

`start` 只做依赖初始化和 readiness 所需检查，`stop` 负责关闭连接和等待在途执行。不要依赖框架对象自己的 global singleton 替代 runtime 生命周期。

### 两类框架的接入差异

| 框架 | 接入方式 | 验收重点 |
|---|---|---|
| agent-core（openjiuwen） | 不必自写：用通用适配器 `AgentCoreHandler(agent_id, Runner)`，它按运行资源登记形态择取执行入口，不区分推理型、深度型、工作流型 | 原生流的 chunk 投影、工具中断与续接、工作流分派 |
| AgentScope 等异构框架 | 自写适配器实现 `AgentHandler` 的五个执行/生命周期方法，以及健康、标识和优先级成员 | 事件形态映射、同步与异步桥接、会话映射 |

框架依赖版本、可选能力与跳过条件必须进入真实 adapter 的验证证据，不能用同一份替身证明两个框架都通过。

## 配置项参考

| 项目 | 责任 |
|---|---|
| model/client | 宿主提供模型或框架 client |
| timeout | adapter 分别控制连接、读取、总执行超时 |
| session | 由 runtime context 映射到框架 session |
| tools | adapter 注册或委派到 runtime tool boundary |
| cancel | 由消费停止和 interrupt notification 传播 |

## 坑位与排错

- 只有 `query` 没有流：先实现真实 `stream_query`，不要在入口用线程阻塞伪造 SSE。
- 终答缺失：检查 translator 是否把 final event 转为 `of_final_answer`。
- 终态卡住：检查 async generator 是否正常结束。
- 中断无法恢复：检查 interaction/recovery point 是否持久化。
- 框架异常泄漏：检查 `format_error` 和 adapter 的异常边界。

落盘动作以“最小装配契约”中的说明为准；不要把确定性 fixture 复制成生产实现。

## 端到端校验

执行最小单轮、流式、多轮、工具、取消、中断/恢复和关闭测试；再通过 A2A 或 REST socket 验证 wire。AgentCore/AgentScope 的真实接线状态分别看 validation 报告，不以本页示例替代。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.ports.handler.AgentHandler`
- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`
- `agent_runtime.adapters.outbound.framework.agentscope`
- `agent_runtime.application.serve.ServeOrchestrator`

## See also

- [AgentHandler SPI 二开指导](../spi/agent-handler.md)
- [接入异构 Agent 框架 Quick Start](../quick-start/integrate-framework.md)
- [ReAct Agent 指南](react-agent.md)
- [Versatile 对接](versatile-agent.md)
- [取消、中断与续接](interrupt-and-resume.md)
- [Runtime 公开接口](../api/agent-runtime-python.md)
