---
name: openjiuwen-memory-adapter-design
description: >-
  当外部智能体/系统需要对接 openJiuwen 智能体记忆（JiuwenMemory 2.0）时触发；
  生成一份完整、源码锚定的"openJiuwen 记忆对接适配设计文档"（单 MD），涵盖
  集成模式选型、2.0 verb/API 映射、存储与嵌入/LLM 选型、多租户 Space 与权限治理、
  异步写入与演进、部署适配、验证与 0.1.1→2.0 迁移注意。关键词：openJiuwen memory
  adapter、JiuwenMemory 2.0 integration、记忆对接、memory_adapter、adapter design、
  MemoryEngine、MemoryAPI、Kernel。
compatibility: >-
  无运行时依赖；Agent 加载本 Skill 后按步骤生成 Markdown 文档即可。
  若需验证生成文档中的 API 准确性，参考 references/api-reference.md。
  源码真源：https://atomgit.com/openJiuwen/agent-memory mem2.0 分支（jiuwen_memory 包）。
metadata:
  author: "<作者或团队>"
  version: "0.2.0"
  schema_version: "1.0"
  zh_name: "openJiuwen 记忆对接适配设计技能"
  category: "记忆 / 智能体基础设施"
  scenario_refs: []
---

# openJiuwen 记忆对接适配设计技能

> 本 Skill 是**原子 Skill**，指导 Agent 为任意外部智能体/系统生成一份完整的
> "openJiuwen 智能体记忆对接适配设计文档"（单 MD）。
>
> 文档基于 JiuwenMemory **2.0**（`jiuwen_memory` 包）的真实 API 与架构，
> 遵循"二次开发层适配"范式：不改框架 core、不直接暴露框架对象。
>
> **源码真源**：`https://atomgit.com/openJiuwen/agent-memory`（mem2.0 分支）

| 中文名称 | `openJiuwen 记忆对接适配设计技能`          |
| ---- | -------------------------------- |
| 英文名称 | openjiuwen-memory-adapter-design |

## 基本功能

- 采集 consumer 侧需求（部署形态、LLM/Embedding 来源、存储偏好、多租户模型等）
- 基于源码锚点生成 2.0 准确的 verb/API 映射表，确保所有接口名/动词/类名与 `jiuwen_memory` 源码一致
- 按集成模式选型矩阵推荐最优接入方式（HTTP / MCP / SDK / CLI）
- 覆盖存储选型、嵌入与 LLM 配置、多租户 Space 与权限治理、异步写入与演进、部署适配、验证与迁移注意
- 输出单个 Markdown 文档，可直接作为联创交付物

## 业务场景

| 维度 | 说明 |
|------|------|
| 何时使用 | 用户要求：设计/编写 openJiuwen 记忆对接方案、记忆适配层、`memory_adapter`（2.0）、agent 接入 JiuwenMemory 2.0、把旧 `memory_adapter` 升级到 2.0 |
| 不适用 | 设计 0.1.x（`openjiuwen` 包，`LongTermMemory`）的适配文档——0.1.x 使用不同 API（`add_messages`/`search_user_mem`/`get_variables`），不在本 Skill 范围内 |
| 目标用户 | 智能体开发者、业务适配工程师、联创对接方 |
| 输入 | consumer 类型与部署形态、LLM 与 Embedding 来源、存储偏好、多租户模型、鉴权与合规要求 |
| 输出 | 单个 Markdown 文档，命名 `openjiuwen-memory-adapter-design-<场景>.md` |

## 何时使用

用户提到：`openJiuwen 记忆对接`、`memory_adapter`、`JiuwenMemory 2.0`、`记忆适配层`、`agent 接入记忆`、`MemoryEngine`、`MemoryAPI`、`Kernel`、`记忆服务`、`jiuwen_memory` …

## 输入契约

