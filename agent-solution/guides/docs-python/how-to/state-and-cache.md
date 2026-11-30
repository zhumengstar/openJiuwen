---
title: 会话状态、记忆与缓存
description: 区分 Core 检查点、长期记忆、检索存储和 Runtime Task 状态，选择配置与扩展入口并验证恢复边界。
audience: both
status: verified
snippets: ../snippets/state_task_store_memory.py
---

# 会话状态、记忆与缓存

## 适用场景 / 不适用场景

**适用**：需要决定 Task 与会话状态放在哪、活多久、多副本怎么共享，以及重启后哪些能恢复。

**不适用**：

- 只做单进程验收 —— 进程内实现足够，不必引入外置后端。
- 要配 Redis 端点 —— 端点与过期时间的配置面在 [中间件配置](middleware.md)，本页讲的是边界与判据。
- 只想缩短发送给模型的上下文 —— 见下文 ContextEngine；不能靠删除 Task 快照压缩模型输入。

## 最小装配契约

[`state_task_store_memory.py`](../snippets/state_task_store_memory.py) 只应**新增为单进程测试档**；它证明端口接线，不证明跨副本、重启恢复或真实 Redis 可用。

```python
from collections.abc import Sequence
from fastapi import FastAPI
from agent_runtime.bootstrap.a2a_app import create_a2a_app
from agent_runtime.bootstrap.cache_wiring import build_a2a_stores_with_init
from agent_runtime.bootstrap.config.loader import ConfigLoader, ConfigSource
from agent_runtime.bootstrap.config.runtime_config import RuntimeConfig
from agent_runtime.ports.handler import AgentHandler


def create_stateful_app(handler: AgentHandler, agent_id: str,
                        sources: Sequence[ConfigSource]) -> FastAPI:
    config = ConfigLoader().load(RuntimeConfig, sources=sources)
    task_store, push_cache, init_hook = build_a2a_stores_with_init(sources)
    return create_a2a_app(
        handler, name=agent_id, config=config,
        task_store=task_store,
        push_callback_cache=push_cache,
        init_hooks=(init_hook,) if init_hook else (),
    )
```

REST 入口与 A2A 共存时必须传同一个 `task_store` 实例。

## 能力点逐个展开

### 先区分执行状态、长期记忆与知识库

| 需求 | Core 能力 | 与 Runtime 的关系 |
| --- | --- | --- |
| 中断后继续原来的执行 | `Checkpointer` | 保存 Agent/Workflow/Team 的执行状态；TaskStore 的完成状态不能替代它 |
| 跨对话记住用户信息 | `LongTermMemory` | 按用户、作用域和会话管理记忆；不是把所有 checkpoint 长期保存 |
| 根据文档检索依据 | `KnowledgeBase`、Embedding、Retriever、Reranker | 显式索引与查询；检索结果仍需应用交给模型或工具 |
| 控制本轮模型输入大小 | `ContextEngine` | 管理消息窗口、压缩和卸载；不承担外部协议的任务存储 |

