# agent - openJiuwen 智能体平台导入资产

| 中文名称 | 手机银行智能体      |
| ---- | -------------- |
| 英文名称 | mobile-bank-agent |

本目录存放 [openJiuwen](https://gitcode.com/openJiuwen) 智能体平台可导入的**工作流**与**多智能体**资产文件（`.jsonl` 格式）。

## 基本功能

- 手机银行 v1.0：主控多智能体 + 转账汇款工作流 + 意图测试工作流
- 手机银行 v2.0：多路召回混合检索 + 主控/转账意图识别 + 意图测试工作流
- 资源类型含 controller/workflow/tool/model/provider，可导入 agent-studio

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | openJiuwen 智能体平台配置人员 |
| 典型触发 | 登录 agent-studio，选择「导入资产」上传对应 `.jsonl` |
| 金融子域 | 手机银行（[`../`](../) `mobile-bank`） |
| 输入 | 脱敏后的 `.jsonl` 工作流/多智能体配置 |
| 输出 | 可运行的手机银行 Agent 与工作流（需重新关联模型/workspace） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | 本目录 `.jsonl` 资产 | 工作流/多智能体编排（可导入 agent-studio） |
| workshop 精品真源 | `workshop/tools/`（agent-auto-test-platform、test-case-generate） | 工具实现唯一源，本目录不维护副本 |
| 本目录引用声明 | [`../tools/*.ref.yaml`](../tools/) | 指向 workshop 工具资产 |
| 验收 | [`../testcase/`](../testcase/) | UT / E2E 测试入口 |

## 目录结构

```
agent/
├── mobile-bank-1.0/     # 手机银行 v1.0 资产（主控多智能体 + 转账汇款工作流 + 意图测试工作流）
├── mobile-bank-2.0/     # 手机银行 v2.0 资产（多路召回 + 主控/转账意图识别 + 意图测试工作流）
└── README.md
```

## 资产类型

每个 `.jsonl` 文件按行存储独立资源，一行一个 JSON 对象，导入时由 agent-studio 逐行解析。资源类型包括：

| `resource_type` | `resource_level` | 说明 |
|---|---|---|
| `controller` | 1 | 多智能体主控（顶层入口） |
| `workflow` | 1 / 2 | 单工作流（level 1 为顶层工作流，level 2 为子工作流） |
| `tool` | 2 | 工具节点（如多路检索、知识库） |
| `model` | - | 模型集成声明（示例大模型A、示例大模型C 等） |
| `provider` | - | 模型服务提供方（云端模型服务、import-default 等） |

## 快速开始

1. 登录 openJiuwen智能体平台
2. 进入目标工作空间
3. 选择「导入资产」→ 上传对应的 `.jsonl` 文件
4. 按提示完成模型集成、知识库等外部依赖的重新关联

## 配置与安全

资产已脱敏，以下字段导入后需在 openJiuwen智能体平台 中重新配置：

- `workspace_id` / `project_id` / `domain_id`：已清空，需重新关联到目标工作空间
- `service_key` 中的 `integration_id`：已清空（保留 `integration::<模型名>` 结构），需重新绑定模型集成
- `system_prompt` / 业务 `template_content`：已替换为 `__YOUR_PROMPT__` 占位符，需自行填充业务 prompt
- `model_deployment_id` 等模型部署引用：已替换为 `__YOUR_MODEL_DEPLOYMENT_ID__` 占位符，导入后需手动重选模型部署

安全约定：资产内不含任何密钥与真实客户数据；导入配置时产生的 API Key 等仅保存在平台侧，禁止回填到本仓。

## 子目录说明

- [`mobile-bank-1.0/`](./mobile-bank-1.0/) — 1.0 版本，转账汇款主流工作流 + 主控多智能体
- [`mobile-bank-2.0/`](./mobile-bank-2.0/) — 2.0 版本，引入多路召回混合检索与意图识别独立工作流

详见各子目录 README。
