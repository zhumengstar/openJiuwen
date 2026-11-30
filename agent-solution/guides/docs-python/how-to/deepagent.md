---
title: DeepAgent 指南
description: DeepAgent 目标导向任务循环的创建与托管——create_deep_agent 工厂、TaskCompletionRail 完成判定、受限工作区与文件工具、与 ReAct 的行为对照
audience: ai-coding
status: verified
examples: ../examples/deepagent/
---

# DeepAgent 指南

## 适用场景 / 不适用场景

**适用**：目标明确但路径不定，需要多轮推进直到交付物就绪；产出落在文件系统上（报告、代码、配置）；需要框架提供受限工作区与文件工具。

**不适用**：

- 单轮问答或少量工具调用即可收敛 —— 用 [ReAct](react-agent.md)，任务循环的额外轮次是纯开销。
- 步骤固定 —— 用 [Workflow](workflow-agent.md)。
- 没有可写工作区的部署环境 —— 任务循环的交付物无处落盘。

## 最小完整示例

完整源码：[`examples/deepagent/`](../examples/deepagent/README.md)。

语义层（`src/deepagent/agent/definition.py`）：

```python
from openjiuwen.core.foundation.llm import Model, ModelClientConfig, ModelRequestConfig
from openjiuwen.core.single_agent.schema.agent_card import AgentCard
from openjiuwen.harness import create_deep_agent
from openjiuwen.harness.rails import TaskCompletionRail

from deepagent.agent.workspace_tools import create_list_artifacts_tool

model = Model(
    model_client_config=ModelClientConfig(
        client_provider=model_provider, api_key=api_key, api_base=api_base,
        verify_ssl=verify_ssl, ssl_cert=ssl_cert),
    model_config=ModelRequestConfig(model=model_name, temperature=0.1, top_p=0.8),
)

completion_rail = TaskCompletionRail(
    task_instruction="持续维护工作区交付物。根据当前请求创建或更新文件；当前请求如下：\n{query}",
    completion_promise="ARTIFACTS_READY",
    required_confirmations=1,
    allow_promise_details=False,
    max_rounds=3,
    timeout_seconds=300.0,
)

agent = create_deep_agent(
    model,
    card=AgentCard(id=AGENT_ID, name=AGENT_ID, description="任务循环 + 受限工作区文件工具"),
    system_prompt=SYSTEM_PROMPT,
    tools=[create_list_artifacts_tool(root)],
    rails=[completion_rail],
    enable_task_loop=True,
    max_iterations=8,
    workspace=str(root),
    restrict_to_work_dir=True,
    language="cn",
)
```

服务层与 ReAct 相同：登记进运行资源，再由 `AgentCoreHandler(agent_id, Runner)` 托管。

## 能力点逐个展开

### 任务循环与完成判定

`enable_task_loop=True` 打开任务循环；`TaskCompletionRail` 决定何时算完成：

- **`task_instruction`**：每轮注入的任务指令，`{query}` 会被当前请求替换。
- **`completion_promise`**：完成信号字面量。模型发出它、且达到 `required_confirmations` 次确认，循环才结束。
- **`max_rounds` / `timeout_seconds`**：兜底上限。两者都到不了完成信号时强制收尾，避免无限循环。

### 工作区与受限文件工具

`workspace=<path>` + `restrict_to_work_dir=True` 让框架内建的读写与目录工具（`openjiuwen.harness.tools` 的 `ReadFileTool`、`EditFileTool`、`ListDirTool`）只能作用于工作区目录内。业务侧不需要重写这组工具，只在框架没覆盖的地方补自己的工具。

**业务工具的越界防护要自己做**：`restrict_to_work_dir` 约束的是框架内建工具，自定义工具里一个 `../` 就能绕出工作区。示范工程的清单工具用解析后比较父目录的方式挡住它，并有对应测试。

### 与 ReAct 的行为对照

