# bond-assistant — 部署指南（Windows）

Web 前台 + Flask 业务后台 + OpenJiuwen Agent。

```
Web / Agent
  →  workshop/skills/bond-quote-parse（模板 + BCCP 校验 + LLM 解析）
业务后台（房间、聊天、采纳、落库）← MySQL
```

其他系统见：[Ubuntu](README_ubuntu.md) · [总览](README.md)

---

## 0. 环境要求

- Windows 10/11，PowerShell 5+
- Python **3.11+**（安装时勾选 Add to PATH）
- MySQL 8+ 或 MariaDB（`mysql` 客户端可用）
- Git for Windows（用于下载前端静态资源）
- 可访问的 OpenAI 兼容 LLM（填写 `BOND_QUOTE_API_*`）

工作目录（相对 agent-store 仓库根）：

```text
community\finance\scenario\bond-assistant\dryrun\
```

---

## 1. 配置 `.env`

```powershell
cd community\finance\scenario\bond-assistant\dryrun
Copy-Item .env.example .env
notepad .env
```

**至少填写：**

| 变量 | 说明 |
|------|------|
| `DB_HOST` / `DB_PORT` / `DB_NAME` / `DB_CHARSET` | MySQL 连接（示例见 `.env.example`） |
| `DB_USER` / `DB_PASSWORD` | MySQL 账号密码（须写在 `.env`） |
| `BOND_QUOTE_API_URL` / `BOND_QUOTE_API_KEY` / `BOND_QUOTE_MODEL_ID` | 对话与解析共用的 LLM |
| `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` | Web 登录（默认 demo_user，密码见 `.env.example`） |
| `PORT_BACKEND` | 后台端口（见 `.env.example`） |

完整变量说明见文末 [配置项](#配置项env)。

---

## 2. MySQL 账号与库（仅首次）

用本地 MySQL 管理员账号为**演示库**创建最小权限应用用户（用户名/密码与 `.env` 中 `DB_USER` / `DB_PASSWORD` 一致）。  
**仅授权本地演示库，禁止对 `*.*` 授权，禁止用于生产。**

```sql
-- 仅本地 dryrun 演示：先建库，再授予该库的最小 DML 权限
CREATE DATABASE IF NOT EXISTS `__YOUR_DB_NAME__` DEFAULT CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS '__YOUR_DB_USER__'@'localhost' IDENTIFIED BY '__YOUR_DB_PASSWORD__';
CREATE USER IF NOT EXISTS '__YOUR_DB_USER__'@'127.0.0.1' IDENTIFIED BY '__YOUR_DB_PASSWORD__';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, ALTER
  ON `__YOUR_DB_NAME__`.* TO '__YOUR_DB_USER__'@'localhost';
GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, INDEX, ALTER
  ON `__YOUR_DB_NAME__`.* TO '__YOUR_DB_USER__'@'127.0.0.1';
FLUSH PRIVILEGES;
```

库表由下一步 `sql/init_bond_all.sql` 初始化（库名与 `DB_NAME` 一致，默认 `bond_assistant_db`）。

---

## 3. 初始化业务库表与演示数据

```powershell
cd community\finance\scenario\bond-assistant\dryrun
.\scripts\init_db.ps1
```

脚本会按 `.env` 中的 `DB_*` 以 **utf8mb4** 导入 `sql/init_bond_all.sql`（避免 Windows 下客户端默认编码导致中文损坏）。
含演示语料与 Agent 侧栏表 `agent_conversation` / `agent_message`（**会 DROP 重建**，升级已有库请先备份）。

验证：脚本末尾会打印房间数与前几条 `room_name`；应能看到正常中文。

---

## 4. 安装 Python 依赖

```powershell
cd community\finance\scenario\bond-assistant\dryrun
.\scripts\bootstrap.ps1
```

会创建 `backend\venv` 并安装依赖（含 agent）。

---

## 5. 下载前端静态资源（必做）

Bootstrap / Font Awesome **不在 Git 中**，需下载到本地：

```powershell
cd community\finance\scenario\bond-assistant\dryrun
.\scripts\download_vendor.ps1
```

确认存在：`frontend\common\js\vendor\bootstrap.min.css`。

---

## 6. 启动后台

```powershell
cd community\finance\scenario\bond-assistant\dryrun
.\scripts\start.ps1
```

停止：

```powershell
.\scripts\stop.ps1
```

---

## 7. 验收与登录

浏览器打开（端口以 `.env` 中 `PORT_BACKEND` 为准）：

```text
http://127.0.0.1:<PORT_BACKEND>/login.html
```

或直接访问 `http://127.0.0.1:<PORT_BACKEND>/`（后台会托管 `frontend/` 静态页，无需先配 Nginx）。

用 `.env` 中的 `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` 登录。

健康检查：

```powershell
curl http://127.0.0.1:<PORT_BACKEND>/api/health
```

期望 `database` 为已连接；配置了 `BOND_QUOTE_API_*` 后，解析相关状态应可用。

日志：`log\backend.log`。

---

## 配置项（`.env`）

| 变量 | 必填 | 说明 |
|------|------|------|
| `DB_HOST` / `DB_PORT` / `DB_NAME` | **是** | 示例见 `.env.example` |
| `DB_USER` / `DB_PASSWORD` | **是** | MySQL 账号 |
| `DB_CHARSET` | **是** | 示例 `utf8mb4` |
| `BOND_QUOTE_API_URL` / `API_KEY` / `MODEL_ID` | **解析与对话必填** | OpenAI 兼容 LLM |
| `PORT_BACKEND` | 否 | 见 `.env.example` |
| `PORT_NGINX` | 否 | 若用 Nginx |
| `APP_LOGIN_USER` / `APP_LOGIN_PASSWORD` | 建议 | Web 登录 |
| `FLASK_SECRET_KEY` | 生产必改 | Session 签名 |

---

## 可选：Agent 与测试

```powershell
# Agent 启动见 ..\agent\README.md（端口见 BOND_AGENT_PORT）

pip install -r testcase\ut\requirements-dev.txt
pip install -e .\agent
pytest testcase\ut -v

# E2E 须配置 BOND_QUOTE_API_*
pip install -r testcase\e2e\requirements-dev.txt
pytest testcase\e2e\test-case-001 -v
```

---

## 目录说明

| 路径 | 说明 |
|------|------|
| `frontend/` | 登录、房间、语料、报价展示 |
| `backend/` | Flask 业务 API；解析调用 workshop Skill |
| `agent/` | Agent HTTP 服务（对话走 Skill + 工具） |
| `sql/init_bond_all.sql` | 建库建表与演示数据 |
| `scripts/` | `bootstrap.ps1` / `init_db.ps1` / `download_vendor.ps1` / `start.ps1` / `stop.ps1` |
| `testcase/` | UT 与 E2E |
