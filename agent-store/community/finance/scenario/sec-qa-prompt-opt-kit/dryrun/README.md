# 证券 QA 提示词优化可运行样板

| 中文名称 | 证券 QA 提示词优化可运行样板 |
| ---- | ---------------------- |
| 英文名称 | sec-qa-prompt-opt-kit-dryrun |

证券 QA 提示词优化工具的 Web 演示端：粘贴/上传优化前提示词，选择优化深度与数据集，一键触发优化并以进度条 + HTML 报告展示结果。

## 基本功能

- Web 端发起优化任务（选择提示词 / 模式 / 数据集）
- 后台线程执行优化，前端轮询进度（status / percent / stage / message）
- 结果页展示优化后提示词、优化点总结与完整 HTML 报告

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 内部联调 / 提示词工程验收 |
| 对应场景 | [`../`](../) `sec-qa-prompt-opt-kit` |
| 依赖 Agent | `../agent`（engine 优化引擎） |

## 架构概览

```
浏览器前端  →  Flask 后端（app.py/config.py）  →  agent.engine.run_optimization  →  LLM API
   │                     │
   └── 进度/结果轮询 ─────┘
```

## 快速开始

```powershell
# 1. 配置
#    复制项目根目录 .env.example 为 .env 并填写模型配置

# 2. 安装依赖
pip install -r ../requirements.txt
pip install -r requirements.txt

# 3. 启动（Windows）
cd dryrun
.\start.ps1

# 3. 启动（macOS / Linux）
bash start.sh

# 4. 验收
#    浏览器打开 http://127.0.0.1:5304/ ，发起一次优化任务
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `backend/app.py` | Flask 后端：job 管理 + 后台线程 + 进度/结果接口 |
| `backend/config.py` | 端口 / 目录 / 数据集配置 |
| `frontend/index.html` | 页面结构 |
| `frontend/app.js` | 交互逻辑（进度轮询 / 结果渲染） |
| `frontend/core.css` | 样式（自包含，无 CDN 依赖） |
| `start.ps1` / `start.sh` | 启动脚本 |
| `requirements.txt` | 后端运行依赖 |
| `.env.example` | 环境变量样例 |

## 配置与安全

- 敏感配置仅放 `.env`（参考 `.env.example`），禁止提交密钥
- 演示语料须脱敏（示例 badcase 为合成数据）

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agent/` |
| workshop Skill/MCP/Tool | 暂无引用 |

## API

| 方法 | 路径 | 说明 |
|------|------|------|
| GET | `/api/health` | 健康检查 |
| GET | `/api/datasets` | 可选 badcase 数据集列表 |
| POST | `/api/optimize` | 启动优化任务（body: prompt/mode/dataset） |
| GET | `/api/progress/<job_id>` | 查询进度（status/percent/stage/message） |
| GET | `/api/result/<job_id>` | 查询结果（optimized_prompt/summary/report_html/stats） |