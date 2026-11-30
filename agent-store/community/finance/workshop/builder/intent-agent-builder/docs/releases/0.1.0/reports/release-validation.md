# IntentAgent Builder 0.1.0 发布验证报告

## 1. 结论

`0.1.0` 候选版本在 Windows、Python 3.11.15 环境下完成三模块端到端验证和全仓
非远程回归，结论为 **PASS（存在未验证项）**。

本结论适用于本报告记录的候选代码，不代表已经完成
`openJiuwen/agent-store:finance` 合入、生产部署或远程模型效果验收。

## 2. 验证基线

| 项目 | 内容 |
| --- | --- |
| 候选分支起点 | `e0af613d4bdebee7d6cbdcf1e0c7f15d3b47be1c` |
| Python | `3.11.15` |
| openJiuwen | `0.1.16` |
| openJiuwen Runtime Service | `0.1.0` |
| 独立环境 | `intent-agent-builder-0.1.0` |
| 输入 | 两份本地授权工作簿：分层菜单与意图描述 |

输入文件仅用于本地验证，未提交到仓库。脚本不在报告中记录源文件的
路径、名称、哈希或原始内容；中间文件和制品写入 Git 忽略的 `e2e_work/`。

## 3. 跨模块端到端验证

执行命令：

```powershell
python scripts/release/run_0_1_0_e2e.py `
  --menu "<local-menu-workbook>" `
  --descriptions "<local-description-workbook>" `
  --output e2e_work\release-0.1.0
```

| 阶段 | 输入与操作 | 结果 |
| --- | --- | --- |
| 输入准备 | 从本地授权工作簿读取分层记录并关联意图描述 | PASS |
| Intent Ingestion：原始材料 | 直接验收原始分层清单 | 检出 7 个 `missing_parent`，结构拒绝 |
| Intent Ingestion：规范化材料 | 补齐显式父节点，形成 99 个 Intent，再次验收 | PASS；结构问题 0 |
| Data Factory | 对已验收 Intent 清单执行合成、质检、去重和数据集划分 | PASS；交付 10 项制品 |
| Intent Agent Developer | 生成配置和代码制品，构建 wheel，在全新 venv 安装并调用 Runtime | PASS |

Developer 制品验证同时确认：

- wheel 安装成功，依赖安装成功；
- Runtime 实际调用成功；
- 无上下文和带上下文请求均返回 `GATE`；
- 带上下文请求实际执行 Query Rewrite；
- 生成制品只包含选定的 Vector Similarity Router；
- 组装过程没有修改模板源文件。

E2E 使用确定性语义发现、冲突复核、数据生成、质检和 embedding 适配器，以保证发布
自检可重复执行。远程模型语义效果验证状态为 `NOT_RUN`。

## 4. 自动化测试

| 范围 | 命令 | 结果 |
| --- | --- | --- |
| Intent Ingestion Agent | `pytest tests/intent_ingestion` | `114 passed` |
| Data Factory Agent（非远程） | `pytest tests/data_factory -m "not integration"` | `81 passed` |
| Intent Agent Developer | `pytest tests/intent-agent-developer` | `133 passed, 1 skipped` |
| 全仓非远程回归 | `pytest -m "not integration"` | `328 passed, 1 skipped, 17 deselected` |
| 代码规范 | `ruff check src tests scripts` | PASS |
| 类型检查 | `mypy` | PASS，检查 26 个源文件 |
| 依赖一致性 | `python -m pip check` | PASS |
| 补丁格式 | `git diff --check` | PASS |

跳过项：

- `1 skipped`：该用例声明 wheel 已由实际构建命令验证；
- `17 deselected`：全仓非远程回归按约定排除了 Data Factory 的 opt-in integration
  测试；该数字包含 LLM、embedding、组合业务分支以及 3 项不访问远程服务的配置检查，
  不表示 17 项均因缺少凭据而未验证。独立远程验收已完成 3 项服务连通性测试和 1 项
  全链路 smoke，详见 Data Factory 验收报告。

测试期间观察到 openJiuwen/FastAPI/Pydantic 的弃用告警，不影响本次结果。Data
Factory 分批测试曾出现后台 Workflow 线程在 pytest 捕获流关闭后继续写日志的提示；
统一全仓回归未复现失败，仍作为后续测试清理事项保留。

## 5. 发布自检发现并修复的问题

1. pytest 配置曾只收集 Data Factory 测试，可能造成全仓回归漏测；已统一收敛到
   `pyproject.toml` 并收集整个 `tests/`。
2. wheel 验证使用隔离构建，受限网络下会等待构建依赖；已改为使用当前已校验开发环境
   执行 `build --no-isolation`。
3. Developer 使用 uv 时依赖用户默认缓存目录；已改为任务级临时缓存目录。
4. Developer 校验超时只返回通用错误；已增加 build、install、runtime 和
   context runtime 阶段诊断，并将完整制品验证上限调整为 300 秒。
5. 合并代码存在未使用导入和错误的 mypy ignore code；已清理并重新通过静态检查。

## 6. 未验证项和范围边界

- Intent Ingestion 远程 LLM、embedding、reranker 的语义效果：`NOT_RUN`；
- Data Factory 远程验收已通过合成 LLM、质检 LLM、embedding 连通性和全链路 smoke；
  4 项分阶段用例和 6 项覆盖用例未在本发布截点重新执行。LLM 端支持通过 OpenAI 兼容
  配置接入 DeepSeek；embedding 仍需单独配置 embedding 服务；
- Intent Agent Orchestrator 尚未实现，因此 Data Factory 数据集不会自动转换为
  Developer 所需的知识库；本次两者分别消费已验收 Intent 清单；
- Evaluation Agent 尚未实现；
- Docker、Kubernetes、Linux、macOS、多实例、共享存储、容量和 P95 性能未验证；
- 正式 `finance` 分支合入、标签和生产发布决策尚未完成。

## 7. 建议

候选代码可以提交至 `openJiuwen/agent-store:finance` 进入正式审阅。最终发布前，
维护者需要决定是否接受远程模型、跨平台、容器和性能未验证风险，并以正式合入提交
重新执行本报告中的发布命令。

## 8. 迁仓及版本修正补充复验

IntentAgent Builder 迁入 `openJiuwen/agent-store` 并将发布版本统一为 `0.1.0` 后，
于 2026-08-05 在 Windows/Python 3.11 环境完成最终本地复验：

| 检查 | 结果 |
| --- | --- |
| `python -m pytest -q` | `337 passed, 15 skipped` |
| `python -m ruff check .` | PASS |
| `python -m compileall -q src tests scripts` | PASS |
| `git diff --check` | PASS |

跳过项仍为需要外部凭据或服务的远程集成场景，不应解释为已通过。
