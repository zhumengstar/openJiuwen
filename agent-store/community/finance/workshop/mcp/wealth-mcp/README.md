# wealth-mcp（财富数据协议服务）

| 中文名称 | 财富数据协议服务 |
| ---- | ------------ |
| 英文名称 | wealth-mcp |

Python 版财富数据 MCP 服务器（客户/产品各一台）。替代两台 node MCP server
（`wealth-assistant-customer` :3101 / `wealth-assistant-product` :3102）：
工具名/返回信封/字段名与 node v2.1.0 对齐，参数名统一 snake_case
（Java 调用方 `WealthMcpClient` 传参键名已同步，详见「与 node 版的差异」）。

## 基本功能

- 财富数据面独立进程：客户侧 :3101 / 产品侧 :3102 两台 MCP server，共 9 个工具（见「工具清单」）
- 契约稳定、数据源可插拔：`WEALTH_DATA_SOURCE` 一个环境变量在 rest / excel / modules / bank-api 间切换，业务侧零改动
- Excel 数据源 mtime 热重载；宽表 / 画像区块 / 评测集多文件格式自动嗅探；行内 API 阶段配置化字段映射（只改配置不改代码）

## 业务场景

| 维度 | 说明 |
|------|------|
| 为何用 MCP | 数据面独立进程：客户/产品数据经统一 MCP 契约暴露，后端 `WealthMcpClient` 与 Agent 运行时零耦合，换数据源/热配置不动业务代码 |
| 关联场景 | [`../../../scenario/wealthpilot/`](../../../scenario/wealthpilot/)（引用声明见其 `mcp/wealth-mcp.ref.yaml`，`agent/start-mcp.sh` 自动定位本目录） |
| 关联 Skill | [`../skills/wealthpilot/`](../skills/wealthpilot/)（财富客户经理助手 Skill 组合包，6 个子 Skill 消费本服务工具） |
| 上游服务 | 四种数据源（见下表）：Bank CRM REST / 本地 Excel / 评测集多文件 / 行内 API-ESB |

核心设计：**契约不变，只换数据源**。四种数据源一个环境变量切换：

| WEALTH_DATA_SOURCE | 场景 | 实现 |
|---|---|---|
| `rest`（默认） | 已部署 Bank CRM REST | `datasource/rest.py`（httpx 代理） |
| `excel` | **阶段一**：Excel 数据源（宽表 / 画像区块格式自动嗅探） | `datasource/excel.py`（openpyxl + mtime 热重载） |
| `modules` | **阶段一增强**：评测集多文件模式（画像 / 持仓 / 洞察分文件） | `datasource/modules_excel.py` |
| `bank-api` | **阶段二**：行内 API/ESB | `datasource/bank_api.py`（可配置端点 + 字段映射） |

## 架构

```
Agent / Skill（openJiuwen 运行时）
        ↓  streamable HTTP :3101 / :3102（信封 {ok,data,source,updatedAt}）
wealth-mcp（FastMCP ×2：customer_server / product_server；Java 后端经 WealthMcpClient 调用）
        ↓  WEALTH_DATA_SOURCE 决定
rest（Bank CRM REST）｜ excel（宽表/画像，热重载）｜ modules（评测集多文件）｜ bank-api（行内 ESB）
```

## 工具清单

工具名/返回信封与 node v2.1.0 对齐，参数名统一 snake_case（共 9 个）。

| 服务 | 工具 | 说明 |
|------|------|------|
| `customer_server` :3101 | `wealth_assistant_context_probe` | 确认客户经理身份、角色和权限上下文（执行客户操作前先调用） |
| | `wealth_assistant_customer_list` | 客户搜索（姓名/编号/手机号，`search` / `page` / `page_size`） |
| | `wealth_assistant_customer_detail` | 客户完整画像（基本信息 / 资产 / 持仓 / 到期 / 推荐，`customer_id`） |
| `product_server` :3102 | `wealth_assistant_product_info` | 产品详情（风险/收益/期限；基金类自动附带基金详情，`product_id`） |
| | `wealth_assistant_product_search` | 产品搜索（`keyword` / `product_type` / `risk_rating`，分页） |
| | `wealth_assistant_fund_info` | 基金详情（基本信息/费率/持仓/净值/经理，`fund_code`） |
| | `wealth_assistant_nav_history` | 基金净值历史（走势分析，`product_id`；`dimension_type` quarter/year） |
| | `wealth_assistant_wealth_product` | 理财产品详情（预期收益/最低投资/期限，`product_id`） |
| | `wealth_assistant_market_news` | 市场新闻/行情摘要（市场观点与营销话术背景） |