| 维度 | ReAct | DeepAgent |
|---|---|---|
| 结束条件 | 模型给出终答，或达到 `max_iterations` | 完成信号被确认，或 `max_rounds` / 超时兜底 |
| 状态载体 | 会话上下文 | 会话上下文 + 工作区文件 |
| 典型轮数 | 1 至数轮 | 多轮，每轮都可能改文件 |
| 工具装配 | 能力声明 + 执行体注册两步 | 经工厂 `tools=[...]` 一次装配 |

### 有状态与无状态工具的标识

`create_deep_agent` 默认把有状态工具的标识改写成 `<tool_name>_<agent_id>`，让实例归属于当前 Agent；`ToolCard.stateless=True` 的无状态工具保留裸 ID，可被多个 Agent 共享。业务代码要索引有状态工具时，应读取工厂装配后的实例标识。

### 声明式装配与自定义构造

运行对象已经在代码中准备好时，继续使用 `create_deep_agent`。需要保存可序列化的 Agent 定义时，
使用 `openjiuwen.harness.schema.deep_agent_spec.DeepAgentSpec`，调用 `build(context)` 创建实例。
`BuildContext` 用于传入运行期句柄，不应把连接、回调对象和密钥复制进可分发的定义文件。

Tool、Rail、子 Agent 各有独立的 Provider 注册表。下面演示把自定义工具构造器接入 ToolSpec，
返回的 spec 可放入 `DeepAgentSpec.tools`：

```python
from typing import Any

from openjiuwen.core.foundation.tool import LocalFunction, ToolCard
from openjiuwen.harness.schema.build_context import BuildContext
from openjiuwen.harness.schema.deep_agent_spec import BuiltinToolSpec, register_tool_provider


def text_length(text: str) -> dict[str, int]:
    return {"length": len(text)}


def build_text_length(params: dict[str, Any], context: BuildContext) -> LocalFunction:
    return LocalFunction(
        card=ToolCard(
            id="text_length", name="text_length", stateless=True,
            description=str(params.get("description", "计算文本长度")),
            input_params={"type": "object", "properties": {"text": {"type": "string"}},
                          "required": ["text"]},
        ),
        func=text_length,
    )


register_tool_provider("acme.text_length", build_text_length)
text_length_spec = BuiltinToolSpec(type="acme.text_length")
```

在启动阶段完成注册。未知 Tool 类型会抛错；未知 Rail 类型当前会告警并跳过，
因此必须断言所需 Rail 确实已安装，尤其是权限和审批相关 Rail。
`SubAgentSpec` 支持模型、Prompt、工作区和 `factory_name`，子 Agent 的自定义构造也使用独立注册入口。
Provider 的参数、返回值和共享状态约束见 [基础设施 SPI](../spi/infrastructure.md)。

### 模板、插件与动态装配

`AgentTemplateSpec` 与 `PluginSpec` 位于 `openjiuwen.harness.schema.extension_spec`。
模板描述 Agent 的身份及能力；插件描述要增加的 Prompt、Tool、Rail、MCP 和 Skill。
已有 DeepAgent 可调用异步 `load_plugin(path)` / `load_agent_template(path)`，
内存对象使用 `load_plugin_spec(spec)` / `load_agent_template_spec(spec)`。
内存 spec 的路径字段必须是绝对路径；文件包由加载器结合包根目录解析。

加载返回 `LoadRecord`，卸载时把它传给 `await agent.unload_extension(record)`，
由 Agent 的装配记录决定清理范围。模板热加载保留现有 Agent 的身份和模型，
不能将它当成更换运行实例。
启动和卸载后分别验证可见工具、Rail、技能和连接，不把读取 manifest 成功等同于能力就绪。

### 子 Agent 与团队协作

一次任务中委派一个子任务，可以通过 `SubAgentSpec` 或工厂的 `subagents` 参数完成。
需要独立成员、任务板、消息传递和团队恢复时，使用 `openjiuwen.agent_teams.TeamAgentSpec`。
它与在 Runtime 中同时挂载多个独立 Handler 的含义不同。

团队定义的基本步骤如下：