| 输入 | 必填 | 说明 |
|------|------|------|
| `consumer_type` | 是 | consumer 类型与部署形态：Agent / 业务适配 / Java / MCP 客户端；单机 / 容器 / 集群 |
| `llm_source` | 是 | LLM 来源：公网 OpenAI 兼容 / 内网 llmgw / 本地模型 |
| `embed_source` | 是 | Embedding 来源：本地 BGE-M3（进程内）/ API openai / hashing（离线默认） |
| `storage_pref` | 否 | 存储偏好：本地嵌入式（内存默认）/ 远端（Redis + Milvus + Elasticsearch + postgres） |
| `multi_tenant` | 否 | 多租户模型：单租户 / 多业务线 Space 隔离 |
| `auth_req` | 否 | 鉴权与合规要求：Bearer / 内部鉴权 / 审计留痕 / 加密 |
| `migration_from` | 否 | 是否从 0.1.1 迁移（影响 §11 迁移注意） |

## 输出契约

| 输出 | 说明 |
|------|------|
| `openjiuwen-memory-adapter-design-<场景>.md` | 单个 Markdown 文档，结构严格按下方 13 节模板 |

## 步骤（Agent 执行指引）

### 第 1 步：采集输入

生成前必问清以下信息（用户未提供时主动询问）：

- consumer 类型与部署形态（Agent / 业务适配 / Java / MCP 客户端；单机 / 容器 / 集群）
- LLM 与 Embedding 来源（公网 OpenAI 兼容 / 内网 llmgw / 本地模型）
- 存储偏好（本地嵌入式纯内存默认 / 远端 Redis + Milvus + ES + postgres）
- 多租户模型（单租户 / 多业务线 Space 隔离）
- 鉴权与合规要求（Bearer / 内部鉴权 / 审计留痕 / 加密）
- 是否从 0.1.1 迁移（影响 §11 迁移注意）

### 第 2 步：2.0 事实锚点（文档内容必须与之一致）

> 以下已 grep 2.0 源码核对（`jiuwen_memory` 包）；写文档时所有接口名/verb/类名以此为准。
> 源码真源：`https://atomgit.com/openJiuwen/agent-memory`（mem2.0 分支）

**引擎**（`jiuwen_memory/control/engine.py`，`MemoryEngine` ABC，**async**）：
`write` / `recall` / `list` / `batch_write` / `get` / `update` / `delete` / `purge_space` / `evolve` / `admin_get|set|all`。

**公共 API 层**（`jiuwen_memory/api/memory_api.py`，`MemoryAPI` ABC；`LocalMemoryAPI` 实现）：
`add` / `add_async` / `batch_add` / `search` / `list` / `get` / `update` / `delete` / `evolve` / `check_write` / `job_status` / `job_cancel` / `admin_*` / `inspect` / `trace` / `audit` / `grant` / `revoke` + Space 全套（`create_space`/`get_space`/`list_spaces`/`update_space`/`archive_space`/`delete_space`/`export_space`/`space_usage`/`get_space_policy`/`set_space_policy`/`list_space_members`/`add_space_member`/`remove_space_member`）。
每个方法必带 `identity: Scope`（调用方）+ 目标 `scope`。

**装配**：`assemble(...)` / `build_kernel(...)` → `Kernel`（`jiuwen_memory/api/memory_api_impl/assembly.py`）。
**配置**：`Config.from_yaml/from_dict` → `AssemblyContext`（`@dataclass`，**非 pydantic**）+ `ConfigSource`（运行时晚绑定：`yaml_defaults`/`dict`/`overlay`）+ `Routing*`（存储级动态选择）。

**存储**（`jiuwen_memory/storage/`）：`Storage` 门面 + `CompositeStorage` + **7 类 store**：
- KV: memory / sqlite / redis / encrypted / postgres
- Vector: memory / milvus / pgvector
- Fulltext: memory / elasticsearch
- Graph: memory / nano_graphrag
- Fusion: memory / milvus_graph
- FS: memory / local
- Entity: elasticsearch

**无 chroma；无 sqlalchemy**；各 `XProducer` 自注册（无 `create_vector_store`）。

