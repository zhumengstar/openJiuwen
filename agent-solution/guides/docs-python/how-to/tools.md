---
title: Tool 定义与跨 Agent 类型注册
description: 用 ToolCard 与 LocalFunction 定义工具，并按 ReAct、Workflow、DeepAgent 三种执行模型正确装配；含由 runtime 发起的客户端工具回传
audience: ai-coding
status: verified
examples: ../examples/react/、../examples/workflow/、../examples/deepagent/
snippets: ../snippets/client_tool_outcome.py
---

# Tool 定义与跨 Agent 类型注册

## 适用场景 / 不适用场景

**适用**：给 Agent 增加一项确定性能力——查询、计算、读写、调用内部服务。工具是 Agent 对业务能力的语义适配入口。

**不适用**：

- 能力本身是一个完整 Agent —— 用 [Versatile 对接](versatile-agent.md)或 A2A 远端调用。
- 需要在模型每轮之间插钩子（审批、护栏、强制收尾）—— 那是 [Rail](rails.md)，不是工具。
- 工具执行体在客户端而不是服务端 —— 见下文「客户端工具」。

## 最小装配契约

工具由两部分构成，缺一不可：

```python
from typing import Any

from openjiuwen.core.foundation.tool import LocalFunction, ToolCard


card = ToolCard(
    id="text_stats", name="text_stats",
    description="统计输入文本的字符数、词数与行数",
    input_params={"type": "object",
                  "properties": {"text": {"type": "string", "description": "待统计的文本"}},
                  "required": ["text"]},
)

def execute(text: str = "") -> dict[str, Any]:      # 形参名必须与 schema 属性名一致
    return {"chars": len(text), "words": len(text.split()), "lines": len(text.splitlines())}

tool = LocalFunction(card=card, func=execute)
```

`LocalFunction.invoke` 以 `func(**inputs)` 调用执行函数，所以形参名与 `input_params` 的属性名必须逐字对齐；对不上时报的是缺参数，不是 schema 校验错。

## 能力点逐个展开

### 三种类型的装配方式不同

| Agent 类型 | 装配方式 | 关键点 |
|---|---|---|
| ReAct | `agent.ability_manager.add(tool.card)` + `Runner.resource_mgr.add_tool(tool)` | 两步缺一：只加卡片则执行期找不到实现，只注册执行体则模型不知道它存在 |
| Workflow | `ToolComponent(ToolComponentConfig()).bind_tool(tool)` | 绑实例。只给 `tool_id` 会在**构造期**向运行资源要实例，工具未注册时 DAG 构造即失败 |
| DeepAgent | `create_deep_agent(..., tools=[tool])` | 工厂一次装配；有状态工具按 Agent 限定，无状态工具共享裸 ID |

### 工具返回值的引用形态

工作流里，非 RESTful 工具的返回被框架包在 `data` 键下，下游要写 `${check.data.risk}`。ReAct 则把工具返回直接交回推理循环，无此包装。

### 重复注册的语义

`Runner.resource_mgr.add_tool` 默认拒绝重复标识并返回 `Error` 对象——**不抛异常**，先注册的实例继续服务。无状态工具用 `skip_if_exists=True` 让重复注册成为幂等空操作；绑定到特定实例的有状态工具用 `refresh=True` 让重启能重新绑定。返回值必须检查。

### 客户端工具：执行体在调用方

有一类工具的执行体不在服务端，而在客户端：runtime 产生工具请求、挂起会话，客户端执行后回传结果，会话据此续接。它由 runtime 侧的请求级轨承载（`agent_runtime.adapters.outbound.agentcore.client_tool_rail`），装配方要保证：

- 每次调用有可关联的调用标识；
- 「本轮不是续接」与「续接对不上本次调用」必须分开处理——后者要拒绝，对它挂起会让客户端反复收到同一请求形成循环；
- 工具失败要成为结构化结果，不能吞掉异常后返回成功。

验收维度：正常结果、参数错误、工具超时、重复回传、用户取消、模型决定不调用工具；流式入口还要确认工具事件与终答的顺序。

### REST 与 MCP 工具

已有 HTTP 接口使用 `RestfulApi(RestfulApiCard(...))`。卡片需要真实 URL、HTTP 方法及参数 schema，
路径参数在 schema 中标为 `location: path`；query、header 与 body 参数按其位置映射。
卡片还提供请求超时和响应大小上限。创建后按本页的 Agent 类型注册，不能只把卡片交给模型而没有执行体。

已有 MCP 服务使用 `openjiuwen.core.foundation.tool.McpServerConfig`，填写
`server_id/server_name/server_path/client_type` 及连接参数。
通过 `await Runner.resource_mgr.add_mcp_server(config)` 建立连接并检查返回结果，
再用 `get_mcp_tool_infos` 或 `get_mcp_tool` 获取发现的能力，按需向 Agent 暴露。
DeepAgent 的 `mcps` 参数可让工厂完成对应装配；宿主直接管理连接时使用
`remove_mcp_server` 清理。不要把框架内部工具名和服务原始工具名当作必然相同。

