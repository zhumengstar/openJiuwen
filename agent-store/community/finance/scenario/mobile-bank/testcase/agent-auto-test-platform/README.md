# agent-auto-test-platform 测试用例

针对 `tools/agent-auto-test-platform` 后端的测试用例，覆盖认证、环境管理、测试集管理、任务管理等核心模块。

## 目录结构

```
agent-auto-test-platform/
├── ut/
│   └── test_all.py        # 单元测试（28 个，不依赖服务运行）
├── e2e/
│   └── test_e2e.py        # 端到端测试（23 个，需后端已启动）
├── run-ut.bat             # Windows 批处理：跑单元测试
├── run-e2e.bat            # Windows 批处理：跑端到端测试
├── start-backend.bat      # Windows 批处理：启动后端服务
└── README.md              # 本文件
```

## 环境准备

### 1. 安装依赖

```powershell
cd tools\agent-auto-test-platform\backend
pip install -r requirements.txt
pip install pytest requests httpx
```

### 2. 后端配置

后端用 SQLite（`data/app.db`），首次启动自动建表。如需自定义 `SECRET_KEY`，设环境变量：

```powershell
$env:SECRET_KEY = "__YOUR_SECRET_KEY__"
```

## 执行单元测试

```powershell
cd testcase\agent-auto-test-platform
python -m pytest ut\test_all.py -v
```

或批处理：

```cmd
testcase\agent-auto-test-platform\run-ut.bat
```

覆盖范围（28 个）：
- 配置加载（Settings / DATABASE_URL / SECRET_KEY / ALGORITHM）
- 密码哈希与验证（bcrypt）
- JWT 生成与解析
- Schema 校验（UserCreate / UserResponse / EnvironmentCreate / TestSetCreate）
- 健康检查路由（/health）
- 凭证不硬编码校验（config / auth_service / 全局源码扫描）

## 执行端到端测试

### 步骤 1：启动后端

```cmd
testcase\agent-auto-test-platform\start-backend.bat
```

或手动：

```powershell
cd tools\agent-auto-test-platform\backend
python -m uvicorn app.main:app --host 0.0.0.0 --port 8000
```

### 步骤 2：执行 E2E

```powershell
cd testcase\agent-auto-test-platform
python -m pytest e2e\test_e2e.py -v
```

或批处理：

```cmd
testcase\agent-auto-test-platform\run-e2e.bat
```

环境变量（可选）：
- `E2E_BASE_URL` — 被测后端地址，默认 `http://127.0.0.1:8000`

覆盖范围（23 个）：
- 健康检查（/health 状态码、payload、405、404）
- 认证流程（注册/登录、错误密码、缺字段、无 token、有效 token）
- 环境管理 CRUD（列表、创建删除、缺字段、不存在、无 auth）
- 测试集管理 CRUD（列表、创建删除、缺字段）
- 任务管理 CRUD（列表、不存在、无 auth）
- 边界场景（非法 JSON、超长用户名、SQL 注入尝试）

## 跳过策略

- 后端服务不可达 → 所有用例 skip
- 登录失败（用户名冲突等）→ 依赖 auth_token 的用例 skip
- 无数据库 → UT 用内存模式或跳过数据库相关用例

## 依赖

- `pytest`
- `requests`
- `httpx`（FastAPI TestClient 依赖）
- `bcrypt` / `python-jose`（后端 auth 依赖，UT 需要）
