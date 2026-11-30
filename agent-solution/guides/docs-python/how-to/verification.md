---
title: 验证你写的 Agent
description: 从 unit/semantic 到 upgrade rerun 的六层验证；每层证明什么、用什么命令、哪些结论不能互相替代
audience: ai-coding
status: verified
snippets: ../snippets/verification-evidence.yml
---

# 验证你写的 Agent

## 适用场景 / 不适用场景

**适用**：写完一个 Agent 或改完一处装配，要系统地确认它真的能用，而不是"导入没报错"。

**不适用**：

- 起环境、跑起来看一眼 —— 用 [安装、检查与启动](setup-and-run.md)。
- 部署到服务并切流量 —— 见 [部署与切换](deployment.md)。

## 最小装配契约

六层验证从内到外进行，每层证明的事不同：

| 层 | 回答的问题 | 需要凭据吗 |
|---|---|---|
| Unit / Semantic | Agent、Tool、Rail、DAG 和业务规则本身是否正确 | 构造期不需要；真实推理需要 |
| Assembly | import 闭包、资源登记、Handler、配置和组合根是否正确接线 | 不需要 |
| Contract | 自定义 SPI 是否遵守输入输出、并发、取消、错误与资源释放契约 | 视目标 adapter |
| Wire | 真实 A2A、REST 或 SSE 字节、状态和错误形态是否正确 | 确定性 Handler 不需要模型 |
| Deploy | 真进程、真 socket、就绪、排水、重启与多副本边界是否成立 | 视场景 |
| Upgrade rerun | 依赖或 runtime 升级后上述结论是否仍成立 | 与原验收环境相同 |

统一顺序是：

```text
unit/semantic → assembly → contract（有 SPI 时）→ wire → deploy → upgrade rerun
```

没有自定义 SPI 时可以跳过 Contract，但不能用 Unit 或 Assembly 代替 Wire。`examples/` 的覆盖范围因目录而异：语义类型骨架主要覆盖前两层，协议闭环还覆盖进程内或真实 socket 的 Wire；以测试名和实际命令为准。

## 能力点逐个展开

### Unit / Semantic 与 Assembly

```bash
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
cd examples/react && PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests
```

它逐项断言：语义层不依赖 runtime 与 Web 框架（AST 检查分层红线）、工具执行体的纯函数行为、使用占位凭据能否完成构造、配置取值顺序、运行资源登记与重复登记语义、Handler 是否走对执行入口、A2A 卡片是否带上配置声明的技能项。

**这些服务示例的装配测试不调用真实模型**：构造期仍会校验 key 或 endpoint，测试使用占位值满足配置校验。
DeepAgent 服务示例的宿主配置在开启证书校验时还要求证书路径；这不是所有 Core 调用的统一限制，详见
[DeepAgent 指南](deepagent.md)。自定义 Provider 的构造器可能连接外部服务，不能据此推断所有装配过程都不出网。

### Contract

实现 `AgentHandler`、`RestChannel`、SkillHub 或高级基础设施端口时，按[契约测试矩阵](../spi/contract-testing.md)覆盖正常、异常、并发、超时、取消、续接、重启、幂等和资源释放。测试替身只能固定输入，不能替代真实目标框架或后端的契约运行。

### Wire、Deploy 与 Upgrade rerun

真实推理循环、真实工具调用、HITL 续接、远端联调都需要凭据与网络，按各指南的「端到端校验」执行，不进自动化门禁。

**不要把需要凭据的用例混进装配门禁**：CI 里没有凭据，混进去必挂，然后整套门禁就会被人加 skip 绕过去，最后什么都验不到。

### 各层不可互相替代

装配门禁全绿证明不了真实模型跑得通；一次端到端跑通也证明不了边界条件——那是单测的职责。宣称某个能力可用时，说清楚是哪一层的证据。

### 评估与优化 Agent