1. 在 `agents` 中至少提供 `leader` 的 `DeepAgentSpec`；需要动态成员时提供相应成员定义。
2. 为 leader 配置模型，或在 `model_pool` 中配置可解析的模型；没有模型时 `build()` 会失败。
3. 选择 `spawn_mode`、transport 和 storage。单进程使用 `inprocess`；跨进程成员需要真正可跨进程的消息后端。
4. 调用 `spec.build()` 得到 TeamAgent，通过其公开 `invoke/stream` 或团队运行入口执行；
   消费 `TeamOutputSchema`，关闭时按宿主选定的团队生命周期清理成员和连接。

可序列化的配置示例由宿主已准备好的成员定义组成：

```python
from openjiuwen.agent_teams import DeepAgentSpec, StorageSpec, TeamAgentSpec, TransportSpec


def configure_local_team(leader: DeepAgentSpec, teammate: DeepAgentSpec) -> TeamAgentSpec:
    return TeamAgentSpec(
        team_name="document-review",
        agents={"leader": leader, "teammate": teammate},
        spawn_mode="inprocess",
        transport=TransportSpec(type="inprocess"),
        storage=StorageSpec(type="memory"),
        evolution_enabled=False,
    )
```

这段只生成配置；需要模型及运行环境后才能 `build()` 和执行。内存存储不支持重启恢复，
跨进程不能共用进程内消息后端或各自独立的内存数据库。
`dispatch_mode` 决定自主领取还是调度分派，`conversation_mode="group_chat"` 可选择群聊构造路径。
成员独立工作区、持久化任务状态、重复消息和成员退出后的恢复应分别验证。

`core.multi_agent` 提供 `BaseTeam/TeamCard/TeamConfig`；
它们与 `agent_teams.TeamAgentSpec` 不是可直接互换的配置。
将 TeamAgent 接入 Runtime 时，宿主需要实现其输出到 Runtime 响应的映射，并验证流式输出、中断和错误契约。

### 使用可替换的 Harness 执行后端

需要同一宿主接入不同执行后端时，使用 `HarnessProtocol`。创建与运行的顺序是：

1. 用 `create_harness(manifest, provider=...)` 创建未启动实例。
2. 用 `build_harness_context` 提供会话 ID、工作目录、环境、交互和检查点服务。
3. `await harness.start(context)`，然后 `await harness.send(content)` 获取包含 turn ID 的接收结果。
4. 顺序消费 `turn_events(turn_id)` 直到该轮终态；`send` 返回不代表执行已经结束。
5. 在 `finally` 中 `await harness.stop()`，关闭事件通道与后端资源。

`events()` 和 `turn_events()` 共用一个观察通道，不能同时启动两个消费者。
暂停、恢复、模型切换、宿主工具和检查点支持均由后端的 `card` 声明，调用前检查 capability。
内置后端及其工厂入口见 [Core API](../api/agent-core-python.md)。
这套协议需要专门的宿主适配，不能直接作为 Runtime `AgentHandler` 传给 A2A/REST 工厂；
接入 Runtime 时还需满足[组件依赖约束](../compatibility.md)。

### 组织能力指纹与组合规划

当工具与技能数量增长，需要按能力检索或组合时，可使用 `openjiuwen.symphony`：
先由 `CapabilityProvider` 提供能力与来源快照，用 `FingerprintService` 构建可追溯的指纹产物；
再给 `OrchestrationService` 提供能力清单、模型和产物目录，调用 `build` 生成图、`plan` 规划。
`SymphonyRuntime` 组合这些服务，并可通过 `submit_evolution` 提交执行观察。

产物构建、计划生成与实际执行是不同步骤；宿主负责连接执行器并回传实际结果。
验收时检查来源版本、能力输入输出匹配、缺失能力、构建取消、产物更新和失败反馈。
单次规划成功不能证明执行端已经具备全部工具。替换能力目录或模型的契约见 [基础设施 SPI](../spi/infrastructure.md)。

### 构造默认值与资源身份

`create_deep_agent` 默认 `enable_task_loop=False`、`restrict_to_work_dir=True`；
`DeepAgentSpec` 的对应默认值为 `enable_task_loop=True`、`restrict_to_sandbox=False`。
从代码工厂迁移到声明式配置时显式设置这两项，避免循环和文件边界随默认值改变。

