# stock-risk-assessment — 组合风险评估 Agent

| 中文名称 | 股票池组合风险评估引擎                         |
| ---- | ----------------------------------- |
| 英文名称 | stock-risk-assessment / risk_engine |

基于 CAPM 的组合 Alpha/Beta 计量与风险拆解引擎；Web 演示在同场景 `../dryrun/`（端口 5200）。与 `entity-risk-logistic-model`（主体违约 Logistic）互补。

## 基本功能

- CAPM Alpha/Beta：OLS + Newey-West 稳健回归
- 系统性 vs 非系统性风险拆解；滚动窗口 α/β 时序
- 百分制组合评分（Alpha / Beta / 稳定性）与三档调仓建议
- 数据源：akshare（A 股）、yfinance（美/港股），见 `risk_engine/config.yaml`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 量化/资管持仓复盘与风险计量 |
| 触发方式 | DryRun Web / 引擎 API |
| 输入 | 持仓代码与权重、基准、起止日期、窗口 |
| 输出 | Alpha/Beta/R²、评分、风险拆解、调仓建议、Excel 报告 |


## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | 本目录源码 | 对话编排 / 规则 / 服务入口 |
| workshop 精品真源 | `community/finance/workshop/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | `../skills|mcp|tools/*.ref.yaml`（如有） | 指向 workshop 资产 |
| 验收 | `testcase/` 或本目录测试 | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── .env.example
└── risk_engine/
    ├── capm_calculator.py
    ├── risk_decomposer.py
    ├── rolling_window.py
    └── config.yaml
```

## 快速开始

```bash
cd community/finance/scenario/stock-risk-assessment/dryrun
# 见 dryrun/README.md（默认端口 5200）
```

场景总览见 [`../README.md`](../README.md)。

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 演示语料须脱敏，禁止真实客户 PII / 生产地址入库