**嵌入**（`jiuwen_memory/common/embedder/`，`Embedder` 插件 + `EmbedderProducer`）：
本地 `bge_m3`（BGE-M3，1024 维）/ `hashing`（默认离线）+ `openai`（API，optional）。
`Reranker`：overlap / bge_reranker / api_reranker。

**接入形态**（`bootstrap/`，统一 `dispatch(verb, payload)` via `_ROUTES`，三态共用）：
- HTTP：`POST /v1/<verb>` + `GET /healthz`，默认端口 **8137**
- MCP：FastMCP，工具 `memory_add`/`memory_search`/`memory_list`/`memory_get`/`memory_update`/`memory_delete`/`memory_evolve`；stdio 或 HTTP :8138
- CLI：词表对齐 Mem0 CLI（`add/search/list/get/...`）；`call(verb,payload)`
- SDK：`MemoryAPI`/`LocalMemoryAPI` 进程内直调

**HTTP verb 路由表**（`bootstrap/core/handler.py`，`_ROUTES` 字典）：
`add` / `batch_add` / `search` / `list` / `get` / `update` / `delete` / `evolve` / `job` / `inspect` / `trace` / `audit` / `admin` / `grant` / `revoke` + Space 全套（`create_space` / `get_space` / `list_spaces` / `update_space` / `archive_space` / `delete_space` / `export_space` / `space_usage` / `get_space_policy` / `set_space_policy` / `list_space_members` / `add_space_member` / `remove_space_member`）。

**多租户与权限**：`Scope` 5 维 `org/space/user/agent/session`（`space` 全局唯一隔离 id）；
`SpaceManager`（create/.../archive/delete/export/usage/policy/members）；`purge_space` 级联。
PEP 在 API 层：`PermissionManager`（跨 scope 鉴权 + principal path）+ `Governor`（inspect/trace/audit）+ `AuditLogger`。

**演进与生命周期**：`Scheduler` HOT（在线）+ BACKGROUND（离线）双通道；`evolve` 返回 `job_id`，`job_status` 查询；`DynamicEvolver` 4 步（extract→consolidate→reflect→persist）。
`MemoryTier`（episodic/semantic/procedural）+ `LifecycleState` + 双时态（`supersedes`/`as_of`）；L0/L1/L2 渐进披露（`LayerAnnotator`/`Discloser`）。

**已丢弃（相对 0.1.1，必须在文档显式标注）**：ChromaDB、`get_variables`/变量记忆、
pydantic、sqlalchemy/SQLModel、GaussDB/MySQL/GaussVector/Shelve、entry points
`memory-server`/`memory-mcp`、HTTP 9 具名路由（→28 verb）、`LongTermMemory` 同步方法、
`register_store`/`set_config`/`set_scope_config` 旧装配。

### 第 3 步：集成模式选型矩阵（文档 §2 必填）

| 模式 | 接入方式 | 延迟 | 耦合 | 运维 | 适用场景 |
|------|----------|------|------|------|----------|
| HTTP（推荐） | `bootstrap` :8137 `POST /v1/<verb>` | 中（一跳） | 低（REST） | 起 server | 跨语言 / 业务适配 / 生产部署 |
| MCP | `mcp_server` tools，stdio 或 HTTP :8138 | 中 | 低（MCP 协议） | 起 mcp | Claude Code/Cursor/VS Code |
| SDK 直调 | `import jiuwen_memory`，`MemoryAPI`/`LocalMemoryAPI` 直调 | 最低 | 最高（进程内） | 自管生命周期 | 同进程 Agent / 快速原型 |
| CLI | `bootstrap/cli` `call(verb,payload)` | 高 | 最低 | 一次性 | 脚本/运维/冒烟 |

> ACL 范式：consumer 不直调框架，经适配层吸收 async/dataclass/ConfigSource/丢弃概念，
> 暴露稳定业务契约。

### 第 4 步：文档模板（13 节，逐节填，2.0 锚定）

