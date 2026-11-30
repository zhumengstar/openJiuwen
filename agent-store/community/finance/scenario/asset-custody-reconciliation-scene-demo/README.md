# asset-custody-reconciliation-scene-demo — 资产托管对账场景演示

| 中文名称 | 资产托管对账场景演示 |
| ---- | ---- |
| 英文名称 | asset-custody-reconciliation-scene-demo |

> ⚠️ **合规与边界声明**：本资产仅用于教学/演示/方案走查，**不可接入真实数据或真实资金指令**。`scenario/asset-custody-reconciliation-demo/dryrun/` 携带的均为脱敏编排的演示快照（估值净值走固定公式、对账任务恒返回 `matched`、头寸差异为手工编排，数字无业务含义）；演示实现未做生产级安全加固，**只可在本机或内网演示环境启动，不要暴露到公网**。

面向资产托管对账场景的 Agent 自动化演示工程：以 FastAPI 演示系统（`scenario/asset-custody-reconciliation-demo/dryrun/`：AAS 托管账务管理系统 :8000 + Webmail Mock 邮件系统 :18081）承载业务流程与页面形态，对账 Skill 实体维护在 workshop 组合包（`community/finance/workshop/skills/asset-custody-reconciliation-scene-demo/`，4 个子 Skill，本目录经 `skills/*.ref.yaml` 引用声明加载），提供"邮件取件 → PDF 确认单解析 → 指令匹配 → 浏览器自动化认领回填提交"的端到端托管对账演示。

## 基本功能

- 演示系统：指令管理全生命周期状态流转（`pending` → `pending_submit` → `pending_review` → `approved` → `executed`，支持拒绝/撤销）与批量自动处理 API
- 演示系统：三方对账头寸核对（含编排差异，用于讲"不一致"）、投资组合 / 交易 / 估值 / 养老金支付 / 报表中心等业务页面
- Skill 链路：检查待认领指令 → 下载邮件附件 → 两阶段解析 PDF 确认单 → 指令匹配（组合 + 金额 + 日期）→ 认领回填份额/手续费 → 上传附件 → 提交（Playwright 单会话完成）
- Skill 能力：字段级数据比对（金额/份额/手续费，容差机制 + 差异报告）；未匹配附件的指令标记"待人工处理"，不越权替人判断

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 资产托管/运营条线对账人员、演示讲解人 |
| 典型触发 | 券商/投资机构每日推送申购确认单邮件，托管方需认领指令、核对确认份额与手续费后提交审核 |
| 金融子域 | 资产托管 / 托管运营对账 |
| 输入 | AAS 待认领指令（演示快照）；Webmail Mock 确认单邮件（6 封，附件锚定 2026-07-21） |
| 输出 | 指令状态流转（待认领 → 待审核）、字段级差异报告、未匹配清单 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `dryrun/` | 有内容 | 可运行演示系统：AAS 托管账务管理系统（FastAPI + React，:8000）与 Webmail Mock（:18081）；依赖与启动详见 [dryrun/README.md](dryrun/README.md) |
| `skills/` | 有内容 | 4 个 `*.ref.yaml` 引用声明，指向 workshop 技能组合包（本目录不维护副本） |
| `agent/` `dataset/` `doc/` `mcp/` `model/` `testcase/` `tools/` | 空 | 预留 |

## workshop 引用

- skill: [`../../workshop/skills/asset-custody-reconciliation-scene-demo/`](../../workshop/skills/asset-custody-reconciliation-scene-demo/README.md)（组合包，4 个子 Skill：`investment-reconciliation` 全流程编排 / `email-client` 邮件客户端 / `pdf-parser` PDF 确认单解析 / `data-comparison` 数据比对；引用声明见 `skills/*.ref.yaml`）
- mcp: 无
- tool: 无

## 如何运行

演示分两步：**先起演示系统，再由 Agent 平台加载 workshop Skill 执行**。Skill 不在演示机上手工运行，也不随服务一起启动。

### 第一步：启动演示系统

```powershell
cd dryrun
.\start_services.ps1
```

- AAS 托管账务管理系统：http://localhost:8000（交互式 API 文档在 [/docs](http://localhost:8000/docs)）；Webmail Mock：http://localhost:18081
- `start_services.ps1` 需管理员 PowerShell；也可按 [dryrun/README.md](dryrun/README.md) 手动 `pip install -r requirements.txt` + `uvicorn` 启动
- 前端为 React 源码，首次运行需构建：`cd dryrun/aas-system/frontend && npm install && npm run build`（产物 `dist/` 由后端托管，无需常驻 Node 服务）
- 演示账号见 `dryrun/aas-system/data/users.json`；**指令认领与邮件环节固定用 `User-01`**（其余账号 Webmail 收件箱为空）

### 第二步：Agent 平台运行 Skills

1. **安装 Skill**：将 workshop 组合包下 4 个子 Skill 导入 Agent 平台（如 JiuwenSwarm），平台按各自 `SKILL.md` 注册触发条件与执行步骤。
2. **平台环境依赖**：`pip install playwright pdfplumber openai pandas openpyxl pyyaml python-dotenv`，并执行 `playwright install chromium`。
3. **唯一必填配置**：workshop 侧 `pdf-parser/config/.env` 的 `AI_API_KEY`（OpenAI 兼容大模型凭据）；邮箱配置已内置 Webmail Mock 演示账号，无需修改。
4. **对话框触发**：`执行 2026-07-21 的主机对账`（全流程）；首次演示建议要求以 `--dry-run` 预演，只检查与匹配、不实际认领提交。

### 演示要点（易踩坑）

- **锚定日期 2026-07-21**：附件文件名、邮件过滤与匹配逻辑都锚在该日期，触发口令别顺手说"今天"
- **待认领队列为空时 Skill 直接结束**（设计如此，不是故障）：演示前在「指令管理」按状态筛 `pending` 确认非空
- **`AI_API_KEY` 未替换成真实 Key** → PDF 解析全失败 → 指令全部"待人工处理"；现象不是配置报错，先单独跑一次 pdf-parser 验证
- **讲差异用「三方对账 - 头寸核对」**：「对账管理」页恒为全部一致（编排产物）
- **反复演示**：`init_data.py` 只重置组合/交易/估值/对账/养老金 5 类、**不含指令**；指令用 `instructions.json` 备份还原，或用 `--instruction-id` / `--limit` 控制单轮处理范围

> Skill 工作流、参数与已知陷阱的完整说明见 workshop 各子 Skill 的 `SKILL.md`（入口：[组合包 README](../../workshop/skills/asset-custody-reconciliation-scene-demo/README.md)）；演示系统依赖与前端构建见 [dryrun/README.md](dryrun/README.md)。

## 许可证

MIT
