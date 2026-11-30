# 资产托管对账可运行样板

| 中文名称 | 资产托管对账可运行样板 |
| ---- | ---------------------- |
| 英文名称 | asset-custody-reconciliation-scene-demo-dryrun |

本 DryRun 在本地一键拉起「AAS 托管账务管理系统 + Webmail Mock 邮箱」双服务，配合资产托管对账 Skill 组合包演示从邮件拉取、附件解析到指令对账的端到端流程。

## 基本功能

- 一键后台启动 AAS 托管账务系统（:8000）与 Webmail Mock 邮箱（:18081），自动清理残留进程并做端口自检
- Webmail 内置脱敏演示邮件与申购确认单 ZIP 附件（演示锚定日期 2026-07-21，含同日重复附件用于演示去重）
- AAS 系统提供指令、组合/持仓/交易/估值、对账、报表中心等 Web 管理页面，供 Agent 对账结果核验
- 配套 Agent 通过 workshop Skill 组合包（邮件拉取 → 附件解析 → 数据比对 → 对账报告）完成端到端演示

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) `asset-custody-reconciliation-scene-demo` |
| 依赖 Agent | 由运行时 Agent 挂载 workshop Skill（经 [`../skills/`](../skills/) 下 `*.ref.yaml` 引用） |

## 架构概览

```
Agent（workshop Skill 组合包）
  → Webmail Mock（:18081）拉取邮件与 ZIP 附件
  → aas-system（:8000）查询指令 / 持仓数据并回写对账结果
  → 输出对账报告
```

## 快速开始

```bash
# 1. 安装依赖（Python 3.14+，Node v24+ 仅前端构建需要）
pip install -r aas-system/requirements.txt
pip install -r webmail/requirements.txt

# 2. 首次构建 AAS 前端（修改前端代码后需重新构建）
cd aas-system/frontend && npm install && npm run build && cd ../..

# 3. 启动（管理员 PowerShell 一键启动；也可用各目录 start.bat 或 uvicorn 手动启动）
powershell -ExecutionPolicy Bypass -File start_services.ps1

# 4. 验收
# AAS 托管账务系统：http://localhost:8000 （admin / admin123，业务账号 User-01~05）
# Webmail Mock 邮箱：http://localhost:18081 （User-01@custody.mock / demo123456，User-01~10）
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `aas-system/` | AAS 托管账务系统（FastAPI 后端，数据存于 `data/*.json`，含 `INSTRUCTIONS_API.md` 接口说明） |
| `aas-system/frontend/` | React 前端源码（Vite + TS + Tailwind，构建产物 `dist/` 不入库） |
| `webmail/` | Webmail Mock 邮箱（Jinja2 模板，邮件数据 `data/mailbox.json`，附件 `data/attachments/`） |
| `start_services.ps1` | 管理员一键启动（经 Windows 任务计划程序后台运行并自检端口） |

## 配置与安全

- Python 解释器路径优先取环境变量 `PYTHON_EXE`，未设置时回退本机默认路径
- 所有账号口令均为脱敏演示数据，仅限本机演示，请勿暴露公网
- 演示数据锚定日期 2026-07-21，邮件时间经 `webmail/scripts/randomize_times.py` 随机化

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/`（占位，Skill 经 `../skills/*.ref.yaml` 引用） |
| workshop Skill | [`../../../workshop/skills/asset-custody-reconciliation-scene-demo/`](../../../workshop/skills/asset-custody-reconciliation-scene-demo/) |
