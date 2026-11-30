# AI 原生对公信贷系统

| 中文名称 | AI 原生对公信贷系统 |
| ---- | --------------- |
| 英文名称 | corporate-credit-demo |

面向对公信贷授信全链路的 AI 原生多智能体演示工程：以「元调度智能体 + 8 类专业智能体」协同，替代传统 BPM 固定流程，实现尽调、进件、风控、财务核验、押品管理、放款核准的智能体自主作业与人工兜底协同。

## 基本功能

- 自然语言发起授信申请，元智能体自动拆解任务目标与动态调度
- 尽调智能体编队：工商采集、财报解析、舆情司法穿透、尽调报告生成
- 进件核验：材料完整性/一致性校验，缺件自动生成补件清单
- 风控评审编队：信用评分、反欺诈核验、合规刚性校验
- 财务核验：财报真实性核验、现金流与还款能力测算、财务审核意见
- 抵质押物风险管理：押品准入、估值、抵押率、覆盖率与处置回收测算
- 放款核准：核保条件校验、合同要素校验、生成放款指令与凭证
- 全链路可审计溯源：决策归因、工具调用记录、数据来源全程留痕

## 业务场景

| 维度 | 说明 |
|------|------|
| 目标用户 | 对公客户经理、风险审批人员、财务审核人员 |
| 典型触发 | 客户经理输入「XX 企业申请 N 万元贷款」 |
| 金融子域 | 对公信贷 / 公司金融 |
| 输入 | 企业名称 + 贷款需求 + 模拟企业数据集 |
| 输出 | 尽调报告、审批意见书、放款凭证、全链路溯源报告 |

## 本目录资产

| 子目录 | 状态 | 说明 |
| --- | --- | --- |
| `agent/` | 有内容 | 智能体集群与编排引擎实现 |
| `dryrun/` | 有内容 | 可运行 Web 演示（Flask 后端 + 前端工作台） |
| `dataset/` | 有内容 | 3 家模拟企业（低/中/高风险）与规则配置 |
| `doc/` | 有内容 | 架构与合规审计设计文档 |
| `testcase/` | 有内容 | 测试用例说明 |
| `skills/` | 空 | 预留（信贷 Skill 可下钻至 workshop） |
| `mcp/` | 空 | 预留 |
| `tools/` | 空 | 预留 |
| `model/` | 空 | 预留 |

## workshop 引用

- skill：无（本 Demo 自带内嵌工具实现）
- mcp：无
- tool：无

## Swarm 多智能体协同与社区拉取

本 Demo 内置一个可运行的本地 Swarm 协同层（[`agent/swarm.py`](agent/swarm.py)），以「讨论室 + 主持人 + 参与者 + A2A 消息 + 决策汇聚」组织 8 类智能体协同，替代固定顺序调用，无需额外运行时即可跑通。

如需接入 openJiuwen 真实 JiuwenSwarm 运行时（本仓库不分发其源码，由部署方在受控环境提供）：

1. 安装运行时依赖：`pip install openjiuwen==0.1.16`
2. 在 `pyproject.toml` 声明入口：

   ```toml
   [project.entry-points."jiuwenswarm.extension_search_paths"]
   corporate-credit = "swarm_extension"
   ```

3. [`swarm_extension/`](swarm_extension/) 下的 `manifest.json` / `extension.yaml` / `profiles.py` 声明 direct、room_participant、room_host 三类 Profile，供运行时热加载装配。

## 如何运行

优先查看 [`dryrun/README.md`](dryrun/README.md)。核心依赖为 Python + OpenAI 兼容大模型接口，配置 `.env` 后启动 Flask 服务即可在浏览器中发起授信申请并查看全链路报告。

> ⚠️ 密钥安全：`.env` 仅供本地演示，**严禁将真实 API Key 提交到仓库**。如需提交示例配置，请使用 `.env.example` 并以 `__YOUR_API_KEY__` / `__YOUR_BASE_URL__` / `__YOUR_MODEL_ID__` 占位。