MCP 图像结果默认不会作为完整图像输入交给模型；需要时显式配置
`include_image_content=True`，并确认模型及上层协议支持该模态。
Core 的 `McpServerConfig` 与 `harness_protocol.McpServerConfig` 是两套类型，字段和消费方不同。
连接验收覆盖发现、调用失败、认证、连接断开与关闭后的资源回收。

### 文件、Shell 与代码执行

需要统一访问本机或远端沙箱时使用 `SysOperation`。下面的函数只在给定目录内写文件，
不经过模型，也不启动 Shell：

```python
from pathlib import Path

from openjiuwen.core.sys_operation import (
    LocalWorkConfig,
    OperationMode,
    SysOperation,
    SysOperationCard,
)


async def write_workspace_note(workspace: Path):
    root = workspace.resolve()
    root.mkdir(parents=True, exist_ok=True)
    operation = SysOperation(SysOperationCard(
        id="workspace-files",
        mode=OperationMode.LOCAL,
        work_config=LocalWorkConfig(
            sandbox_root=[str(root)], restrict_to_sandbox=True,
        ),
    ))
    return await operation.fs().write_file(
        str(root / "note.txt"), "ready", prepend_newline=False,
    )
```

要交给 Agent 调用时，用 `Runner.resource_mgr.add_sys_operation(card)` 注册，再以
`card.fs.read_file` 等生成的工具 ID 选择能力；检查注册结果，并把相应 ToolCard 加到 Agent 的能力声明。
`LocalWorkConfig` 控制文件边界和命令限制，当前工作目录另由执行上下文维护；
文件路径限制不等于任意 Shell 命令的系统级隔离。

远端模式使用 `OperationMode.SANDBOX` 与 `SandboxGatewayConfig`。
已部署服务可使用 `PreDeployLauncherConfig(base_url=...)`，创建型服务则配置相应 launcher。
`SandboxIsolationConfig` 选择 system/session/custom 作用域；`SandboxLauncherConfig.on_stop`
选择 delete/pause/keep，空闲超时回收仍会删除环境。配置需要在首次操作前完成，
并按真实后端验证会话隔离、权限、超时及退出后的资源回收。
自定义操作、launcher 和 provider 的实现入口见 [基础设施 SPI](../spi/infrastructure.md)。

## 配置项参考

- **`ToolCard.id`**：工具标识，模型选工具与运行资源登记共用。
- **`ToolCard.input_params`**：JSON Schema，决定框架如何把模型给的参数转成函数入参。
- **`ToolCard.stateless`**：是否无状态，影响重复注册策略的选择。
- **`add_tool(skip_if_exists=)` / `add_tool(refresh=)`**：重复标识的两种处理策略。

## 坑位与排错

**注意：工具注册返回值不能丢。** 三种类型都可能因标识撞车而静默失效。

**排错：模型选中工具但执行期报找不到实现** —— ReAct 漏了 `Runner.resource_mgr.add_tool`。

**排错：工作流构造期报「tool component not bind a valid tool」** —— 只给了 `tool_id` 而工具未注册；改用 `bind_tool(tool)`。

**排错：DeepAgent 里按原标识找不到有状态工具** —— 工厂把默认的有状态工具改成 `<tool_name>_<agent_id>`；用工厂返回实例上的标识。确需跨 Agent 共享且实现本身无状态时，显式设置 `ToolCard.stateless=True`。

**排错：工具收不到参数** —— 执行函数形参名与 schema 属性名不一致。

客户端工具结果的结构化回传形态见 [`client_tool_outcome.py`](../snippets/client_tool_outcome.py)；应**新增或合并**到 `service/client_tool.py`，不能放进 `agent/` 语义层冒充本地 Tool 执行体。

## 端到端校验

三个语义类型工程的装配门禁各自覆盖本页的装配路径：

```bash
for p in react workflow deepagent; do
  (cd examples/$p && PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests)
done
```

工具执行体本身应有纯函数级测试（不经模型）：`examples/react/tests/test_assembly.py::test_tool_executes_without_model`、`examples/workflow/tests/test_assembly.py::test_check_tool_risk_boundary`。

## API 锚点（包内符号，按依赖可查）

- `openjiuwen.core.foundation.tool.ToolCard` / `LocalFunction` / `RestfulApi`
- `openjiuwen.core.runner.Runner.resource_mgr.add_tool`
- `openjiuwen.core.single_agent.ability_manager.AbilityManager.add` / `list`
- `openjiuwen.core.workflow.ToolComponent.bind_tool`
- `agent_runtime.adapters.outbound.agentcore.client_tool` / `client_tool_rail`

版本口径见[兼容性基线](../compatibility.md)。

## See also

- [ReAct Agent 指南](react-agent.md)
- [Workflow 编排](workflow-agent.md)
- [DeepAgent 指南](deepagent.md)
- [Rail：模型与工具调用的钩子链](rails.md)
