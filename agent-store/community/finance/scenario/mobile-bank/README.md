# 手机银行

| 中文名称 | 手机银行         |
| ---- | --------------- |
| 英文名称 | mobile-bank |

基于多智能体与工作流编排的手机银行转账助手场景，覆盖转账汇款全流程、意图识别、多路召回检索与语音交互，配套 DryRun 演示环境与自动化测试工具链。

## 基本功能

- 转账汇款主流工作流
- 主控多智能体编排与会话管理
- 主控/转账意图识别
- 多路召回混合检索
- 语音交互
- DryRun 端到端演示
- 测试工具链

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 手机银行智能助手的研发/测试人员、智能体平台配置人员 |
| 典型触发 | 用户在手机银行 App 发起转账、查询，或插入闲聊/理财/贷款等意图切换对话 |
| 金融子域 | 零售银行 / 转账汇款 / 智能客服 |
| 输入 | 用户自然语言（文本/语音）、收款人姓名/昵称/卡号尾号、转账金额、会话历史 |
| 输出 | 意图识别结果、转账要素确认话术、多轮对话响应、转账执行/异常提示 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 手机银行 v1.0/v2.0 工作流与多智能体资产（.jsonl），详见其 README |
| `dryrun/` | 有内容 | DryRun 演示环境（前后端 + Docker 一键部署），详见其 README |
| `skills/` | 空 | — |
| `mcp/` | 空 | — |
| `tools/` | 仅引用 | `*.ref.yaml` → `workshop/tools`（agent-auto-test-platform、test-case-generate） |
| `dataset/` | 空 | — |
| `model/` | 空 | 模型以集成声明内嵌于 agent 资产（.jsonl 的 model/provider 资源） |
| `doc/` | 空 | — |
| `testcase/` | 有内容 | 场景侧测试套件（UT/E2E 运行入口），详见其 README |
| `workflow/` | 有内容 | 其他贡献者维护的工作流资产 |

## workshop 引用

- skill: 无
- mcp: 无
- tool: `agent-auto-test-platform`、`test-case-generate`

## 如何运行

优先查看 [`dryrun/README.md`](./dryrun/README.md)。