## 目录约定

```
wealth-mcp/
├── .env.example              # 环境变量模板（场景侧由 start-mcp.sh 注入；独立运行时复制为 .env）
├── wealth_mcp/
│   ├── contract.py              # 信封 {ok,data,source,updatedAt} + 代码值 label 映射
│   ├── mapper.py                # 行内字段 → 契约字段（改名 + 单位/日期/代码转换）
│   ├── xlsx_raw.py              # raw xlsx 兼容解析（WPS 样式文件 openpyxl 兜底）
│   ├── datasource/
│   │   ├── base.py              # 数据源协议（客户 3 方法 / 产品 6 方法）
│   │   ├── rest.py              # Bank CRM REST（需配置 WEALTH_API_BASE_URL）
│   │   ├── excel.py             # Excel 数据源（阶段一，宽表/画像格式自动嗅探）
│   │   ├── profile_excel.py     # 画像区块格式解析 + 契约映射
│   │   ├── modules_excel.py     # 评测集多文件数据源（modules 模式）
│   │   └── bank_api.py          # 行内 API 适配器（阶段二，含内置默认配置）
│   ├── customer_server.py       # :3101，3 个工具
│   └── product_server.py        # :3102，6 个工具
├── scripts/
│   ├── make_templates.py        # 生成空白 Excel 数据模板（仅表头，无任何业务数据）
│   └── bank_api_config.example.json  # 行内适配配置样例
└── data/                        # 运行数据（gitignore，不入库；模板生成到这里）
```

## 数据模板（空白 Excel，不含任何业务数据）

**本仓库不携带任何模拟/样例业务数据**（不含客户信息、人名、机构名称）。请用模板
脚本生成空白 Excel，在表头下自行填入**已脱敏**的数据：

```bash
cd community/finance/workshop/mcp/wealth-mcp   # 开发仓真源（发布包内为 mcp/wealth-mcp）
pip install -r requirements.txt
python scripts/make_templates.py            # 生成到 data/（已 gitignore）
python scripts/make_templates.py /tmp/tpl   # 或指定输出目录
```

生成文件与数据源模式对应关系：

| 生成文件 | 数据源模式 | 说明 |
|---|---|---|
| `data/wealth.xlsx` | `excel` | 客户/产品宽表，10 个 Sheet（客户 / 客户活动* / 资产信息* / 持仓产品 / 到期产品 / 推荐产品 / 产品目录 / 基金详情* / 净值历史* / 市场新闻*，`*` 为可选），**列头即契约字段名**（CUST_NO / BAL / prd_nm / DUE_AMT …） |
| `data/wealth_profile.xlsx` | `excel`（画像格式自动嗅探） | 8 个画像区块 Sheet（基础画像 / 持仓分析 / 资金洞察 / 消费洞察 / 行为洞察 / 通话挖掘 / 三方存管洞察 / 基金投资洞察）+ 产品侧 4 个 Sheet |
| `data/modules/*.xlsx` | `modules` | 评测集多文件：8 个客户侧评测集（基础画像/持仓分析/资金洞察/消费洞察/行为洞察/通话挖掘/三方行管/基金投资洞察）+ 基金产品（124 字段宽表）/ 基金经理 / 基金和基金经理关系 |

### 填写规则

- **码值必须落在 `contract.py` 字典口径内**（CUST_LVL 0-4 / GNDR 1-2-9 / CUSTM_RSK 01-05 /
  MRG_ST 10-20-22-30-40 / HGHST_EDU 11~90），字典外的码只能回落裸码，模型读不懂；
  画像格式中风险评估等级取 DW002~DW007（无/低/中低/中/中高/高）、客户性别取 男/女。
