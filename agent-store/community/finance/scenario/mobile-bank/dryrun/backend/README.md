# backend - FastAPI 后端代理服务

轻量代理服务，接收前端 `/query` 请求并转发到 agent-studio 的 Agent 对话接口。

## 文件清单

| 文件 | 说明 |
|---|---|
| `main.py` | 后端入口，含 `/health` 和 `/query` 两个接口 |
| `requirements.txt` | Python 依赖（fastapi / uvicorn / requests / pydantic）|
| `.env.example` | 环境变量模板（`AGENT_BASE_URL` / `AGENT_TOKEN` / `SERVICE_PORT`）|
| `Dockerfile` | 后端容器镜像构建（基于 `python:3.10`）|
| `agent-response.js` | Agent 响应处理测试脚本（Node.js，独立调试用）|

## 接口

### `GET /health`
返回服务状态，不含 Token。

### `POST /query`
接收 `{query, conversation_id}`，转发到 agent-studio，返回 `messages[0].content`（经 HTML 转义防 XSS）。

## 本地运行

```bash
cd dryrun/backend
pip install -r requirements.txt

# 方式一：环境变量直接设
export AGENT_BASE_URL="__YOUR_BASE_URL__"
export AGENT_TOKEN="__YOUR_TOKEN__"
export SERVICE_PORT=8009
python main.py

# 方式二：用 .env 文件
cp .env.example .env
# 编辑 .env 填入真实值
python main.py
```

## 安全设计

- `AGENT_BASE_URL` / `AGENT_TOKEN` 从环境变量注入，不硬编码
- 参数白名单校验（query 长度 ≤4096，conversation_id 字符集限制）
- 返回内容经 `html.escape` 转义防 XSS
- 审计日志记录安全操作，外部输入做 log injection 转义
- 异常不暴露调用堆栈，返回通用错误消息
- `allow_redirects=False` 避免 agent-studio 302 重定向到主站

## Docker 构建

```bash
docker build -t mobilebank_backend .
```

镜像基于 `python:3.10`，构建时从清华 PyPI 源安装依赖。运行时通过 `-e` 注入环境变量，见 [`../deploy/`](../deploy/) 一键部署。
