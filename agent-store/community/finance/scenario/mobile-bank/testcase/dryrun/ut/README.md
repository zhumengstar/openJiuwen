# ut - 单元测试

`test_all.py` 单元测试集，不依赖外部服务（IAM、智能体平台、RAGFlow 全部 mock 或跳过），直接对 `dryrun/backend/main.py` 的函数与路由做隔离测试。

## 执行方式

```powershell
cd testcase
python -m pytest ut\test_all.py -v
```

或批处理：

```cmd
testcase\run-ut.bat
```

## 测试用例清单（26 个）

### TestConfigLoading — 配置加载（5 个）

验证 `AGENT_BASE_URL` / `AGENT_TOKEN` / `SERVICE_PORT` 从环境变量正确读取。

| 用例 | 说明 |
|---|---|
| `test_agent_base_url_from_env` | 环境变量值正确注入到 `AGENT_BASE_URL` / `AGENT_TOKEN` |
| `test_config_defaults_empty_when_env_missing` | 未设环境变量时 `AGENT_BASE_URL` / `AGENT_TOKEN` 默认为空串 |
| `test_service_port_default` | 未设 `SERVICE_PORT` 时默认 8000 |
| `test_service_port_from_env` | 环境变量 `SERVICE_PORT=8009` 正确解析为整数 |
| `test_service_port_invalid_falls_back` | `SERVICE_PORT` 非数字时抛 `ValueError`（fail-fast，不静默回退）|

### TestProcessQuery — 数据处理（6 个）

验证 `process_query()` 区分 JSON 字符串与自然语言。

| 用例 | 说明 |
|---|---|
| `test_natural_language_passthrough` | 自然语言原样返回 |
| `test_json_string_normalized` | JSON 字符串解析后重新序列化（规范化）|
| `test_json_with_chinese_kept` | JSON 含中文时 `ensure_ascii=False`，不转义为 `\uXXXX` |
| `test_invalid_json_returns_raw` | 非法 JSON 原样返回 |
| `test_empty_string` | 空串原样返回 |
| `test_json_array` | JSON 数组正确序列化 |

### TestHealthEndpoint — 健康检查路由（3 个）

验证 `GET /health` 接口。

| 用例 | 说明 |
|---|---|
| `test_health_returns_200` | 返回状态码 200 |
| `test_health_payload_fields` | 响应含 `status` / `service` / `agent_base_url` / `service_port` 四个字段 |
| `test_health_no_token_leak` | 响应体不含 `AGENT_TOKEN` 值（安全：不泄漏凭证）|

### TestSendToAgent — 代理转发逻辑（5 个）

验证 `send_to_agent()` 的请求构造与响应解析，`requests.post` 全部 mock。

| 用例 | 说明 |
|---|---|
| `test_authorization_header_uses_token` | 请求头 `Authorization: Bearer <AGENT_TOKEN>` 正确拼装 |
| `test_url_assembles_with_conversation_id` | URL 拼装为 `{AGENT_BASE_URL}{conversation_id}?version=latest&type=controller` |
| `test_returns_first_message_content` | 返回 `response.messages[0].content` |
| `test_returns_full_json_when_no_messages` | 响应无 `messages` 字段时返回完整 JSON |
| `test_request_exception_raises_http_502` | `requests.exceptions.RequestException` 抛 `HTTPException(502)`，不暴露堆栈 |

### TestQueryEndpoint — /query 路由（4 个）

验证 `POST /query` 接口入参校验与转发。

| 用例 | 说明 |
|---|---|
| `test_query_missing_field_returns_422` | 缺 `conversation_id` 字段返回 422 |
| `test_query_empty_body_returns_422` | 空 body 返回 422 |
| `test_query_happy_path` | 正常请求返回 `send_to_agent` 的结果（mock）|
| `test_query_propagates_500` | `send_to_agent` 抛 `HTTPException(500)` 时路由返回 500 |

### TestNoHardcodedSecrets — 凭证不硬编码校验（3 个）

反向保护：源码或 `.env` 不慎回填真实凭证时测试失败。**通用模式检查，不含具体凭证字面量**。

| 用例 | 说明 |
|---|---|
| `test_main_py_no_hardcoded_sk_token` | `main.py` 不含 `sk-[A-Za-z0-9]{20,}` 模式的硬编码 token |
| `test_main_py_no_hardcoded_internal_ip` | `main.py` 不含任何具体 IP 地址（允许 `0.0.0.0` / `127.0.0.1`）|
| `test_env_file_no_real_credentials` | `.env` 不含 __YOUR_API_KEY__ / 具体 IP / 完整 UUID |

## 覆盖范围

| 模块 | 覆盖点 |
|---|---|
| 配置加载 | 环境变量读取、默认值、类型转换、非法值处理 |
| 数据处理 | JSON / 自然语言区分、中文保留、空值、数组 |
| 健康检查 | 状态码、payload 结构、token 不泄漏 |
| 代理转发 | 请求头拼装、URL 构造、响应解析、异常处理 |
| 路由层 | 参数校验、成功路径、错误传播 |
| 安全反向校验 | 源码与配置文件不含硬编码凭证 |

## 依赖

- `pytest`
- `fastapi`（含 `TestClient`）
- `httpx`（`TestClient` 在新版 starlette 下的依赖）
- `requests`（被 mock，但仍需导入）

安装：

```powershell
pip install pytest fastapi requests httpx
```

## 设计原则

1. **零外部依赖**：所有外部调用（`requests.post`）通过 `monkeypatch.setattr` mock，不依赖真实 Agent 服务
2. **隔离性**：每个用例通过 `importlib.reload(main)` 重新加载模块，避免环境变量串扰
3. **反向校验**：`TestNoHardcodedSecrets` 类用通用正则检查源码与配置，防止脱敏回退
4. **fail-fast**：`SERVICE_PORT` 非法时直接报错，不静默回退默认值