- **脱敏红线**：禁止填入真实客户 PII（姓名、手机号、证件号、账号）；客户姓名建议用
  「客户A」「客户B」类占位标识，手机号用 138****0000 类占位格式；禁止真实机构名称
  （银行/基金公司/券商等），请使用虚构名称。本仓库提交历史同样不得包含此类数据。
- **热重载**：文件 mtime 变化自动重读，替换 Excel 无需重启服务。
- 客户/产品的 `id` = 所在 Sheet 行序号；按 `id` 或编号（CUST_NO / prd_no）查询均可。
- `*_label` 字段（CUST_LVL_CD_label 等）与前端兼容字段（id/name/phone/type/risk_rating…）
  由服务端自动派生，Excel 里不用填。
- 基金产品：产品目录中 `type_name` 列填「基金」，`prd_no` 直接用 6 位基金代码，
  并在「基金详情」「净值历史」两个可选 Sheet 里补该代码的记录。

### 画像区块格式说明

- **布局**：一个 Sheet 内纵向堆叠多个区块——区块标题行（仅 A 列）→ 表头行
  （A 列固定为「客户编号」）→ 数据行 → 空行分隔（`make_templates.py` 已按此骨架生成）。
- **规格外必补列**：「基础画像.客户人口特征」区块需补
  **客户ID（12 位）/ 客户姓名 / 客户手机号 / 客户级别代码** 四列（模板已含，注意脱敏）。
- **契约映射**（WealthPilot 前后端 / SKILL.md 零改动）：
  - 风险评估等级 DW002~DW007 → `CUSTM_RSK_LVL_CD` 01~05；
  - 风险评估测评状态（有效/已过期/未评测）→ `CUST_RSK_RT_VLD_DT`；
  - 客户最新持仓结构（产品分类汇总）→ `heldProducts`；AUM/资产大类 → `assetInfo`；
  - 近1月赎回明细中「理财到期」行 → `maturedProducts`；
  - 规格无推荐产品概念 → `recommendations` 恒为空（前端已兼容空态）；
  - 画像专属洞察（消费/转账/代发/行为/通话文本/三方存管/基金交易）聚合进
    `customer_detail._insights`，画像字段（投资经验/风险适配诊断/归属客户经理等）
    直接透传在 `customer` 上，供 agent 深度分析。
- **产品侧**：同文件中可并存宽表 Sheet（产品目录/基金详情/净值历史/市场新闻），
  产品 MCP 照常读取；产品数据源不受画像格式影响。
- **WPS 兼容**：openpyxl 解析失败（如 WPS 生成样式的 `Fill()` 报错）时自动降级
  raw XML 解析（`wealth_mcp/xlsx_raw.py`），单元格值不受影响。

### modules 模式（评测集多文件）

- 目录：`WEALTH_MODULES_DIR` 指定（默认本目录 `data/modules/`，相对 wealth-mcp 根解析）；
- 每个文件首行即表头（**扁平格式**，与画像区块格式不同）；客户侧各 Sheet 以
  **客户号** 列关联（画像模式下为「客户编号」列）；
- 客户侧文件：基础画像评测集 / 持仓分析评测集 / 资金洞察评测集 / 消费洞察评测集 /
  行为洞察评测集 / 通话挖掘评测集 / 三方行管评测集 / 基金投资洞察评测集（.xlsx）；
- 基金侧文件：基金产品.xlsx（124 字段宽表）/ 基金经理.xlsx / 基金和基金经理关系.xlsx，
  按英文字段名（FUND_CODE / F_INFO_FULLNAME / MANAGER_CODE …）读取；
- 客户姓名在 modules 模式下按 `客户{客户号}` 派生，原始文件可不含姓名列（天然免脱敏）。

## 安装与配置

```bash
pip install -r requirements.txt
cp .env.example .env    # 独立运行时才需要；场景侧经 agent/start-mcp.sh 启动则无需（脚本自动注入默认值）
```