以下 Core 能力的适用版本见 [组件与依赖范围](../compatibility.md#组件与依赖范围)。

### 安装 Core 检查点

开发环境可以在启动时安装内存检查点：

```python
from openjiuwen.core.session.checkpointer.checkpointer import (
    CheckpointerConfig,
    CheckpointerFactory,
)


async def install_local_checkpointer() -> None:
    checkpoint = await CheckpointerFactory.create(CheckpointerConfig(type="in_memory"))
    CheckpointerFactory.set_default_checkpointer(checkpoint)
```

内存实现不能证明跨进程恢复。持久化后端通过对应 Provider 配置并安装；自定义 Provider 的注册与
实现义务见 [基础设施 SPI](../spi/infrastructure.md)。检查点配置是进程级的，应在接收请求前完成，
不要在每个请求里切换默认实例。验收要同时检查 Core 能继续原执行、Runtime 能读到同一个协议任务。

### 接入向量后端与知识库

底层存储入口是 `openjiuwen.core.foundation.store.register_vector_store(name, factory)` 与
`create_vector_store(name, **kwargs)`；注册名应与后续创建使用的名称一致，并处理返回 `None` 的情况。
KV、消息、数据库、对象和图存储各有自己的抽象，不共用这个向量注册表。

检索层从 `openjiuwen.core.retrieval` 导入 `SimpleKnowledgeBase`、`GraphKnowledgeBase`、
`KnowledgeBaseConfig`、`RetrievalConfig`、`Embedding` 和 `Reranker`。先配置模型及后端，
再通过知识库的 `add_documents` 建索引、`retrieve` 查询；更新和删除时同步处理索引。
该包自己的 `VectorStore/create_vector_store` 属于检索层，不能与 `foundation.store` 的同名入口混用。
更换切片策略可通过 `register_chunker` 注册；更换检索流程可实现 `Retriever` 并通过知识库的实际构造参数装配。

验证至少包含文档新增、更新、删除后的检索结果，向量维度不匹配、过滤条件和后端不可用。
模型与存储凭据由宿主提供，不能序列化到文档内容或日志中。

### 配置长期记忆

`openjiuwen.core.memory.LongTermMemory` 提供异步 `register_store`、`register_plugin`、
`set_scope_config`、`add_messages` 和 `search_user_mem` 等入口。
`register_store` 内部会安装默认 `MemoryEngineConfig`，因此调用时就必须有可用的记忆索引：
提供 KV、向量存储及 Embedding 可装配默认索引；使用自定义索引时先调用 `register_plugin`。
随后用同步 `set_config` 设置应用的 `MemoryEngineConfig`，再用 `set_scope_config` 设置作用域的 `MemoryScopeConfig`；
写入消息时提供 `AgentMemoryConfig`，由它决定具体记忆处理。

调用时显式传入可信的 `user_id`、`scope_id`、`session_id`。这些参数用于定位数据，
不会替代宿主的身份认证。该服务使用单例管理配置，不能按请求覆盖成另一个租户的全局后端。
验证消息保存与记忆生成分别成功，并检查按用户/作用域查询、删除和重复写入的结果。

接入已有记忆服务时，还可实现 `openjiuwen.core.memory.external.provider.MemoryProvider`，
通过 `openjiuwen.harness.rails.memory.external_memory_rail.ExternalMemoryRail(provider=...)`
交给 DeepAgent。它负责记忆预取、工具调用与回合同步，与上述 `LongTermMemory` 的存储装配是两条路径。
Provider 的实现义务见 [基础设施 SPI](../spi/infrastructure.md)。

### 管理模型上下文

`openjiuwen.core.context_engine.ContextEngine` 负责创建和保存模型上下文，
`ContextEngineConfig` 负责窗口和处理器配置。先建立上下文，再通过处理器执行消息预算、压缩或卸载；
保存时调用 `save_contexts(session)`，不要把缩短窗口误当成删除长期记忆。

内置处理器包括 `ToolResultBudgetProcessor`、`MessageOffloader`、`DialogueCompressor` 和
`FullCompactProcessor`，对应配置类也由该包导出。选择时区分仅截短工具结果、落盘卸载和需要模型的摘要压缩。
自定义 `ContextProcessor` 经 `ContextEngine.register_processor` 注册，配置引用其 `processor_type()`。
`TokenCounter`、`TokenizerRegistry` 可以适配其他计数方式与模型 tokenizer；估算值应与目标模型的实际使用量校验。

压缩后验证工具调用与工具结果仍配对，当前请求和必要约束仍在窗口中，卸载内容可按约定取回。
仅设置窗口上限不会自动完成所有模型的溢出恢复。

### 三层状态，边界不同

| 层 | 内容 | 可见性 | 恢复要求 |
|---|---|---|---|
| Task 状态 | 状态机、终态、Artifact | **协议可见**，对外契约 | 多副本共享、重启可读 |
| 会话状态 | 请求上下文、续接关联 | 宿主内部 | 跨副本续接时必须共享 |
| 运行态句柄 | 在途流、取消事件 | 进程内 | **不可外置**，事件对象无法跨副本 |

把三层塞进一个无界字典是最常见的错误：运行态句柄外置不了，Task 状态又必须外置。

### 终态只能前进一次

创建 Task 时生成稳定标识并记录初始状态；流产生期间持续更新；终态写入一次后不再变化。重复提交、过期 Task 与未知标识都要有明确结果，而不是各自回落到「新建一个」。

### 读状态不触发执行

状态查询是只读投影，不得触发新的模型调用。否则一次轮询就会重复计费，且状态永远追不上。

### 取消只在收到请求的副本生效

在途流登记表与取消事件是进程内运行态。多副本部署下，向副本 A 发的取消不会终止副本 B 上的执行——这是当前实现的边界，不是缺陷掩饰，路由层要保证同一会话落到同一副本，或接受这一限制。

## 配置项参考

- **`openjiuwen.service.middleware.checkpointer.ttl_seconds`**：Task 快照过期时间，默认 604800。
- **`openjiuwen.service.middleware.endpoint_type` 与端点段**：外置后端的选择，见 [中间件配置](middleware.md)。
- **`openjiuwen.service.runtime_db.*`**：Task 快照的数据库档，默认关闭。
- **函数参数 `task_store` / `session_store` / `push_callback_cache`**：由宿主注入；不注入即进程内实现。

## 坑位与排错

**注意：进程内实现不能证明多副本恢复能力。** 用它跑通的续接测试，换成两副本部署会失败——验收结论要写清用的是哪一档。

**注意：只检查 HTTP 响应发现不了「响应完成但状态未落盘」。** 验收要同时断言接口返回与 store 内容。

**排错：重启后 Task 丢失** —— 仍在用进程内实现，或配置未传进工厂。

**排错：两入口状态不一致** —— A2A 与 REST 没共享同一个 `task_store` 与编排器。

**排错：终态反复变化** —— 多处写入终态，缺少单向推进保护。

## 端到端校验

以下命令从 `guides/docs-python` 文档根目录执行，并假设 `BASE_URL` 已指向服务地址。

```bash
# 提交 -> 读状态 -> 重启进程 -> 再读同一个 task id
RESPONSE=$(curl -sS -X POST "$BASE_URL/a2a" \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d @snippets/a2a-send-request.json)
TASK_ID=$(printf '%s\n' "$RESPONSE" | jq -r '.result.task.id')
curl -sS -X POST "$BASE_URL/a2a" \
  -H 'A2A-Version: 1.0' \
  -H 'content-type: application/json' \
  -d "{\"jsonrpc\":\"2.0\",\"id\":\"2\",\"method\":\"GetTask\",\"params\":{\"id\":\"$TASK_ID\"}}"
```

判据：重启后仍读到 Task 与终态；外置档下 Redis 键带预期过期时间；多副本档下两副本读到同一份状态。

## API 锚点（包内符号，按依赖可查）

- `agent_runtime.ports.state_store` / `ports.session` / `ports.cache` / `ports.json_cache`
- `agent_runtime.bootstrap.task_store_wiring.build_a2a_task_store`
- `agent_runtime.bootstrap.state_store_wiring`
- `agent_runtime.adapters.outbound.state_cached` / `state_db` / `session`
- `agent_runtime.application.active_streams`

## See also

- [中间件配置](middleware.md)
- [取消、中断与续接](interrupt-and-resume.md)
- [生命周期、Task 与外置状态](../architecture/02-agent-runtime-python技术架构.md)
