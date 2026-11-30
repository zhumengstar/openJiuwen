---
title: Rail：模型与工具调用的钩子链
description: 用 AgentRail 在推理循环的关键位置插入回调——护栏、强制收尾、异常接管；以及 runtime 提供的客户端工具轨与远端委派轨
audience: ai-coding
status: verified
---

# Rail：模型与工具调用的钩子链

## 适用场景 / 不适用场景

**适用**：需要在 Agent 每一轮的固定位置插入横切逻辑——调用前改写输入、调用后校验输出、异常时接管、达成条件时强制收尾。

**不适用**：

- 只是给 Agent 增加一项能力 —— 那是 [Tool](tools.md)。
- 步骤与分支在设计期已确定 —— 用 [Workflow](workflow-agent.md) 的分支组件表达，比在 Rail 里写状态机清楚。
- 需要跨请求持久化 —— Rail 是请求内的钩子链，跨请求状态属于会话与状态层。

## 最小装配契约

`AgentRail` 是钩子集合，实现需要的钩子并注册到 Agent：

```python
from openjiuwen.core.single_agent.rail import (
    AgentCallbackContext, AgentRail, ModelCallInputs,
)

class FinalAnswerGuardRail(AgentRail):
    priority = 10

    async def after_model_call(self, ctx: AgentCallbackContext) -> None:
        if isinstance(ctx.inputs, ModelCallInputs) and ctx.inputs.response is None:
            raise RuntimeError("model response is missing")

async def install(agent) -> None:
    await agent.register_rail(FinalAnswerGuardRail())
```

可用钩子：`before_invoke` / `after_invoke`、`before_model_call` / `after_model_call`、`before_tool_call` / `after_tool_call`、`before_task_iteration` / `after_task_iteration`、`on_model_exception` / `on_tool_exception`，以及 `init` / `uninit` 两个生命周期钩子。

Core Rail 提供 `on_user_message` 和 `before_steering_drain`，分别用于已消费用户消息的改写与
待处理 steering 消息的批量控制。钩子声明不代表每种 Agent、每条调用路径都会触发：任务迭代钩子需要任务循环，
消息/steering 钩子需要相应输入处理路径。`init` / `uninit` 是同步生命周期方法，执行钩子为异步方法。

## 能力点逐个展开

### 钩子链的位置语义

- **invoke 级**：整次调用的进出口，适合做请求级的审计与上下文准备。
- **model_call 级**：每次模型调用前后，适合改写提示、校验结构化输出。
- **tool_call 级**：每次工具调用前后，适合做审批、参数脱敏、结果裁剪。
- **task_iteration 级**：任务循环的每一轮，DeepAgent 的完成判定就在这一层（`TaskCompletionRail`）。

### 强制收尾

`ForceFinishRequest` 是 rail 请求终止循环的表达方式，用于「答案已经足够好」或「越界必须停」两类判断。它由 rail 提出、由框架执行，不是 rail 自己 return 一个终答。

### 异常接管

`on_model_exception` 与 `on_tool_exception` 让 rail 能把一次失败转成可继续的状态（重试、降级、给模型一条错误说明），而不是让整次调用失败。接管不等于吞掉：无法恢复时要让异常继续传播。

### runtime 提供的两条轨

runtime 侧已经实现了两条与协议强相关的轨，装配方直接用，不要重写：

- **客户端工具轨**（`agent_runtime.adapters.outbound.agentcore.client_tool_rail`）：把「工具执行体在客户端」这件事表达成挂起与续接，并区分「本轮不是续接」与「续接对不上本次调用」。
- **远端委派占位体**（`agent_runtime.adapters.outbound.remote.delegation_rail`）：只产出委派、不直接调远端，让远端调用统一走 Task 流程。

### 工具审批与结构化追问

通用钩子基类位于 `openjiuwen.core.single_agent.rail`，内建交互 Rail 则从 `openjiuwen.harness.rails` 导出：

- `ConfirmInterruptRail(tool_names=[...])`：在指定工具执行前请求确认。
- `AskUserRail()`：配合内建 `ask_user` 工具收集结构化回答。
- `BaseInterruptRail`：需要自定义批准、拒绝或中断判定时继承。

这些 Rail 面向 harness/DeepAgent 的工具调用链，使用 `create_deep_agent(..., rails=[...])` 装配。固定 DAG 中的人机节点使用 `QuestionerComponent`，见 [Workflow 编排](workflow-agent.md)。普通 ReAct 需要自定义交互时可以实现 `AgentRail.before_tool_call`，但必须同时设计续接状态，不能只抛异常模拟中断。

