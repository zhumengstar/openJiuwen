# <中文名称>智能体

> 本文件是 **Agent（智能体实现）** 资产的标准 README 模板。  
> 当 `scenario/<scenario-name>/agent/` 有实质内容（非仅 `.gitkeep`）时必须提供本文件。  
> 仓库级要求另见根目录 [`AGENT_GUIDELINES.md`](../../../../../AGENT_GUIDELINES.md)（含 `metadata.json`）。

| 中文名称 | `<中文名称>智能体`           |
| ---- | --------------------- |
| 英文名称 | <scenario-name>-agent |

`<一句话：本 Agent 做什么。>`

## 基本功能

- `<如：ReAct 对话、工具调用、流式输出>`
- `<如：加载指定 Skill / MCP>`

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | `<如：备课助手对话入口>` |
| 触发方式 | `<HTTP API / CLI / 嵌入 DryRun>` |
| 输入 | `<用户消息、附件、会话 ID>` |
| 输出 | `<流式回复、结构化 JSON、副作用>` |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `<agent/…>` | 对话编排、规则、HTTP |
| workshop 精品真源 | `community/education/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | `*.ref.yaml`（如有，位于 skill/mcp/tools 子目录） | 指向 workshop 资产 |
| 验收 | `testcase/` 或本目录测试 | UT / E2E |

## 目录结构

```
agent/
├── README.md
├── metadata.json          # 建议：符合 AGENT_GUIDELINES
├── .env.example
├── <源码目录>/
├── scripts/               # 可选：deploy / stop / verify
└── testcase/              # 可选
```

## 快速开始

```bash
cd community/education/scenario/<scenario-name>/agent
cp .env.example .env
# 填写模型与上游服务地址

# 安装与启动
# <命令>

# 验收
# <curl 探针或测试脚本>
```

## 配置与安全

- 禁止提交 API Key；仅使用 `.env.example` 说明变量名
- 解析/模型类能力尽量经 MCP 或远端服务，避免把敏感 prompt 硬编码入库
- **学生姓名、学号、成绩等 PII 语料必须脱敏后方可入库**