1. **背景与目标**：consumer 场景；为何需适配层；隔离目标（框架版本迭代 + 企业逻辑）
2. **集成模式选型**：按 §3 矩阵选型 + 取舍理由
3. **总体架构**：consumer ↔ 适配层 ↔ JiuwenMemory 2.0；ACL 边界；统一 verb dispatch
4. **2.0 能力映射**：consumer 需求 → 2.0 verb（`add`/`search`/`list`/`evolve`/Space）；
   适配层吸收点（async→同步封装、dataclass 配置、ConfigSource routing、无 variables 的替代）
5. **存储选型**：从 2.0 store 矩阵选；scope 隔离为存储原生职责；无 chroma →
   milvus/pgvector/memory；encrypted KV（AES-GCM）
6. **嵌入与 LLM**：Embedder 插件选型（本地 BGE-M3 vs API openai）；Reranker；
   LLM 插件（openai 兼容/echo）；ConfigSource 晚绑定 + Routing
7. **多租户与权限**：Space 5 维 scope 设计；PEP；PermissionManager；Governor/Audit
8. **写入与演进**：`add` hot 路径（即时返回）+ `evolve` BACKGROUND（后台提炼）+
   `job_status`；可选缓冲（KV/Redis via `LockProvider`）
9. **部署适配**：Docker compose（`deploy/docker/`）；config.yml + .env；
   `pip install ".[deploy]"`/`"[mcp]"`；bootstrap 启动脚本；SSL fail-closed
10. **验证**：`GET /healthz`；smoke（`evaluation/smoke_test/`）；`evaluation/` 评测框架
11. **0.1.1→2.0 迁移注意**（若适用）：丢弃概念（chroma/variables/pydantic）、
    verb 重映射（`add_messages`→`add`、`search_user_mem`→`search`、`get_variables`→无）、
    async 化、dataclass 配置
12. **踩坑与对策**：无 chroma 路径失效；无 variables 需改 Space/KV 模拟；
    async verb 须 `await`；ConfigSource routing 配置；SSL fail-closed；scope 格式；
    MemoryTier/lifecycle 非破坏删除；`evolve` 异步需 `job_status` 轮询
13. **价值与机制建议**：二次开发层优先、接口抽象隔离、分步初始化、多租户隔离、
    异步写入架构、配置环境变量化、存储加密

### 第 5 步：HTTP verb 全量映射表（文档 §4 必填）

| HTTP 路由 | verb | 引擎方法 | 说明 |
|-----------|------|----------|------|
| `POST /v1/add` | `add` | `write` | 写入一条记忆 |
| `POST /v1/batch_add` | `batch_add` | `batch_write` | 批量写入 |
| `POST /v1/search` | `search` | `recall` | 语义 + 关键词双路召回 |
| `POST /v1/list` | `list` | `list` | 列出 scope 下全部记忆 |
| `POST /v1/get` | `get` | `get` | 按 id 读取单条 |
| `POST /v1/update` | `update` | `update` | 非破坏式更新（生成新版本+血缘） |
| `POST /v1/delete` | `delete` | `delete` | 删除记忆（支持非破坏/物理删除） |
| `POST /v1/evolve` | `evolve` | `evolve` | 触发记忆演进（返回 job_id） |
| `POST /v1/job` | `job` | — | 查询/取消异步任务 |
| `POST /v1/inspect` | `inspect` | — | 检查记忆内部状态 |
| `POST /v1/trace` | `trace` | — | 检索轨迹追踪 |
| `POST /v1/audit` | `audit` | — | 审计日志查询 |
| `POST /v1/admin` | `admin` | `admin_get/set/all` | 管理操作 |
| `POST /v1/grant` | `grant` | — | 授权 |
| `POST /v1/revoke` | `revoke` | — | 撤销授权 |
| `POST /v1/create_space` | `create_space` | — | 创建 Space |
| `POST /v1/get_space` | `get_space` | — | 查看 Space |
| `POST /v1/list_spaces` | `list_spaces` | — | 列出 Space |
| `POST /v1/update_space` | `update_space` | — | 更新 Space |
| `POST /v1/archive_space` | `archive_space` | — | 归档 Space |
| `POST /v1/delete_space` | `delete_space` | `purge_space` | 删除 Space（级联清理） |
| `POST /v1/export_space` | `export_space` | — | 导出 Space |
| `POST /v1/space_usage` | `space_usage` | — | Space 用量 |
| `POST /v1/get_space_policy` | `get_space_policy` | — | 查看 Space 策略 |
| `POST /v1/set_space_policy` | `set_space_policy` | — | 设置 Space 策略 |
| `POST /v1/list_space_members` | `list_space_members` | — | 列出 Space 成员 |
| `POST /v1/add_space_member` | `add_space_member` | — | 添加 Space 成员 |
| `POST /v1/remove_space_member` | `remove_space_member` | — | 移除 Space 成员 |
| `GET /healthz` | — | — | 健康检查 |

