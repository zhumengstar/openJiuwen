# JiuwenMemory 2.0 HTTP verb API 速查表

> 源码真源：`https://atomgit.com/openJiuwen/agent-memory`（mem2.0 分支）
> 源码锚点：`bootstrap/core/handler.py` 的 `_ROUTES` 字典 + `dispatch()` 函数。
> HTTP 入口：`bootstrap/http_server/__main__.py`，默认端口 **8137**。
>
> **统一协议**：`POST /v1/<verb>`，JSON body；`GET /healthz`。
> 所有 verb 经 `dispatch(srv, verb, payload)` 路由，三态（HTTP/MCP/CLI）共用。

## 健康检查

| 路由 | 方法 | 说明 |
|------|------|------|
| `/healthz` | GET | 返回服务状态、SQL/Vector 适配类型 |

```json
{"status": "ok", "profile": "docker"}
```

## 记忆生命周期 verb

| 路由 | verb | 引擎方法 | 必填参数 | 说明 |
|------|------|----------|----------|------|
| `POST /v1/add` | `add` | `write` | `tenant_id`, `scope`, `content` | 写入一条记忆；可选 `tags`, `space` |
| `POST /v1/batch_add` | `batch_add` | `batch_write` | `tenant_id`, `items` | 批量写入；items 含 `content`/`scope`/`tags` |
| `POST /v1/search` | `search` | `recall` | `tenant_id`, `scope`, `query` | 语义 + 关键词双路召回；可选 `k`(默认5), `trace` |
| `POST /v1/list` | `list` | `list` | `tenant_id`, `scope` | 列出 scope 下全部记忆单元 |
| `POST /v1/get` | `get` | `get` | `tenant_id`, `scope`, `item_id` | 按 id 读取单条 |
| `POST /v1/update` | `update` | `update` | `tenant_id`, `scope`, `item_id` | 非破坏式更新（生成新版本 + 血缘）；可选 `content`, `tags` |
| `POST /v1/delete` | `delete` | `delete` | `tenant_id`, `scope`, `item_id` | 删除记忆（支持非破坏/物理删除） |
| `POST /v1/evolve` | `evolve` | `evolve` | `tenant_id`, `scope` | 触发记忆演进；返回 `job_id`；可选 `mode` |

## 管理与审计 verb

| 路由 | verb | 引擎方法 | 必填参数 | 说明 |
|------|------|----------|----------|------|
| `POST /v1/job` | `job` | — | `job_id` | 查询/取消异步任务；可选 `action=cancel` |
| `POST /v1/inspect` | `inspect` | — | `tenant_id`, `scope` | 检查记忆内部状态 |
| `POST /v1/trace` | `trace` | — | `tenant_id`, `scope`, `query` | 检索轨迹追踪 |
| `POST /v1/audit` | `audit` | — | `tenant_id` | 审计日志查询 |
| `POST /v1/admin` | `admin` | `admin_get/set/all` | `tenant_id`, `action` | 管理操作 |
| `POST /v1/grant` | `grant` | — | `tenant_id`, `principal`, `permission` | 授权 |
| `POST /v1/revoke` | `revoke` | — | `tenant_id`, `principal`, `permission` | 撤销授权 |

## Space 管理 verb

| 路由 | verb | 引擎方法 | 必填参数 | 说明 |
|------|------|----------|----------|------|
| `POST /v1/create_space` | `create_space` | — | `tenant_id`, `space` | 创建 Space |
| `POST /v1/get_space` | `get_space` | — | `tenant_id`, `space` | 查看 Space |
| `POST /v1/list_spaces` | `list_spaces` | — | `tenant_id` | 列出租户下全部 Space |
| `POST /v1/update_space` | `update_space` | — | `tenant_id`, `space` | 更新 Space 属性 |
| `POST /v1/archive_space` | `archive_space` | — | `tenant_id`, `space` | 归档 Space |
| `POST /v1/delete_space` | `delete_space` | `purge_space` | `tenant_id`, `space` | 删除 Space（级联清理） |
| `POST /v1/export_space` | `export_space` | — | `tenant_id`, `space` | 导出 Space 数据 |
| `POST /v1/space_usage` | `space_usage` | — | `tenant_id`, `space` | Space 用量统计 |
| `POST /v1/get_space_policy` | `get_space_policy` | — | `tenant_id`, `space` | 查看 Space 策略 |
| `POST /v1/set_space_policy` | `set_space_policy` | — | `tenant_id`, `space`, `policy` | 设置 Space 策略 |
| `POST /v1/list_space_members` | `list_space_members` | — | `tenant_id`, `space` | 列出 Space 成员 |
| `POST /v1/add_space_member` | `add_space_member` | — | `tenant_id`, `space`, `member` | 添加 Space 成员 |
| `POST /v1/remove_space_member` | `remove_space_member` | — | `tenant_id`, `space`, `member` | 移除 Space 成员 |

## Scope 字段说明

所有 verb 的 JSON body 可包含以下 scope 字段（`bootstrap/core/handler.py` `_target_scope()` / `_actor_scope()`）：

| 字段 | 说明 | 默认值 |
|------|------|--------|
| `tenant_id` | 租户（映射 `Scope.org`） | `default` |
| `space` / `space_id` | 全局唯一隔离 id（映射 `Scope.space`） | 空 |
| `scope` | 归属（用户/会话；映射 `Scope.user`） | 空 |
| `agent` | Agent 标识（映射 `Scope.agent`） | 空 |
| `session` | 会话标识（映射 `Scope.session`） | 空 |
| `actor_*` | 可选 claimed actor 覆盖 | — |

## 错误状态码

| 异常类 | HTTP 状态码 | 说明 |
|--------|------------|------|
| `ValidationError` | 400 | 参数校验失败 |
| `PolicyError` | 400 | 策略拒绝 |
| `NotFoundError` | 404 | 资源不存在 |
| `PermissionDeniedError` | 403 | 权限不足 |
| `ConflictError` | 409 | 冲突（如重复创建） |
| 其他 | 500 | 内部错误 |
| `UnknownVerb` | 404 | verb 不在 `_ROUTES` 中 |

## MCP 工具映射

MCP surface（`bootstrap/mcp_server/__main__.py`）暴露以下工具，与 HTTP verb 一一对应：

| MCP 工具 | verb | 说明 |
|----------|------|------|
| `memory_add` | `add` | 写入一条记忆 |
| `memory_search` | `search` | 双路召回 |
| `memory_list` | `list` | 列出记忆 |
| `memory_get` | `get` | 读取单条 |
| `memory_update` | `update` | 非破坏更新 |
| `memory_delete` | `delete` | 删除记忆 |
| `memory_evolve` | `evolve` | 触发演进 |

> MCP 默认 stdio 传输；`MCP_TRANSPORT=http MCP_PORT=8138` 可切换 HTTP 模式。
