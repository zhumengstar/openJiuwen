# smart-research 可运行样板

| 中文名称 | smart-research 可运行样板 |
| ---- | ---- |
| 英文名称 | smart-research-dryrun |

本目录是 smart-research 场景的可运行前端样本，含管理面与用户面演示实现。

## 基本功能

- 管理后台：智能体 / 岗位 / 模型 / 意图 / 知识库 / 工具 / MCP 管理与概览
- 用户工作台：统一聊天页与智能体碎片化渲染
- 提供 v3.1 前端方案文档与部署脚本

## 业务场景

| 维度 | 说明 |
|------|------|
| 演示对象 | 销售 Demo / 内部联调 / 验收 |
| 对应场景 | [`../`](../) smart-research |
| 依赖 Agent | dryrun 内嵌前后端样板；场景级 Agent 见 `../agents/` |

## 架构概览

```
admin/user(React) 或 frontend(Vue 方案) → lead-agent / 中枢 → Skill / MCP / 外部服务
```

## 快速开始

```bash
# 各前端目录下
npm install && npm run build
# 产物部署到 lead-agent 的 static/（admin → 根，user → static/user/）
```

## 目录说明

| 路径 | 说明 |
|------|------|
| `admin/` | 管理后台（React + antd + Vite） |
| `user/` | 用户前端（React + antd + Vite） |
| `frontend/` | v3.1 前端方案（Vue 3 + Element Plus） |
| `docs/` | v3.1 多 Agent 协作架构方案 |
| `scripts/` | 部署脚本（deploy.sh / nginx / webhook） |

## 配置与安全

- 敏感配置仅放环境变量或未入库本地配置，禁止提交密钥
- 演示语料须脱敏

## 相关资产

| 类型 | 路径 |
|------|------|
| 场景 | `../README.md` |
| Agent | `../agents/`、`../agent/`（占位） |
| workshop Skill/MCP/Tool | `../../../workshop/…` |

## 两套前端说明（补充）

本目录是 smart-research 场景的可运行前端样本，含两套并存的实现：

## 目录结构

| 目录 | 说明 |
|---|---|
| `admin/` | 管理后台（React + antd + Vite）— fin-agent-framework 样本的管理控制台：智能体/岗位/模型/意图/知识库/工具/MCP 管理 + 概览统计 |
| `user/` | 用户前端（React + antd + Vite）— fin-agent-framework 样本的岗位工作台：统一聊天页 + 智能体碎片化渲染 + 两栏布局 |
| `<agent>/` | 子智能体前端碎片（manifest + 气泡渲染器 + 结果面板 + 欢迎卡片），被 user/ 宿主编译加载；按已发布智能体定义生成，本分支不随仓提交 |
| `frontend/` | v3.1 前端方案（Vue 3 + Element Plus）— smart-research 原生目标架构设计，详见 `frontend/docs/` |
| `docs/` | v3.1 多 Agent 协作架构方案（Java 中枢 + A2A 编排） |
| `scripts/` | 部署脚本（deploy.sh / nginx 配置 / webhook） |

## 两套前端说明

- **`admin/` + `user/`**（React）：fin-agent-framework 样本的现役前端，已部署可运行。用户前端通过碎片机制（`fragmentRegistry`）加载 `dryrun/<agent>/manifest.ts` 子智能体渲染组件；本分支无随仓提交的碎片目录，碎片由部署链路按已发布智能体定义生成。
- **`frontend/`**（Vue）：v3.1 目标架构的前端方案设计，含技术选型与架构文档（`frontend/docs/00~06`），作为 smart-research 原生前端演进方向。

构建：各前端目录下 `npm install && npm run build`，产物部署到 lead-agent 的 `static/` 目录（admin → 根，user → `static/user/`）。
