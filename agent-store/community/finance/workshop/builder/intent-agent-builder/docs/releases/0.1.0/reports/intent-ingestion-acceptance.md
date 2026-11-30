# 0.1.0 Intent Ingestion Agent 测试验收报告

## 1. 验收结论

Intent Ingestion Agent 0.1.0 的源码、公开 Python 调用契约、openJiuwen Runtime 适配、
本地持久化、首次验收、人工修订和正式结果交付已通过当前范围的自动化测试。

工程验收结论：**通过，存在已知限制**。

该结论表示当前实现满足 FEAT-001～FEAT-010 的工程行为要求，不表示任意业务 Intent
清单都会通过业务验收，也不表示生产部署、性能容量或模型准确率已经完成验收。

## 2. 验收对象

| 项目 | 内容 |
| --- | --- |
| 验收对象 | Intent Ingestion Agent `0.1.0` 候选实现 |
| 功能实现提交 | `2880974c39f5e9252794f5a6ee5937e4baf1ebe1` |
| 部署态复验提交 | `41cb8646d6b6c73195875359496b23729adf2b21` |
| 部署态复验说明 | `test(intent-ingestion): add runtime deployment e2e` |
| 验收日期 | 2026-07-31 |
| Python | 3.11.15 |
| openJiuwen agent-core | 0.1.16 |
| openJiuwen Runtime Service | 0.1.0 |
| openpyxl | 3.1.5 |
| pytest | 8.4.2 |

## 3. 验收范围

本次验证以下能力：

1. 读取 CSV/XLSX Intent 清单并校验必要字段；
2. 加载缺省或用户提供的 Layer 分层原则；
3. 检查 Layer 树的层数、父节点、路径和重复节点；
4. 使用两阶段语义检查发现候选并严格复核冲突；
5. 返回证据、问题位置和可操作建议；
6. 保存输入版本、验收基线、检查轮次和用户判断；
7. 支持人工判断、提交完整修订和中断后恢复；
8. 汇总验收结论，并只在通过后生成正式结果；
9. 通过自然语言或结构化参数调用同一个在线 Agent；
10. 接入 openJiuwen AgentApp 的 `/health` 和 `/query` 契约。

## 4. 自动化测试结果

执行命令：

```powershell
$env:PYTHONUTF8 = "1"
python -m pytest community/finance/workshop/builder/intent-agent-builder/tests/intent_ingestion `
  -q -p no:cacheprovider `
  --basetemp <writable-test-directory>
```

结果：

```text
114 passed, 14 warnings in 70.09s
```

14 条警告来自 openJiuwen Runtime、FastAPI 和 Pydantic 的上游弃用接口。测试没有失败、
跳过或未收集项。

### 4.1 Feature 覆盖

| Feature | 验收重点 | 主要自动化证据 | 结果 |
| --- | --- | --- | --- |
| FEAT-001 | 接收清单、校验输入、创建任务 | `test_ingestion.py`、`test_agent.py` | 通过 |
| FEAT-002 | 解析分层原则并检查树结构 | `test_principles.py`、`test_structure_validation.py` | 通过 |
| FEAT-003 | 候选发现和严格语义复核 | `test_semantic_validation.py`、`test_openjiuwen_intelligence.py` | 通过 |
| FEAT-004 | 证据、位置和修改建议 | `test_feedback_agent.py`、`test_remediation.py` | 通过 |
| FEAT-005 | 多轮状态保存和恢复 | `test_task_state.py`、`test_task_recovery.py` | 通过 |
| FEAT-006 | 结论聚合和正式结果门禁 | `test_acceptance_aggregation.py`、`test_result_delivery.py` | 通过 |
| FEAT-007 | 在线 Agent 与 Runtime 适配 | `test_runtime_binding.py`、`e2e/test_runtime_deployment_e2e.py` | 通过 |
| FEAT-008 | 一次请求完成首次完整验收 | `test_first_acceptance_online.py`、`test_first_acceptance_e2e.py` | 通过 |
| FEAT-009 | 人工判断和修订复验 | `test_revision_online.py`、`test_revision_e2e.py` | 通过 |
| FEAT-010 | 交付当前通过版本及可选报告 | `test_delivery_report.py`、`test_delivery_e2e.py` | 通过 |

### 4.2 关键行为

自动化测试确认：