### 第 6 步：质量规则

- 所有接口名/verb/类名/路径必须与 2.0 源码一致（写前 `grep` 核对，不臆造）
- 用 2.0 verb 名（`add`/`search`/`list`/`evolve`），**禁用** 0.1.x 名（`add_messages`/`search_user_mem`/`get_variables`）
- 显式标注"已丢弃"概念（chroma/variables/pydantic）
- 每节含 2.0 锚点（指明对应源码位置）+ consumer 落地方式
- 必含验证节（§10）
- 中文撰写；代码标识符/命令/路径保持英文原名
- 不提交密钥与未脱敏语料

### 第 7 步：输出

- 单个 MD 文件，命名 `openjiuwen-memory-adapter-design-<场景>.md`
- 结构严格按 §4 的 13 节；表格用 Markdown 表格；代码示例用 ```` ``` ```` 包裹
- 文末附"2.0 事实锚点"附录（§2 锚点表），便于审阅核对

### 第 8 步：自检（生成后）

- 跑一遍 `grep` 确认文档内每个 verb/类名在 2.0 源码存在
- 确认无 0.1.x 拦留术语（`add_messages`/`LongTermMemory`/`register_store`/`MemoryEngineConfig`/chroma）
- 确认 §11 迁移节仅在有迁移需求时出现
- 确认 §4 的 verb 映射表与 `handler.py` 的 `_ROUTES` 字典一致

## 脚本 / 工具

| 脚本 | 用途 |
|------|------|
| `scripts/run-server.sh` | 启动 HTTP 服务（:8137） |
| `scripts/run-mcp.sh` | 启动 MCP 服务（stdio 或 :8138） |
| `scripts/run-cli.sh` | 启动 CLI 交互 |
| `evaluation/smoke_test/` | 内置冒烟测试（IR/适配器） |
| `examples/quickstart.py` | 快速入门示例 |

```bash
# HTTP 服务
scripts/run-server.sh --port 8137

# MCP 服务（stdio）
pip install ".[mcp]"
scripts/run-mcp.sh

# MCP 服务（HTTP :8138）
MCP_TRANSPORT=http MCP_PORT=8138 scripts/run-mcp.sh /path/to/config.yml

# 快速入门
python examples/quickstart.py
```

## 依赖

- MCP：无
- 其他 Skill：无
- 配置参考：见 `references/config-reference.yml`（2.0 YAML 配置）
- API 速查：见 `references/api-reference.md`（2.0 verb 路由全量）
- 源码真源：`https://atomgit.com/openJiuwen/agent-memory`（mem2.0 分支，`jiuwen_memory` 包）

## 目录约定

```
openjiuwen-memory-adapter-design/
├── SKILL.md                    # 必填（原子 Skill）
├── scripts/                    # 可选：启动脚本参考
├── references/                 # 可选：配置样例、API 速查
│   ├── config-reference.yml    # 2.0 YAML 配置全量参考
│   ├── docker-env.reference    # Docker 部署 .env 参考样例
│   └── api-reference.md        # 2.0 HTTP verb 速查表
└── assets/                     # 可选：空表
```