## 配置项参考

自定义 Rail 是代码装配对象；Runtime 的内置工具护栏另有 `guardrail` 配置段。相关运行配置：

- **`openjiuwen.service.lifecycle.shutdown_timeout_s`**：停机排水上限。挂起中的会话在窗口内不被强杀。
- **DeepAgent 的 `max_rounds` / `timeout_seconds`**（`TaskCompletionRail` 构造参数）：任务循环的兜底上限。

## 使用 Runtime 工具护栏

单实例 `create_a2a_app` / `create_rest_app` 可消费 `RuntimeConfig.guardrail`，
为支持护栏注入的 Core Handler 安装权限判定与确认流程。多实例托管入口当前拒绝启用该能力。

```yaml
openjiuwen:
  service:
    guardrail:
      enabled: true
      defaults: deny
      tools:
        read_document: allow
        publish_document: ask
```

上例中的两个工具名由应用实际定义。`allow` 直接放行，`deny` 拒绝，`ask` 暂停等待确认。
`allowed_tools` 是另一层白名单；`rules` 配置命令级规则；`file_guard` 配置文件规则，非空时必须设置
`workspace_root`，并使用确实包含文件护栏模块的 Core 版本。配置键写错或处理器不支持注入时应在装配期发现。

等待确认时保留原 Task、会话与中断定位信息，在续接消息的数据片段中携带 `guardrail_confirm`，
按原确认请求提交 `allow`、`reject` 或 `cancel`。不能仅发送动作文本，也不能把确认 JSON 当作普通文本；
Runtime 会先检查目标是否属于该 Task 的待决权限确认，再将结果交给护栏处理。
不要把重复回复当成一次新工具调用。故障判定应保持拒绝语义；审计写入失败则隔离处理，二者的失败策略不同。
审计实现通过工厂 `guardrail_audit_sink` 参数或已安装扩展注入，见 [基础设施 SPI](../spi/infrastructure.md)。

使用工具护栏时，Core 依赖须满足 [Runtime 的兼容范围](../compatibility.md)。

## 坑位与排错

**注意：Core Rail 的优先级数值越大越先执行。** 框架通过 `callback_priority(event)` 选择每种事件的优先级，默认返回 `priority`；同优先级保留添加顺序。它与 Runtime 扩展发现的「小数值优先」不是同一规则。多条 Rail 都改写输入时，需要验证实际调用顺序。

**注意：钩子里不要做阻塞 IO。** 钩子在推理循环的关键路径上，同步阻塞会拖住整条流。

**注意：DeepAgent 工厂会补齐启用的默认 Rail。** 工厂检测调用者提供的类型及其子类，已提供对应 Rail 时不再补同类默认项；用户自己重复传入的对象不因此自动去重。Rail 会先排入队列，在首次异步执行时注册。不要把整个 `rails` 参数理解为无条件追加或完全替换。

**排错：强制收尾不生效** —— 检查是不是在 rail 里直接 return 了结果而没有发出 `ForceFinishRequest`。

## 端到端校验

Rail 的行为要在不出网的前提下可测：构造 Agent、注册 rail、直接驱动钩子，断言它对输入输出的改写与异常路径。DeepAgent 的完成判定轨已由 `examples/deepagent/tests/test_assembly.py` 的构造门禁覆盖装配面。

真实推理循环中的 rail 行为需要模型可达，按 [ReAct 指南](react-agent.md)的端到端校验执行，观察工具调用前后的钩子日志。

## API 锚点（包内符号，按依赖可查）

- `openjiuwen.core.single_agent.rail.AgentRail`（钩子面见上文）
- `openjiuwen.core.single_agent.rail.ForceFinishRequest`
- `openjiuwen.core.single_agent.base.BaseAgent.register_rail` / `unregister_rail`
- `openjiuwen.harness.rails.TaskCompletionRail` / `TaskPlanningRail` / `HeartbeatRail`
- `openjiuwen.harness.rails.AskUserRail` / `BaseInterruptRail` / `ConfirmInterruptRail`
- `agent_runtime.adapters.outbound.agentcore.client_tool_rail`
- `agent_runtime.adapters.outbound.remote.delegation_rail`

版本口径见[兼容性基线](../compatibility.md)。

## See also

- [Tool 定义与跨类型注册](tools.md)
- [DeepAgent 指南](deepagent.md)
- [取消、中断与续接](interrupt-and-resume.md)
- [agent-core 与 runtime 协作架构](../architecture/01-agent-core-python技术架构.md)