- CSV 与 XLSX 读取后形成一致的标准记录；
- 空文件、损坏文件、缺失字段和多非空工作表返回可操作错误；
- 自定义原则不合法时不会退回缺省原则；
- 结构检查未通过时不会绕过门禁执行语义验收；
- 两阶段语义检查记录候选覆盖和严格复核覆盖；
- Finding 标识在相同输入和基线下保持稳定；
- 用户只能判断当前任务中真实存在的 Finding；
- 改变分层原则或 Agent 配置时必须确认新的验收基线；
- 进程重启后可以从本地文件恢复任务；
- 同一进程内的单任务并发写入被串行化；
- Runtime 与 Python 调用返回相同的业务语义；
- openJiuwen Runtime 可以在独立 Python 进程中从外部配置启动；
- 用户可以通过真实 TCP 和 Runtime `/query` 完成首次验收、人工判断、修订和交付；
- Runtime 重启后可以恢复输入版本、检查轮次、用户判断和验收结果；
- 本地模型替身会真实经过 openJiuwen Model 的 HTTP 调用与响应解析；
- Runtime 不接受材料根目录之外的路径；
- 模型不可达、HTTP 500 和非法 JSON 不会被错误转换为 `passed`；
- 异常响应和后台进程日志不暴露 API Key、模型原始错误或服务器绝对路径；
- 测试使用动态端口和健康轮询，结束后不会残留 Runtime 或模型进程；
- 只有 `passed` 状态会生成正式清单和可选报告。

### 4.3 独立进程部署态 E2E

部署态测试使用测试专用启动器和确定性的 OpenAI 兼容模型替身，不依赖外部模型，也不
构建 wheel 或增加产品 CLI。Runtime 与模型替身分别运行在独立 Python 进程中，通过
动态 TCP 端口通信。

执行命令：

```powershell
python -m pytest `
  community/finance/workshop/builder/intent-agent-builder/tests/intent_ingestion/e2e/test_runtime_deployment_e2e.py `
  -q -p no:cacheprovider `
  --basetemp <writable-test-directory>
```

结果：

```text
4 passed in 56.98s
```

四条旅程分别验证首次验收发现冲突、修订后通过并交付、Runtime 重启恢复，以及输入和
模型依赖异常。测试通过 HTTP 调用真实 openJiuwen Runtime `/health` 和 `/query`，
没有使用进程内 FastAPI 测试客户端替代部署验证。

## 5. 真实模型与 Excel 端到端验证

使用两份用户提供、未提交到仓库的 Excel 材料合成验收输入，并使用
`DeepSeek-v4-flash` 完成真实模型验证。该验证未配置 Embedding 和 Reranker。

最终验证结果：

| 项目 | 结果 |
| --- | --- |
| 输入规模 | 368 条 Intent |
| 缺省原则不匹配场景 | 返回明确的结构问题，没有错误进入语义检查 |
| 适配四层原则后的结构检查 | 通过 |
| 语义候选 | 54 个 |
| 严格复核结果 | 54 个 |
| 当前业务结论 | `not_accepted` |
| 服务端绝对路径暴露 | 否 |

`not_accepted` 符合预期：这份真实材料包含语义边界问题，Agent 应报告问题，而不是为了
形成输出而错误地判定通过。

另使用 3 条 Intent 的可交付样例验证通过路径：

- 结构检查通过；
- 两阶段语义检查完成；
- 验收结论为 `passed`；
- 正式 Intent 清单成功生成；
- 显式请求时成功生成验收报告。

## 6. 已知限制与未验证项

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| Embedding 候选召回 | 未执行 | 当前版本和本次验收未配置 Embedding |
| Reranker 候选排序 | 未执行 | 当前版本和本次验收未配置 Reranker |
| 模型准确率阈值 | 未验收 | 尚未确定权威标注集和最低准确率 |
| 多进程并发写入 | 未承诺 | 当前文件锁只保证单进程内同一任务串行写入 |
| 容器/Kubernetes 部署 | 未执行 | 已验证源码独立进程启动、真实 TCP 和重启恢复，未验证容器及生产拓扑 |
| 外部共享持久化 | 未执行 | 当前使用本地文件持久化 |
| 性能与容量 | 未执行 | 未进行并发、吞吐量和 P95 延迟测试 |
| 安全专项测试 | 未执行 | 已覆盖日志、错误和路径泄露回归，未进行渗透测试 |

真实模型输出具有非确定性。候选数量和具体表述可能随模型服务变化，因此发布前仍需
使用固定测试集和允许偏差范围进行委员会验收。

## 7. 复验方法

在仓库根目录执行：

```powershell
conda activate intent-agent-builder-0.1.0
$env:PYTHONUTF8 = "1"
python -m pytest community/finance/workshop/builder/intent-agent-builder/tests/intent_ingestion `
  -q -p no:cacheprovider `
  --basetemp "$env:TEMP/intent-ingestion-pytest"
```

复验通过条件：

1. 全部 Intent Ingestion 测试通过；
2. 没有测试失败或跳过；
3. 上游弃用警告被明确记录；
4. 无效输入和非通过场景不生成正式结果；
5. 真实模型验证将业务不通过与程序执行失败区分开；
6. 报告不包含凭据、绝对路径或用户原始业务数据。