| 变量 | 说明 |
|------|------|
| `WEALTH_DATA_SOURCE` | 数据源：`rest`（默认）/ `excel` / `modules` / `bank-api` |
| `WEALTH_API_BASE_URL` / `WEALTH_API_TOKEN` | `rest` 数据源的上游地址与凭证 |
| `WEALTH_EXCEL_PATH` | `excel` 数据源路径（默认 `data/wealth_profile.xlsx`，相对本目录） |
| `WEALTH_MODULES_DIR` | `modules` 模式目录（默认 `data/modules/`） |
| `WEALTH_BANK_API_CONFIG` | `bank-api` 模式的行内适配配置路径 |
| `CUSTOMER_MCP_PORT` / `PRODUCT_MCP_PORT` | 端口覆盖（默认 3101 / 3102） |

## 启动

```bash
cd community/finance/workshop/mcp/wealth-mcp   # 开发仓真源（发布包内为 mcp/wealth-mcp）
# 安装与环境变量见「安装与配置」

# 阶段一：Excel 数据源（先 python scripts/make_templates.py 生成空白模板并填入脱敏数据）
export WEALTH_DATA_SOURCE=excel
export WEALTH_EXCEL_PATH=data/wealth_profile.xlsx
python -m wealth_mcp.customer_server &       # :3101
python -m wealth_mcp.product_server &        # :3102

# 评测集多文件模式
export WEALTH_DATA_SOURCE=modules
export WEALTH_MODULES_DIR=data/modules       # 可选，默认 data/modules
python -m wealth_mcp.customer_server &
python -m wealth_mcp.product_server &

# Bank CRM REST（默认模式，需提供真实网关地址与凭证）
export WEALTH_API_BASE_URL=__YOUR_BASE_URL__
export WEALTH_API_TOKEN=__YOUR_TOKEN__
python -m wealth_mcp.customer_server &
python -m wealth_mcp.product_server &
```

健康检查：`curl http://127.0.0.1:3101/health`（返回 dataSource 与工具清单）。
端口用 `CUSTOMER_MCP_PORT` / `PRODUCT_MCP_PORT` 覆盖。

**WealthPilot 接入零改动**：先停掉 node 版，Python 版监听同样端口即可；
或经管理页「MCP 管理」把两条 server 的 URL 改到新地址（热配置，不用重启后端）。

## 阶段二：行内 API

行内接口确定后**只改配置不改代码**：

1. 复制 `scripts/bank_api_config.example.json` → `bank_api_config.json`，按行内接口文档调整：
   - `endpoints`：各能力的 method/path（未配置的能力调用时报 `ENDPOINT_NOT_CONFIGURED`）
   - `auth`：`bearer` / `header`（自定义 header 名）/ `none`
   - `unwrap`：行内响应包装（默认 ESB 风格 `retCode`/`retBody`）
   - `field_mapping`：行内字段 → 契约字段（**逐字段对照**，这是本阶段主要工作量）
   - `value_converters`：`fen_to_yuan`（分→元）、`date_compact`（YYYYMMDD→日期）、`risk_code_1to5`（1..5→两位码）
2. 启动：
   ```bash
   export WEALTH_DATA_SOURCE=bank-api
   export WEALTH_BANK_API_CONFIG=/path/to/bank_api_config.json
   python -m wealth_mcp.customer_server &
   python -m wealth_mcp.product_server &
   ```
3. 联调：与行内方约定测试环境端点后，先配置 `bank_api_config.json`，再经
   `curl :3101/health` 确认 dataSource 后逐工具 diff（Excel 数据 vs 行内数据
   对比同一批客户/产品的 9 个工具返回），字段对齐即可切换。

## 与 node 版的差异

- 参数名统一 snake_case（node 版为 camelCase：productId / riskRating / pageSize /
  fundCode），Java 侧 WealthMcpClient 传参键名已同步；node 契约调用方需按新参数名适配；
- server 版本号 3.0.0；`/health` 增加了 `dataSource` 字段便于运维确认当前数据源；
- 行内阶段二的能力（配置化字段映射、单位/日期/代码值转换）为 Python 版新增。

## 安全

- 密钥不入库：`.env`（真实 token）与 `bank_api_config.json`（行内鉴权配置）已在 `.gitignore` 排除，仓库仅含 `.env.example` 与 `scripts/bank_api_config.example.json` 样例
- 不携带业务数据：`data/` 由 `scripts/make_templates.py` 生成空白模板，填入必须脱敏（红线见「数据模板」），仓库与提交历史均不得含真实客户 PII / 真实机构名称
