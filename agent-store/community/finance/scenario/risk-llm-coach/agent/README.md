# 银行风控智能交互编排

| 中文名称 | 银行风控智能交互编排            |
| ---- | --------------------- |
| 英文名称 | risk-llm-coach-agent |

自然语言交互编排核心：客户用一句话提出风险诉求，系统识别意图并路由到 6 个银行风控引擎（同仓 scenario 兄弟工程），触发「模拟数据生成 → 计量评估 → 结果讲解」。

## 基本功能

- **意图路由**：基于 `engines.yaml` 关键词加权评分离线路由，消息中的数量词映射到引擎默认规模字段（如 `n_samples`）
- **大模型精化（可选）**：将规则预选与客户诉求交给 OpenAI 兼容接口，返回 `{engine_id, params_override}` 覆盖规则结果，调用失败自动沿用规则结果
- **引擎执行**：`multiprocessing(spawn)` 隔离子进程执行引擎，单引擎单进程，规避模块同名与依赖差异冲突，经 `job.json` 传递 engine + params
- **结果讲解**：统一 schema 输出（`summary_rows` / `sections` / `narrative` / `charts`），大模型生成自然语言总结，未配置时回退本地模板
- **业务文档读取**：`docreader.py` 读取引擎业务介绍 / 算法规格文档，供前端展示公式与代码映射

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 面向银行风险管理的自然语言交互编排入口，统一调度 6 个风控计量引擎 |
| 触发方式 | HTTP API（DryRun 后端 `../dryrun/backend/app.py` 调用 `coordinator.handle_message`）/ CLI 冒烟 |
| 输入 | 客户自然语言诉求（如「分析流动性覆盖率 LCR 是否达标」）、会话上下文 |
| 输出 | 路由引擎与参数、指标卡片、结构化章节、计算过程摘要、PNG 图表与业务文档 |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/coach/` | 注册表路由、引擎执行、对话编排、大模型讲解与文档读取 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | 无（未引用 workshop 资产） | 编排逻辑为目录内自实现 |
| 验收 | `../testcase/ut/` | UT / 集成测试 |

## 目录结构

```
agent/
├── README.md
└── coach/                    # 编排核心
    ├── engines.yaml          # 引擎注册表（关键词/默认参数/路径，外置配置）
    ├── registry.py           # 注册表加载 + 关键词规则路由
    ├── executor.py           # 引擎执行器（子进程，统一 JSON 结果）
    ├── runner.py             # 子进程管理（run_engine）
    ├── coordinator.py        # 对话编排（handle_message）
    ├── llm.py                # 大模型路由精化 / 结果讲解（含回退）
    ├── report.py             # 结果统一 schema 组装
    └── docreader.py          # 引擎业务逻辑文档读取
```

## 快速开始

```bash
cd community/finance/scenario/risk-llm-coach
pip install -r requirements.txt

# 安装与启动（Web 交互演示）
cd dryrun && pip install -r requirements.txt && ./start.ps1
# 浏览器打开 http://127.0.0.1:5306/

# 验收：引擎全链路冒烟（六引擎逐一）
cd ../agent && python -m coach.executor --engine liqrisk --artifacts ../output/smoke
```

## 配置与安全

- 引擎注册表（关键词、默认参数、路径）外置于 `coach/engines.yaml`，不在代码中硬编码
- 大模型配置仅放在 `.env`（参考 `../dryrun/.env.example`），禁止提交 API Key；未配置时回退本地规则与模板
- 全部下游引擎依赖模拟数据，大模型路由与讲解仅作辅助，不替代任何监管口径
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库（按项目脱敏规范）
