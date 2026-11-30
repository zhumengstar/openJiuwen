---
title: 接入 Java Agent 的检索与存储后端
description: 区分 agent-core-java 的检索层与底层 Provider SPI，并为向量、KV 和对象存储选择正确扩展点
audience: both
status: verified
---

# 接入 Java Agent 的检索与存储后端

`agent-core-java` 同时提供检索层 API 和 `com.openjiuwen.spi.store` 底层 Provider/Factory。业务代码优先依赖检索层；只有新增或替换存储后端时才实现底层 SPI。

## 适用场景 / 不适用场景

| 需求 | 入口 |
| --- | --- |
| 业务代码写入、检索向量 | `com.openjiuwen.core.retrieval.vector_store.VectorStore` / `com.openjiuwen.retrieval.vector_store.VectorStoreFactory` |
| 新增向量后端 | `com.openjiuwen.spi.store.vector.VectorStoreProvider` / `VectorStoreFactory` |
| KV 状态、会话或业务键值 | `KVStoreProvider` / `KVStoreFactory` |
| 对象存储 | `ObjectStorageProvider` / `ObjectStorageFactory` |
| 图数据存储 | `GraphStore` 实现 / `GraphStoreFactory.registerBackend(...)` |
| DeepAgent 任务清单 | `TodoStorageProvider` / `TodoStorageFactory` |

不要把底层 `BaseVectorStore` 和检索层 `VectorStore` 当成同一个类型。

## 最小装配契约

该工厂来自 `agent-core-retrieval-java`，连接配置由宿主注入；以下片段中的 `queryVector` 是已生成的查询向量：

```java
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import com.openjiuwen.core.retrieval.common.VectorStoreConfig;
import com.openjiuwen.core.retrieval.common.RetrievalResult;
import com.openjiuwen.core.retrieval.vector_store.VectorStore;
import com.openjiuwen.retrieval.vector_store.VectorStoreFactory;

VectorStoreConfig config = new VectorStoreConfig("milvus", "documents");
VectorStore store = VectorStoreFactory.createVectorStore(config);
CompletableFuture<List<RetrievalResult>> pending = store.search(queryVector, 10, null, Map.of());
```

`search` 返回异步结果，第三个参数是 `VectorStoreFilter`（不筛选时传 `null`），不是任意 Map。
调用方组合 Future，并在查询完成后由资源所有者关闭 store；不能返回 Future 后立即关闭连接。
目标后端的连接选项通过工厂的第二个 Map 参数传入，单独设置集合名不等于已连通后端。
扩展新后端时实现对应 Provider，并通过 Factory 注册或 ServiceLoader 发现；不要在业务代码中直接 new 数据库客户端。

## 能力点逐个展开

### 向量检索两层 API

检索层 `VectorStoreFactory.createVectorStore(VectorStoreConfig)` 返回 `core.retrieval.vector_store.VectorStore`，业务侧使用异步 `add`、`search` 等检索语义，搜索结果为 `List<RetrievalResult>`。底层 `com.openjiuwen.spi.store.vector.VectorStoreFactory.create(type, conf)` 返回 `BaseVectorStore`，主要用于后端适配，方法和结果类型不同。

### KV 存储

`KVStoreProvider` 和 `KVStoreFactory` 提供单层 KV SPI。当前发布件包含内存和 SQLite 等 Provider；Redis 能力由 runtime/solution 的适配层管理。业务代码不要假设所有 Provider 都支持相同 TTL、事务或批量语义，应按 Provider 契约测试。

### 对象存储

`ObjectStorageProvider` 和 `ObjectStorageFactory` 是扩展接口。是否存在默认 Provider 取决于发布件和依赖，应用启动时应检查 `hasProvider`/注册结果，不要默认假定对象存储已经可用。

### 图数据后端

`com.openjiuwen.core.foundation.store.graph.GraphStore` 是图数据接口，`GraphStoreFactory`
通过 `registerBackend(name, implementationClass)` 注册后端，再由 `GraphConfig` 创建实例。
这里没有 `GraphStoreProvider`；实现类必须保持查询、删除、embedding executor 与 `close()` 的资源契约。

### DeepAgent Todo 存储

`TodoStorage` 按 session ID 读写 `TodoItem` 清单，并提供带 `TenantContext` 的重载。
默认 `file` 适合单实例；`kv` 或自定义 `TodoStorageProvider` 适合共享后端。它属于 DeepAgent
任务规划状态，不是业务通用 KV，也不能替代 Session/Checkpointer。多副本实现必须验证同 session
并发更新、tenant 隔离、重启恢复和 I/O 失败。

### 与 Memory/Checkpointer 的关系

底层存储可以被 Checkpointer 或 Memory 使用，但业务不应直接以存储表结构替代 `Checkpointer`、`LongTermMemory` 或 `MemoryProvider` 契约。会话恢复和跨会话记忆见 [Memory 与会话状态](memory.md)。

## 配置项参考

- **向量 store type**：只使用当前发布件支持并已注册的 Provider 名称。
- **集合/索引标识**：由业务配置注入，按 tenant/space 设计隔离，避免把真实内部地址写入示例。
- **后端连接信息**：通过外部配置、环境变量或 secret provider 注入。
- **TTL、批量和一致性**：以实际 Provider 的公开能力为准，不在抽象层文档中承诺统一默认值。

## 坑位与排错

> ⚠️ 检索层工厂和底层 SPI 工厂同名但返回类型不同。

正确：业务使用 `core.retrieval.vector_store.VectorStore`；扩展后端实现 `spi.store.vector.VectorStoreProvider`。

错误：把 `spi.store.vector.VectorStoreFactory.create(...)` 的 `BaseVectorStore` 赋给检索层 `VectorStore`，或直接依赖具体数据库客户端。

## 端到端校验

1. 用内存 Provider 验证 add/search/update/delete 语义。
2. 用目标后端验证 schema、维度、过滤、超时和连接关闭。
3. 验证 Provider 未注册、配置错误和后端不可用时的失败信息。
4. 验证租户隔离、TTL 和并发读写，不把单机内存测试当成生产结论。

## API 锚点

- `com.openjiuwen.core.retrieval.vector_store.VectorStore`
- `com.openjiuwen.retrieval.vector_store.VectorStoreFactory`
- `com.openjiuwen.core.retrieval.common.VectorStoreConfig`
- `com.openjiuwen.core.retrieval.common.RetrievalResult`
- `com.openjiuwen.core.retrieval.vector_store.VectorStore.VectorStoreFilter`
- `com.openjiuwen.spi.store.vector.VectorStoreProvider`
- `com.openjiuwen.spi.store.vector.VectorStoreFactory`
- `com.openjiuwen.spi.store.KVStoreProvider`
- `com.openjiuwen.spi.store.KVStoreFactory`
- `com.openjiuwen.spi.store.object.ObjectStorageProvider`
- `com.openjiuwen.spi.store.object.ObjectStorageFactory`
- `com.openjiuwen.core.foundation.store.graph.GraphStore`
- `com.openjiuwen.core.foundation.store.graph.GraphConfig`
- `com.openjiuwen.core.foundation.store.graph.GraphStoreFactory`
- `com.openjiuwen.harness.tools.TodoStorage`
- `com.openjiuwen.harness.tools.TodoStorageProvider`
- `com.openjiuwen.harness.tools.TodoStorageFactory`

## See also

- [Memory 与会话状态](memory.md)
- [中间件配置](middleware.md)
- [agent-core-java API](../api/agent-core-java.md)
