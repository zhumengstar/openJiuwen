# dryrun 测试用例

针对 `dryrun/` 后端（FastAPI 代理服务）与前端（nginx 静态页面）的测试用例。

## 目录结构

```
testcase/dryrun/
├── ut/
│   └── test_all.py        # 单元测试（26 个，不依赖服务运行）
├── e2e/
│   └── test_e2e.py        # 端到端测试（19 个，需后端已启动）
├── run-ut.bat             # Windows 批处理：跑单元测试
├── run-e2e.bat            # Windows 批处理：跑端到端测试
├── start-backend.bat      # Windows 批处理：启动后端服务
└── README.md              # 本文件
```

## 环境准备（Windows）

> 以下命令均假设当前目录为仓库根目录（包含 `dryrun/`、`tools/`、`testcase/` 等同级目录）。

### 1. 安装 Python 依赖

```powershell
cd dryrun\backend
pip install -r requirements.txt
pip install pytest requests httpx
```

`httpx` 是 FastAPI `TestClient` 在新版 `starlette` 下的依赖，单元测试需要。

### 2. 配置后端环境变量

后端 `dryrun/backend/.env` 为模板（不含真实凭证）。本地调试时请填入真实值（**不要提交真实凭证**）：

```powershell
# PowerShell 临时设置（仅当前会话有效）
$env:AGENT_BASE_URL = "__YOUR_BASE_URL__"
$env:AGENT_TOKEN    = "__YOUR_TOKEN__"
$env:SERVICE_PORT   = "8009"
```

```cmd
:: cmd 永久设置（写入用户环境变量）
setx AGENT_BASE_URL "https://__YOUR_BASE_URL__/v1/<app_id>/agents/<agent_id>/conversations/"
setx AGENT_TOKEN    "__YOUR_AGENT_TOKEN__"
setx SERVICE_PORT   "8009"
```

## 执行单元测试

单元测试**不依赖外部服务**，全部使用 mock，可直接运行。

```powershell
cd testcase\dryrun
python -m pytest ut\test_all.py -v
```

或使用批处理脚本：

```cmd
testcase\dryrun\run-ut.bat
```

覆盖范围（26 个）：
- 配置加载（`AGENT_BASE_URL` / `AGENT_TOKEN` / `SERVICE_PORT` 从环境变量读取）
- 数据处理（`process_query` 区分 JSON 与自然语言）
- 健康检查路由（`/health` 返回结构、不泄漏 token）
- 代理转发逻辑（`send_to_agent` 请求构造、响应解析、异常处理）
- `/query` 路由（参数校验、成功路径、错误传播）
- 凭证不硬编码校验（源码与 `.env` 中无真实 __YOUR_API_KEY__ / 内网 IP）

## 执行端到端测试

端到端测试**需要服务已启动**。

### 步骤 1：启动后端服务

```cmd
testcase\dryrun\start-backend.bat
```

或在 PowerShell 手动启动：

```powershell
cd dryrun\backend
python main.py
```

服务默认监听 `http://127.0.0.1:8009`（端口由 `SERVICE_PORT` 环境变量控制）。

### 步骤 2：（可选）启动前端 nginx

如需测试静态页面相关用例（`TestStaticPages`），需要前端服务在 `http://127.0.0.1:8080` 可达。

```powershell
# 用 Docker 启动前端
cd dryrun\frontend
docker build -t mobilebank-frontend .
docker run -d -p 8080:80 mobilebank-frontend
```

如未启动前端，`TestStaticPages` 三个用例会自动 `pytest.skip()`，不影响其他用例。

### 步骤 3：执行 E2E

```powershell
cd testcase\dryrun
python -m pytest e2e\test_e2e.py -v
```

或批处理：

```cmd
testcase\dryrun\run-e2e.bat
```

环境变量（可选）：
- `E2E_BASE_URL` — 被测后端地址，默认 `http://127.0.0.1:8009`
- `E2E_FRONTEND_URL` — 前端地址，默认 `http://127.0.0.1:8080`

```powershell
$env:E2E_BASE_URL = "__YOUR_BASE_URL__"
$env:E2E_FRONTEND_URL = "http://127.0.0.1:8080"
python -m pytest e2e\test_e2e.py -v
```

覆盖范围（19 个）：
- 健康检查（`/health` 状态码、payload、不泄漏 token、Content-Type）
- 静态页面（前端 index.html 可达、登录表单不硬编码密码/手机号）
- `/query` 代理路由（参数校验 422、Content-Type 校验、成功路径或 skip）
- 边界场景（超长输入、特殊字符、JSON 字符串 query、不允许的方法 405、未知路由 404）
- CORS 预检（OPTIONS 返回 200/204、`Access-Control-Allow-Origin` 头存在）

### 跳过策略

依赖缺失场景使用 `pytest.skip()`：
- 后端服务不可达 → 跳过所有用例
- 前端不可达 → `TestStaticPages` 跳过
- 后端 `AGENT_TOKEN` 是占位符导致 Agent 调用失败 → `test_query_happy_path_or_skip` 跳过
- Agent 调用超时 → 跳过当前用例

## 全量执行

```cmd
cd testcase\dryrun
python -m pytest . -v
```

## 测试用例的敏感信息

- 测试中**不硬编码**密码或 token；如需登录凭证，从 `login.html` 的 `value` 属性动态解析（见 `e2e/test_e2e.py::read_login_password`）
- 单元测试中对 `AGENT_TOKEN` 等使用明显占位符（如 `token-abc`、`__YOUR_API_KEY__`），便于 grep 区分
- 凭证不硬编码校验类（`TestNoHardcodedSecrets`）反向保护：若源码或 `.env` 不慎回填真实凭证，测试会失败

## 已知限制

1. E2E `test_query_happy_path_or_skip` 在后端使用占位符凭证时会跳过，需配置真实 `AGENT_BASE_URL` / `AGENT_TOKEN` 才能验证完整链路
2. `TestStaticPages` 需要前端 nginx 或同等服务在 `E2E_FRONTEND_URL` 可达
3. 单元测试通过 `sys.path.insert` 引入 `../../dryrun/backend`，如移动 testcase 目录需同步修改 `test_all.py` 顶部的 `BACKEND_DIR` 计算
