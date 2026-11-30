# 特性 05：多 Provider 业务数据接入

## 特性概述

业务数据接入层把知识包定义的对象语义映射到真实数据源。Agent 通过统一的 `business_data_search` 工具查询数据，不直接接触数据库凭据，也不需要猜测物理表名和字段名。

## 已支持 Provider

| Provider | 适用方式 |
| --- | --- |
| `api_gateway` | 标准 Catalog + 结构化查询的第三方数据 API |
| `nl2sql_http` | 将自然语言请求交给外部 NL2SQL 服务 |
| `nl2sql_template` | 优先匹配知识包 SQL 模板，必要时调用 NL2SQL 服务 |
| `mindsdb` | 调用 MindsDB Agent/查询接口 |
| `dataagent` | 调用 DataAgent A2A REST 服务 |
| `neo4j` | 查询实体、关系、路径、聚合和图结构 |
| `hugegraph` | 查询 HugeGraph 顶点、边和路径 |

## 工作机制

1. 每个 Workspace 下按知识包保存独立数据源配置。
2. Provider Registry 向前端返回字段 schema、默认值、必填项和密钥属性。
3. 保存前规范化配置并加密密码、Token 等秘密字段。
4. 运行时根据 `workspace_id + ontology_id` 解析连接，注入当前知识包版本和访问范围。
5. 查询结果统一为 Provider 结果和 `business_data_search` 事件，并投影为运行事实证据。

## 数据映射

知识包可提供 `mappings/object-data-mappings.json`，声明对象、属性、物理资源和查询字段的对应关系。图 Provider 还可以从对象/关系定义中解析 label、edge type、ID 属性、默认过滤条件和返回字段。

## 使用入口

- 控制台：知识包工作台 → 数据源。
- Provider schema：`GET /agentic/business-data/provider-schemas`。
- 读取、保存、删除和测试：`/agentic/ontologies/{ontology_id}/data-source`。
- Agent 工具：`business_data_search`。

## 前置条件

- 已导入并启用目标知识包。
- 当前用户具有该 Workspace 和知识包的操作权限。
- 外部 Provider 可访问，认证信息和场景/profile 配置正确。
- 知识包对象映射与真实数据字段一致。

## 边界与注意事项

- “连接测试成功”通常只说明服务端点和认证可用，不代表每个业务对象都能查到数据。
- 数据源配置不随知识包版本复制；同一知识包的多个版本共享连接。
- 密钥不通过读取接口回显，只返回 `has_password`、`has_token` 等状态。
- Provider 扩展必须实现统一能力契约和安全的连接、探测、错误脱敏及资源限制。

## 主要代码依据

- `consumer/backend/agent/tools/business_data/provider_registry.py`
- `consumer/backend/agent/tools/business_data/resolver.py`
- `consumer/backend/agent/tools/business_data/service.py`
- `consumer/backend/agent/tools/business_data/connection_tester.py`
- `consumer/backend/shared_capabilities/business_data/`
- `consumer/backend/api/routes/business_data.py`
- `consumer/docs/business-data-provider-extension.md`