需要多个活实例使用相同的稳定 Agent ID 时，当前工厂可传独立的 `tool_owner_id`，
用于隔离有状态工具登记；它不替代会话和 checkpoint 身份。仅按 `card.id` 共享工具可能串用可变状态。
`tool_owner_id` 的使用范围按 [Core 能力参考](../compatibility.md#组件与依赖范围) 确定；服务示例使用其对应的依赖组合。

## 配置项参考（application.yml，完整文件见示例目录）

- **`openjiuwen.service.a2a_access.skills`**：Card 技能项，本用例声明 `maintain_artifacts`。
- **`openjiuwen.service.lifecycle.shutdown_timeout_s`**：停机排水上限，默认 30。长任务循环需要评估这个值是否够一轮收尾。
- **`runtime.workspace.path`**（宿主命名空间）：工作区根，环境变量 `DEEP_WORKSPACE` 覆盖。
- **`LLM_VERIFY_SSL` / `LLM_SSL_CERT`**（环境变量）：模型端点的证书校验开关与证书路径。开启校验时证书路径必填，见坑位。
- **`LLM_API_KEY` / `LLM_API_BASE`**（环境变量）：**构造期必填**。

## 坑位与排错

**模型 TLS 配置。** Core 支持 `verify_ssl=True` 且未提供自定义证书时使用系统 CA。本页服务示例的宿主配置要求启用校验时填写 `LLM_SSL_CERT`，用于指定受信 CA 文件，这是示例的配置约束。真实调用前确认模型地址、凭据和证书链。

**注意：工作区目录要可写且存在。** 示范工程在构造期 `mkdir(parents=True, exist_ok=True)`；只读文件系统上任务循环会在第一次写文件时失败，而那时已经消耗了模型调用。

**注意：默认有状态工具在构造后使用 Agent 限定标识。** 无状态共享工具不改写，见上文规则。

**注意：DeepAgent 持有工作区资源。** 由 runtime 生命周期停机阶段触发 Handler 的 `stop` 释放。宿主另有清理需求时，在组合根的关闭路径里显式释放，不要依赖进程退出。

**排错：任务循环不收敛** —— 检查 `completion_promise` 是否在 system prompt 里被明确要求发出；`required_confirmations` 大于 1 时模型要连续确认多次。

## 端到端校验

装配门禁（占位端点 + 临时工作区，不出网）：

```bash
cd examples/deepagent
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests
```

预期 7 项通过，含「越界路径被拒绝」「证书缺失时给出可操作错误」两项关键判据。

启动与真实任务循环：

```bash
cp deploy/.env.example deploy/.env && set -a; . deploy/.env; set +a
PYTHONPATH=src:$RUNTIME_ROOT python -m deepagent.service.application
curl -s http://127.0.0.1:18092/.well-known/agent-card.json
```

预期 `name` 为 `notes-deep`、`skills[0].id` 为 `maintain_artifacts`。真实任务循环需要模型可达与可写工作区；完成后应能在工作区看到被创建或更新的 Markdown 文件。

## API 锚点（包内符号，按依赖可查）

- `openjiuwen.harness.create_deep_agent` / `DeepAgent`
- `openjiuwen.harness.rails.TaskCompletionRail`
- `openjiuwen.harness.tools.ReadFileTool` / `EditFileTool` / `ListDirTool`
- `openjiuwen.core.foundation.llm.Model` / `ModelClientConfig` / `ModelRequestConfig`
- `openjiuwen.core.foundation.tool.LocalFunction` / `ToolCard`
- `agent_runtime.adapters.outbound.agentcore.handler.AgentCoreHandler`

版本口径见[兼容性基线](../compatibility.md)。

## See also

- [ReAct Agent 指南](react-agent.md)
- [Workflow 编排](workflow-agent.md)
- [Tool 定义与跨类型注册](tools.md)
- [agent-core Python 接口](../api/agent-core-python.md)
