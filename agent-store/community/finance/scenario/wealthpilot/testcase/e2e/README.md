# e2e — 端到端验收

WealthPilot 为前后端一体工程（后端托管前端 dist），E2E 采用「脚本启动 + 探针验证」方式。

## 前置

1. 生成并填写数据模板（**脱敏数据**，禁止真实客户 PII / 机构名称）：

   ```bash
   cd ../../../../../workshop/mcp/wealth-mcp   # wealth-mcp 真源（发布包内为 mcp/wealth-mcp）
   pip install -r requirements.txt
   python scripts/make_templates.py    # 生成 data/（已 gitignore）
   # 在 data/wealth_profile.xlsx（或 data/modules/*.xlsx）表头下填入已脱敏数据
   ```

2. 配置凭证：`cd ../../agent && cp .env.example .env`，填入模型网关地址 / token。

## 启动与探针

```bash
cd ../../agent
pip install -r ../../../workshop/mcp/wealth-mcp/requirements.txt
bash start-mcp.sh start               # 数据面 :3101/:3102，/health 返回 dataSource

bash start-backend.sh                 # 后端 :8000（jar 模式：WEALTHPILOT_RUN_MODE=jar）

# 探针（TOKEN 即 .env 的 WEALTHPILOT_API_TOKEN，默认 change-me-in-env）
curl -s http://localhost:8000/api/health
curl -s -H "Authorization: Bearer $TOKEN" "http://localhost:8000/api/customers?search=001"
curl -s -H "Authorization: Bearer $TOKEN" "http://localhost:8000/api/products?keyword=理财"
```

## 验收点

1. `/api/health` 返回 ok；`curl :3101/health` 返回当前 `dataSource`
2. 客户 / 产品搜索返回数据面结果（Excel 已填数据时）
3. 浏览器打开 `http://localhost:8000`：登录后可搜索客户、进入客户 360、发起对话（SSE 流式回复、工具调用可见）
4. 管理页三项连通性测试（MCP / 模型 / 技能）通过；技能导入导出 zip 可用

## 数据与安全

- 演示数据一律自行填入并脱敏；数据文件目录已 gitignore，不入库
- 敏感配置仅放 `.env`（参考 `agent/.env.example`），禁止提交密钥
