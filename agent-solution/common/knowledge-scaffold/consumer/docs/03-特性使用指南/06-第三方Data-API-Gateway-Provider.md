# 特性 06：第三方 Data API Gateway Provider

## 特性概述

当前 `common` 分支新增 `api_gateway` Provider，用标准 `v1/catalog` 和 `v1/query` 协议把第三方业务 API 接入 Consumer。与 NL2SQL 不同，它不让模型生成 SQL，而是从 Adapter 发布的 Catalog 中选择资源、操作和参数，发起结构化查询。

## 核心能力

- `GET v1/health`：连接健康检查。
- `GET v1/catalog?profile=...`：获取资源、操作、参数 schema 和配置修订。
- `POST v1/query`：提交结构化资源、操作、参数和分页信息。
- Catalog 按 endpoint、profile 等身份缓存，可配置 TTL 和强制刷新。
- 查询用 `request_id` 作为 `Idempotency-Key`。
- 校验协议版本、request ID、Catalog 修订、Schema、行字段、分页和元数据一致性。
- 限制最大结果行数和响应字节数。
- 对错误消息执行端点、Token 等敏感信息脱敏。

## 典型查询流程

```text
读取 Catalog
  → Agent 根据业务意图选择 resource + operation
  → 依据参数 schema 组装 arguments
  → 携带 catalog_revision 调用 v1/query
  → Consumer 复核 revision、schema、rows 和 metadata
  → 返回统一业务数据结果
```

## 配置项

| 配置 | 作用 |
| --- | --- |
| `url` | Adapter 服务根地址 |
| `token` | 可选访问 Token |
| `profile` | Adapter 内的数据/能力配置档案，必填 |
| `catalog_timeout_seconds` | Catalog 超时 |
| `query_timeout_seconds` | 查询超时 |
| `catalog_max_retries` | Catalog 重试上限 |
| `max_result_rows` | Consumer 接受的最大行数 |
| `max_response_bytes` | Consumer 接受的最大响应体 |
| `catalog_ttl_seconds` | Catalog 缓存时间 |

## 前置条件

- 第三方 Adapter 实现约定的 1.0 协议和三个端点。
- Catalog 中的资源、操作、参数、返回 schema 具备稳定标识。
- 查询响应回传与请求一致的 `request_id` 和 `config_revision`。
- Consumer 可以访问 Adapter，且 `url` 不内嵌认证信息或 fragment。

## 边界与注意事项

- Provider 只接受结构化查询，不提供原始 SQL 执行接口。
- Catalog 修订发生变化时，旧请求会因 revision mismatch 失败，调用方应刷新 Catalog 后重试。
- 响应行只能包含 Schema 声明的字段；字段重复、行数元数据不一致均失败关闭。
- Adapter 负责把结构化操作映射到其内部数据系统；Consumer 不感知底层数据库。

## 主要代码依据

- `consumer/backend/shared_capabilities/business_data/providers/api_gateway.py`
- `consumer/backend/shared_capabilities/business_data/contracts.py`
- `consumer/backend/shared_capabilities/business_data/transport/http.py`
- `consumer/backend/agent/tools/business_data/adapters/api_gateway_search.py`
- `consumer/backend/agent/tools/business_data/provider_registry.py`
- `consumer/backend/tests/test_api_gateway_provider.py`