代码是否正确与答案质量是否改善是两个检查目标。质量评估使用
`openjiuwen.agent_evolving` 的 `Case`、`EvaluatedCase`、`BaseEvaluator` 和 `MetricEvaluator`，
自定义评分实现 `Metric`。例如先用确定性指标验证评分口径：

```python
from openjiuwen.agent_evolving.evaluator.metrics import ExactMatchMetric

metric = ExactMatchMetric(normalize=True)
assert metric.compute(" READY ", "ready") == 1.0
assert metric.compute("failed", "ready") == 0.0
```

完整优化流程先准备独立的训练集与验证集，再把 `Updater` 和 `BaseEvaluator` 传给 `Trainer`，
调用 `train(agent=..., train_cases=..., val_cases=..., num_iterations=...)`。
Trainer 是同步入口，不应直接阻塞服务事件循环；大规模评估放在独立进程或作业中执行。
`checkpoint_dir/resume_from` 保存的是优化过程的状态，不能代替在线会话 checkpoint。

自定义优化器通常继承 `BaseOptimizer`，由 `SingleDimUpdater` 或 `MultiDimUpdater` 统一驱动；
也可直接实现 `Updater`。记录原始模型、数据集、指标、预算和更新结果，并在未用于优化的数据上验收。
`bind` 没有匹配到可优化 Operator 时不会证明优化成功，应检查实际绑定数和评估结果。
扩展实现义务见 [基础设施 SPI](../spi/infrastructure.md)。

`openjiuwen.rsi` 还提供 `AutoHarnessOrchestrator` 等代码或 Harness 迭代优化入口，
需要独立的工作区、模型、评估器和预算；不能把示例任务或某个论文/代码模板当作所有 Agent 的必选步骤。

### 记录什么

每次验证记录：依赖与 runtime commit、执行命令、通过与跳过数量、跳过原因、原始 wire 结果、重启/多副本结论、未覆盖面和升级重跑范围。跳过原因要具体到缺什么依赖，不能只写 skipped。[`verification-evidence.yml`](../snippets/verification-evidence.yml) **仅作为验收记录模板**，不合并到应用配置。

## 配置项参考

本页无运行配置。与验证相关的环境开关：

- **`RUNTIME_ROOT`**：runtime 检出路径，各工程用它拼 `PYTHONPATH`。
- **`LLM_API_KEY` / `LLM_API_BASE`**：真实模型档需要；装配门禁用占位值。
- **`LLM_VERIFY_SSL` / `LLM_SSL_CERT`**：DeepAgent 的证书校验开关与证书路径。

## 坑位与排错

**注意：能力状态要分级表述。** 「有类」「有测试」「有装配」「真跑通」是四件事，用「已接线并验证」「已实现但需装配」「不由 runtime 承载」这类分档说法，不把孤立组件写成产品能力。

**注意：替身报告不能复用。** 两个框架用同一份确定性替身跑出的结果，不能说明两个框架都通过。

**排错：本机通过、CI 失败** —— 用例依赖了本机才有的凭据或服务，应移出装配门禁。

**排错：门禁全绿但真实环境报错** —— 正常，两层证明的事不同；去看对应指南的端到端校验小节。

## 端到端校验

九个示例工程一次跑完（包括独立最小工程）：

```bash
export RUNTIME_ROOT=/path/to/agent-solution/common/agent-runtime-ext-python
for p in minimal-agent-service react workflow deepagent versatile a2a rest interactive deepseek; do
  (cd examples/$p && PYTHONPATH=src:$RUNTIME_ROOT python -m pytest -q tests)
done
```

预期九个工程全部通过且无跳过。任一工程失败时，先看是分层红线被破（语义层引入了 runtime 依赖）还是签名漂移（`openjiuwen` 版本变了）。

## API 锚点（包内符号，按依赖可查）

本页不绑定公开 API。

## See also

- [安装、检查与启动](setup-and-run.md)
- [部署与切换](deployment.md)
- [Agent 开发路径](agent-development-path.md)
