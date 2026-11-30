# e2e - 端到端测试（agent-auto-test-platform）

`test_e2e.py` 端到端测试集，对运行中的后端服务发真实 HTTP 请求，覆盖认证流程、环境/测试集/任务 CRUD、边界场景。

## 前置条件

后端服务已启动（默认 `http://127.0.0.1:8000`）：

```cmd
testcase\agent-auto-test-platform\start-backend.bat
```

## 执行方式

```powershell
cd testcase\agent-auto-test-platform
python -m pytest e2e\test_e2e.py -v
```

或批处理：

```cmd
testcase\agent-auto-test-platform\run-e2e.bat
```

环境变量：`E2E_BASE_URL`（默认 `http://127.0.0.1:8000`）

## 测试用例清单（23 个）

### TestHealthCheck — 健康检查（4 个）

| 用例 | 说明 |
|---|---|
| `test_health_200` | GET /health 返回 200 |
| `test_health_returns_ok` | 响应含 status=ok |
| `test_health_method_not_allowed` | POST /health 返回 405 |
| `test_unknown_route_404` | 未知路由 404 |

### TestAuth — 认证流程（5 个）

| 用例 | 说明 |
|---|---|
| `test_register_and_login` | 注册新用户后登录获取 token |
| `test_login_wrong_password` | 错误密码登录失败 |
| `test_register_missing_field` | 缺字段返回 422 |
| `test_me_without_token` | 无 token 访问 /me 返回 401 |
| `test_me_with_valid_token` | 有效 token 访问 /me 返回用户信息 |

### TestEnvironments — 环境管理 CRUD（5 个）

| 用例 | 说明 |
|---|---|
| `test_list_environments` | 列出环境 |
| `test_create_and_delete_environment` | 创建后删除 |
| `test_create_environment_missing_field` | 缺字段返回 422 |
| `test_get_nonexistent_environment` | 不存在返回 404 |
| `test_environments_without_auth` | 无 token 返回 401 |

### TestTestSets — 测试集管理 CRUD（3 个）

| 用例 | 说明 |
|---|---|
| `test_list_test_sets` | 列出测试集 |
| `test_create_and_delete_test_set` | 创建后删除 |
| `test_create_test_set_missing_name` | 缺 name 返回 422 |

### TestTasks — 任务管理 CRUD（3 个）

| 用例 | 说明 |
|---|---|
| `test_list_tasks` | 列出任务 |
| `test_get_nonexistent_task` | 不存在返回 404 |
| `test_tasks_without_auth` | 无 token 返回 401 |

### TestBoundary — 边界场景（3 个）

| 用例 | 说明 |
|---|---|
| `test_invalid_json_body` | 非 JSON body 返回 4xx |
| `test_long_username` | 超长用户名不崩溃 |
| `test_sql_injection_attempt` | SQL 注入尝试不泄漏内部信息 |

## 跳过策略

- 后端不可达 → 所有用例 skip
- 登录失败 → 依赖 auth_token 的用例 skip
