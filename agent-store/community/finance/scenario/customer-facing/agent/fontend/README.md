# AG-UI 调试前端（fontend）

手机银行面客场景的 AG-UI 调试页面 + Node 协议桥接，把前端的 AG-UI 事件流翻译成 L1 MOA Agent 的 custom-rest + SSE。

## 目录说明

| 路径 | 说明 | 是否入库 |
| --- | --- | --- |
| `index.html` | 页面骨架 | 是 |
| `app.js` | 会话管理、页面渲染、动态加载对话组件 | 是 |
| `styles.css` | 页面样式 | 是 |
| `server.js` | 静态托管 + `/v1/query` 协议桥接（仅用 Node 内置模块） | 是 |
| `agui/mba-copilot.js` | 对话组件 bundle（React + CopilotKit），**构建产物** | 否（见 `.gitignore`） |
| `agui/mba-copilot.css` | 对话组件样式，同上一次构建产出 | 是 |
| `agui-bridge/` | 对话组件源码工程（Vite + React + CopilotKit） | 是（`node_modules/` 除外） |

> `agui/mba-copilot.js` 单文件约 12.7MB，超过仓库 PR 门禁的 10MB 限制，因此不再入库。首次运行前必须按下面的步骤构建，否则页面会提示「对话组件加载失败」。

## 前置条件

- Node ≥ 18（`server.js` 用到全局 `fetch`；Vite 6 建议 Node 20+）
- 首次构建需要联网安装 npm 依赖

## 构建对话组件

对话组件的源码与构建配置就在本目录的 `agui-bridge/`（`src/mba-copilot.jsx`、`vite.config.js`），构建产物直接输出到 `agui/`。

```bash
# 1) 进入源码工程（以下命令在仓库根目录执行）
cd community/finance/scenario/customer-facing/agent/fontend/agui-bridge

# 2) 安装依赖（首次或依赖变更后）
npm ci          # 没有 lock 文件时用 npm install

# 3) 构建：vite build（IIFE + esbuild 压缩）
#    产物直接写入 ../agui/mba-copilot.js 与 ../agui/mba-copilot.css
npm run build

# 4) 回到 fontend 目录启动调试服务
cd ..
node server.js
```

构建注意事项：

- 产物文件名固定为 `mba-copilot.js` / `mba-copilot.css`，`app.js` 通过 `/agui/mba-copilot.js` 动态加载，路径不要改。
- `agui-bridge/vite.config.js` 中已经把 `mermaid`、`katex` 等用不到的重量级依赖 alias 成空实现，改动依赖时请保留这些 stub，否则 bundle 会继续膨胀。
- 构建默认 `minifyIdentifiers: false`（IIFE 下与 fast-json-patch 预压缩变量冲突），产物约 12.7MB；`agui/mba-copilot.js` 因此不入库，`.gitignore` 已忽略，不要强行提交。
- `app.js` 和 `index.html` 中的 `?v=hitl-ix-66` 是缓存版本号；重新构建后可同步改版本号，避免浏览器用到旧缓存。
- 单元测试：`cd agui-bridge && npm test`。

## 启动

```bash
# 在 agent 目录（fontend 的上一级）执行
node fontend/server.js
```

默认监听 `http://127.0.0.1:18080`，上游 L1 默认 `http://127.0.0.1:18092`，可通过环境变量调整：

| 环境变量 | 默认值 | 说明 |
| --- | --- | --- |
| `PORT` / `HOST` | `18080` / `0.0.0.0` | 监听地址 |
| `L1_BASE_URL` | `http://127.0.0.1:18092` | L1 MOA Agent 地址 |
| `L1_AGENT_ID` | `l1-moa-agent` | L1 Agent 标识 |
| `L1_PROJECT_ID` | `mock_project_id` | 项目标识 |
| `L1_WORKSPACE_ID` | `12` | 工作空间 ID |
| `L1_INTENT` | `LATEST` | 意图参数 |
| `L1_TIMEOUT_SECONDS` | `180` | 单次请求超时 |

完整的环境准备与端到端验收步骤见 [`../docs/MOA-Agent构建指南.md`](../docs/MOA-Agent构建指南.md)。
