# 金融 Agent 构建器

| 中文名称 | 金融 Agent 构建器    |
| ---- | --------------- |
| 英文名称 | finance-builder |

本目录存放用于**构建、生成、验收或迭代 Agent** 的工程化系统真源。Builder 可以组合
Skill、MCP 和 Tool，但其主要交付物是 Agent、Agent 配置、训练数据或构建与验收报告，
因此不归入单一的 `skills/`、`mcp/` 或 `tools/` 分类。

## 当前资产

| 目录 | 发布包 | 中文名称 |
|------|--------|----------|
| base | `openjiuwen-finance-builder-base` | 金融 Builder 公共基础能力 |
| intent-agent-builder | `openjiuwen-finance-intent-agent-builder` | 意图智能体构建器 |
| scheduling-agent-builder | `openjiuwen-finance-scheduling-agent-builder` | 日程智能体构建器 |
| task-discovery-agent-builder | `openjiuwen-finance-task-discovery-agent-builder` | 多源检索与知识图谱概念机（1030 候选；独立环境） |

另有 [银行外呼对话管理概念机](./dialogue-management-builder/README.md)（发布候选），对应分发包 `openjiuwen-finance-dialogue-management-builder`。

## 发布说明

联合版本、能力边界、临时风险例外和正式标签前提统一记录在
[Finance Builder Release Notes](./RELEASE_NOTES.md)。

## 目录约定

```text
<builder-name>/
├── README.md        # 必填：用途、依赖、输入输出和使用方式
├── pyproject.toml   # Python 工程（如适用）
├── src/             # 实现
├── tests/           # 测试
├── examples/        # 可运行示例
└── docs/            # 架构、部署和使用文档
```

## 与场景的关系

场景需要复用 Builder 时，在 `scenario/<场景>/builder/` 中维护引用文件；Builder 实现只在
本目录保留一份，避免场景侧产生长期副本。

## 贡献说明

1. 不提交密钥、未脱敏业务语料、日志、缓存或本地运行产物。
2. README 必须说明支持范围、未实现能力和验证方式。
3. 遵循仓库 [贡献指南](../../../../CONTRIBUTING.md)。
4. 发布内容和已知限制以 [Finance Builder Release Notes](./RELEASE_NOTES.md) 为准。
