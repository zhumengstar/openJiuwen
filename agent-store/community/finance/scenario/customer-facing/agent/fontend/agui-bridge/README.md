# MBA AG-UI bridge

Maps official [`@ag-ui/client`](https://www.npmjs.com/package/@ag-ui/client) onto
OpenJiuwen `POST /v1/query`, and mounts CopilotKit `CopilotChat` as a React island.

```bash
# from the repository root
cd community/finance/scenario/customer-facing/agent/fontend/agui-bridge
npm ci          # 没有 lock 文件时用 npm install 
npm run build
```

Output (served from the debug frontend at `fontend/agui/`):

- `../agui/mba-copilot.js`
- `../agui/mba-copilot.css`

Workbench API: `window.MbaCopilot = { mount, unmount, setThreadId, getMessages, send, createJiuwenAgent }`。`mount` / `setThreadId` 可带 `messages`，切会话时灌回 CopilotChat。

走 CopilotKit / AG-UI 官方挂载（Activity、HITL、思考链），不另起交互框架。跨助手歧义：先出示办理计划，再请用户指定助手；确认后路径仍可见。产品口径见 [改进实施特性清单 · 对客交互](../../../改进实施特性清单.md)。
