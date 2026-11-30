# e2e - 端到端测试

`test_e2e.py` 端到端测试集，对运行中的后端服务发真实 HTTP 请求，验证完整链路（健康检查 → 参数校验 → 代理转发 → 边界场景 → CORS）。

## 前置条件

1. **后端服务已启动**（默认 `http://127.0.0.1:8009`）

   ```cmd
   testcase\start-backend.bat
   ```

   或手动启动：

   ```powershell
   cd dryrun\backend
   python main.py
   ```

2. **（可选）前端 nginx 已启动**（默认 `http://127.0.0.1:8080`）

   如需跑 `TestStaticPages` 三个用例，需前端可达：

   ```powershell
   cd dryrun\frontend
   docker build -t mobilebank-frontend .
   docker run -d -p 8080:80 mobilebank-frontend
   ```

   未启动前端时，`TestStaticPages` 自动 `pytest.skip()`，不影响其他用例。

## 执行方式

```powershell
cd testcase
python -m pytest e2e\test_e2e.py -v
```

或批处理：

```cmd
testcase\run-e2e.bat
```

环境变量（可选）：
- `E2E_BASE_URL` — 被测后端地址，默认 `http://127.0.0.1:8009`
- `E2E_FRONTEND_URL` — 前端地址，默认 `http://127.0.0.1:8080`

```powershell
$env:E2E_BASE_URL = "__YOUR_BASE_URL__"
$env:E2E_FRONTEND_URL = "http://127.0.0.1:8080"
python -m pytest e2e\test_e2e.py -v
```

## 测试用例清单（19 个）

### TestHealthCheck — 健康检查（4 个）

验证 `GET /health` 接口。

| 用例 | 说明 |
|---|---|
| `test_health_200` | 返回状态码 200 |
| `test_health_payload` | 响应含 `status=healthy` / `service=Agent Query Service` / `agent_base_url` / `service_port` |
| `test_health_no_token_leak` | 响应体不含 `sk-` 前缀字符串（不泄漏 Agent Token）|
| `test_health_returns_json` | `Content-Type` 为 `application/json` |

### TestStaticPages — 静态页面（3 个，前端未启动时跳过）

验证前端登录页不硬编码凭证（按指南 6.4 动态读取，不硬编码）。

| 用例 | 说明 |
|---|---|
| `test_frontend_index_reachable` | 前端首页返回 200 且含 `<html` 标签 |
| `test_login_form_no_hardcoded_password` | 密码输入框 `value` 属性为空（不硬编码默认密码）|
| `test_login_form_no_hardcoded_phone` | 用户名输入框 `value` 不是 11 位手机号（不硬编码真实手机号）|

### TestQueryProxy — /query 代理路由（5 个）

验证 `POST /query` 接口的参数校验与转发。

| 用例 | 说明 |
|---|---|
| `test_query_missing_conversation_id_returns_422` | 缺 `conversation_id` 字段返回 422 |
| `test_query_missing_query_returns_422` | 缺 `query` 字段返回 422 |
| `test_query_empty_body_returns_422` | 空 body 返回 422 |
| `test_query_wrong_content_type` | 非 JSON `Content-Type` 返回 400 或 422 |
| `test_query_happy_path_or_skip` | 正常请求：若后端 Agent 凭证是占位符导致 502/500 则 skip，否则断言 200 |

### TestBoundary — 边界场景（5 个）

验证异常输入与服务鲁棒性。

| 用例 | 说明 |
|---|---|
| `test_query_long_input` | 超长 query（10000 字符 'a'）不导致服务崩溃，接受 200/500/502/422 |
| `test_query_special_characters` | 特殊字符 query（含 `<script>` / 引号 / 换行）不破坏 JSON，接受 200/500/502 |
| `test_query_json_payload_as_query` | query 字段为 JSON 字符串时被 `process_query` 正常处理，接受 200/500/502 |
| `test_health_method_not_allowed` | `POST /health` 返回 405 Method Not Allowed |
| `test_unknown_route_returns_404` | 未知路由返回 404 |

### TestCORS — 跨域配置（2 个）

验证 CORS 中间件配置。

| 用例 | 说明 |
|---|---|
| `test_cors_preflight_returns_200` | OPTIONS 预检请求返回 200 或 204 |
| `test_cors_header_returned` | 响应含 `Access-Control-Allow-Origin` 头 |

## 跳过策略

按指南 6.4，依赖缺失场景使用 `pytest.skip()` 而非失败：

| 场景 | 跳过范围 |
|---|---|
| 后端服务不可达 | 所有用例（通过 `service_ready` fixture）|
| 前端不可达 | `TestStaticPages` 3 个用例 |
| 后端 `AGENT_TOKEN` 是占位符导致 Agent 调用失败 | `test_query_happy_path_or_skip` |
| Agent 调用超时 | 触发超时的当前用例 |

## 覆盖范围

| 模块 | 覆盖点 |
|---|---|
| 健康检查 | 状态码、payload 结构、token 不泄漏、Content-Type |
| 静态页面 | 前端可达性、登录表单不硬编码凭证 |
| 代理路由 | 参数校验 422、Content-Type 校验、成功路径、错误传播 |
| 边界场景 | 超长输入、特殊字符、JSON query、不允许的方法、未知路由 |
| CORS | 预检请求、Allow-Origin 头 |

## 依赖

- `pytest`
- `requests`

安装：

```powershell
pip install pytest requests
```

## 与 UT 的区别

| 维度 | UT（`ut/test_all.py`）| E2E（`e2e/test_e2e.py`）|
|---|---|---|
| 依赖服务 | 无（全部 mock）| 后端必须启动，前端可选 |
| 测试对象 | 函数与路由单元 | 完整 HTTP 链路 |
| 执行速度 | 快（<1 秒）| 慢（需启动服务，~7 秒）|
| 覆盖重点 | 内部逻辑正确性 | 接口契约与集成行为 |
| 凭证需求 | 不需要 | happy path 用例需要真实 Agent 凭证（否则 skip）|
