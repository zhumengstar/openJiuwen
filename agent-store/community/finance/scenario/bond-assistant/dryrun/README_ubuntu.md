# bond-assistant — 部署指南（Ubuntu）

Web 前台 + Flask 业务后台 + OpenJiuwen Agent。

```
Web / Agent
  →  workshop/skills/bond-quote-parse（模板 + BCCP 校验 + LLM 解析）
业务后台（房间、聊天、采纳、落库）← MySQL
```

适用于 Ubuntu 20.04 / 22.04 / 24.04（其他 Debian 系步骤类似）。

其他系统见：[Windows](README_windows.md) · [总览](README.md)

---

## 0. 环境要求

```bash
sudo apt update
sudo apt install -y python3 python3-venv python3-pip mysql-server git curl
# 或 MariaDB：sudo apt install -y mariadb-server
```

- Python 建议 **3.11+**
- 可访问的 OpenAI 兼容 LLM（填写 `BOND_QUOTE_API_*`）

工作目录（相对 agent-store 仓库根）：

```text
community/finance/scenario/bond-assistant/dryrun/
```

首次准备脚本权限与换行：

```bash
cd community/finance/scenario/bond-assistant/dryrun
sed -i 's/\r$//' .env scripts/*.sh start.sh stop.sh restart.sh health_check.sh download_vendor_js.sh 2>/dev/null || true
chmod +x scripts/*.sh start.sh stop.sh restart.sh health_check.sh download_vendor_js.sh 2>/dev/null || true
```

---

## 1. 配置 `.env`

```bash
cd community/finance/scenario/bond-assistant/dryrun
cp .env.example .env
nano .env   # 或 vim / 其他编辑器
```

**至少填写：**

| 变量 | 说明 |
|------|------|
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_CHARSET` | MySQL 连接（示例见 `.env.example`） |
| `DB_USER` / `DB_PASSWORD` | MySQL 账号密码（须写在 `.env`） |
| `BOND_QUOTE_API_URL` / `BOND_QUOTE_API_KEY` / `BOND_QUOTE_MODEL_ID` | 对话与解析共用的 LLM |
| `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` | Web 登录（默认 demo_user，密码见 `.env.example`） |
| `PORT_BACKEND` | 后台端口（见 `.env.example`） |
| `PORT_NGINX` | Nginx 对外端口（若使用） |

完整变量说明见文末 [配置项](#配置项env)。

---

## 2. MySQL 账号与库（仅首次）

```bash
sudo mysql
# 或：mysql -u root -p
```

用与 `.env` 中 `DB_USER` / `DB_PASSWORD` 一致的账号创建**本地演示库最小权限**用户。  
**仅授权演示库，禁止 `GRANT ... ON *.*`，禁止用于生产。**

```sql
CREATE DATABASE IF NOT EXISTS `__YOUR_DB_NAME__` DEFAULT CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS '__YOUR_DB_USER__'@'localhost' IDENTIFIED BY '__YOUR_DB_PASSWORD__';
CREATE USER IF NOT EXISTS '__YOUR_DB_USER__'@'127.0.0.1' IDENTIFIED BY '__YOUR_DB_PASSWORD__';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, ALTER
  ON `__YOUR_DB_NAME__`.* TO '__YOUR_DB_USER__'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, ALTER
  ON `__YOUR_DB_NAME__`.* TO '__YOUR_DB_USER__'@'127.0.0.1';
FLUSH PRIVILEGES;
exit;
```

库表由下一步 `sql/init_bond_all.sql` 初始化（库名与 `DB_NAME` 一致）。

---

## 3. 初始化业务库表与演示数据

```bash
cd community/finance/scenario/bond-assistant/dryrun
chmod +x scripts/init_db.sh
./scripts/init_db.sh
```

脚本按 `.env` 中的 `DB_*` 以 utf8mb4 导入 `sql/init_bond_all.sql`。
含演示语料与 Agent 侧栏表 `agent_conversation` / `agent_message`（**会 DROP 重建**，升级已有库请先备份）。

验证：脚本末尾打印的房间数应大于 0，且 `room_name` 为正常中文。

---

## 4. 安装 Python 依赖

```bash
cd community/finance/scenario/bond-assistant/dryrun
./scripts/bootstrap.sh
```

会创建 `backend/venv` 并安装依赖（含 agent）。

---

## 5. 下载前端静态资源（必做）

```bash
cd community/finance/scenario/bond-assistant/dryrun
ROOT="$(pwd)"
VENDOR_DIR="$ROOT/frontend/common/js/vendor" bash scripts/download_vendor_js.sh
```

---

## 6. 启动后台

```bash
./scripts/start.sh
```

停止 / 重启：

```bash
./scripts/stop.sh
./scripts/restart.sh
```

---

## 7. （可选）Nginx 反代

本地开发可直接用后台端口访问页面（Flask 已托管 `frontend/`）。生产环境可用 Nginx 托管静态页并反代 API。模板：`scripts/service/bond_assistant_nginx.conf`。

```bash
ROOT="$(pwd)"
sed "s|__BOND_ASSISTANT_ROOT__|${ROOT}|g" scripts/service/bond_assistant_nginx.conf \
  | sudo tee /etc/nginx/conf.d/bond-assistant.conf
sudo nginx -t && sudo systemctl reload nginx
```

`listen` / `proxy_pass` 端口须与 `.env` 中 `PORT_NGINX`、`PORT_BACKEND` 一致。

---

## 8. 验收与登录

```bash
curl -s "http://127.0.0.1:${PORT_BACKEND:-8511}/api/health"
```

浏览器：`http://127.0.0.1:<PORT_BACKEND>/login.html`（端口以 `.env` 中 `PORT_BACKEND` 为准）。

也可用：

```bash
./scripts/health_check.sh
```

日志：`log/backend.log`。

用 `.env` 中的 `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` 登录。

---

## 配置项（`.env`）

| 变量 | 必填 | 说明 |
|------|------|------|
| `DB_HOST` / `DB_PORT` / `DB_NAME` | **是** | 示例见 `.env.example` |
| `DB_USER` / `DB_PASSWORD` | **是** | MySQL 账号 |
| `DB_CHARSET` | **是** | 示例 `utf8mb4` |
| `BOND_QUOTE_API_URL` / `API_KEY` / `MODEL_ID` | **解析与对话必填** | OpenAI 兼容 LLM |
| `PORT_BACKEND` | 否 | 见 `.env.example` |
| `PORT_NGINX` | 否 | Nginx 模板对齐用 |
| `GUNICORN_BIND_HOST` | 否 | 默认 `0.0.0.0` |
| `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` | 建议 | Web 登录 |
| `FLASK_SECRET_KEY` | 生产必改 | Session 签名 |

---

## 可选：Agent 与测试

```bash
# Agent 启动见 ../agent/README.md（端口见 BOND_AGENT_PORT）

pip install -r testcase/ut/requirements-dev.txt
pip install -e ./agent
pytest testcase/ut -v

# E2E 须配置 BOND_QUOTE_API_*
pip install -r testcase/e2e/requirements-dev.txt
pytest testcase/e2e/test-case-001 -v
```

未配置 LLM 时 e2e 会 skip。

---

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 登录、房间、语料、报价展示 |
| `backend/` | Flask 业务 API；解析调用 workshop Skill |
| `agent/` | Agent HTTP 服务 |
| `sql/init_bond_all.sql` | 建库建表与演示数据 |
| `scripts/` | `bootstrap.sh` / `init_db.sh` / `start.sh` / `stop.sh` |
| `testcase/` | UT 与 E2E |
