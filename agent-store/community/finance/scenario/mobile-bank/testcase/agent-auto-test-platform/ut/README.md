# ut - 单元测试（agent-auto-test-platform）

`test_all.py` 单元测试集，不依赖外部服务，覆盖配置加载、密码哈希、JWT、Schema 校验、健康检查、凭证不硬编码。

## 执行方式

```powershell
cd testcase\agent-auto-test-platform
python -m pytest ut\test_all.py -v
```

或批处理：

```cmd
testcase\agent-auto-test-platform\run-ut.bat
```

## 测试用例清单（28 个）

### TestConfig — 配置加载（5 个）

| 用例 | 说明 |
|---|---|
| `test_settings_has_database_url` | DATABASE_URL 以 `sqlite+aiosqlite:///` 开头 |
| `test_settings_has_secret_key` | SECRET_KEY 非空且长度 >10 |
| `test_settings_has_algorithm` | ALGORITHM == HS256 |
| `test_settings_has_token_expire` | ACCESS_TOKEN_EXPIRE_MINUTES > 0 |
| `test_settings_has_upload_dir` | UPLOAD_DIR 路径有效 |

### TestPasswordHash — 密码哈希（5 个）

| 用例 | 说明 |
|---|---|
| `test_hash_password_returns_hash` | 返回 bcrypt 格式 `$2...` |
| `test_verify_password_correct` | 正确密码验证通过 |
| `test_verify_password_wrong` | 错误密码验证失败 |
| `test_hash_password_different_each_time` | 同密码每次生成不同 salt |
| `test_verify_password_empty` | 空密码验证失败 |

### TestJWT — JWT 生成（4 个）

| 用例 | 说明 |
|---|---|
| `test_create_token_returns_string` | 返回非空字符串 |
| `test_create_token_contains_payload` | 解码后含 sub / role / exp |
| `test_create_token_with_custom_expiry` | 自定义过期时间生效 |
| `test_create_token_different_payloads` | 不同 payload 生成不同 token |

### TestSchemas — Schema 校验（6 个）

| 用例 | 说明 |
|---|---|
| `test_user_create_valid` | 合法 UserCreate |
| `test_user_create_missing_username` | 缺 username 报 ValidationError |
| `test_user_create_missing_password` | 缺 password 报 ValidationError |
| `test_user_response_from_attributes` | ORM 对象 → UserResponse |
| `test_environment_create_valid` | 合法 EnvironmentCreate |
| `test_test_set_create_valid` | 合法 TestSetCreate |

### TestHealthEndpoint — 健康检查（4 个）

| 用例 | 说明 |
|---|---|
| `test_health_returns_200` | GET /health 返回 200 |
| `test_health_returns_ok` | 响应含 status=ok |
| `test_health_method_not_allowed` | POST /health 返回 405 |
| `test_unknown_route_returns_404` | 未知路由 404 |

### TestNoHardcodedSecrets — 凭证不硬编码（4 个）

| 用例 | 说明 |
|---|---|
| `test_config_no_hardcoded_secret_key` | config.py 无 __YOUR_API_KEY__ |
| `test_config_no_hardcoded_internal_ip` | config.py 无具体 IP |
| `test_auth_service_no_hardcoded_password` | auth_service.py 无硬编码密码 |
| `test_no_hardcoded_api_key` | 全局源码无 __YOUR_API_KEY__ / AKIA 凭证 |
