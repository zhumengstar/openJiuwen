# 0.1.0 Data Factory Agent 测试验收报告

## 1. 验收结论

Data Factory Agent 0.1.0 的源码、可安装包入口、openJiuwen Workflow 编排、
A2A 操作适配与 HTTP serve 接线、离线 mock 旅程，以及远程模型连通性已通过当前范围的
自动化验证。

工程验收结论：**通过，存在已知限制（远程全量阶段/覆盖需 opt-in 复验）**。

该结论表示当前实现满足 FEAT-001～008 的工程行为要求，不表示任意业务意图清单的合成
质量已达标，也不表示生产部署、性能容量或模型准确率已完成委员会验收。

## 2. 验收对象

| 项目 | 内容 |
| --- | --- |
| 验收对象 | Data Factory Agent `0.1.0` 候选实现 |
| 验收基线 | 发布整合前的 Data Factory 实现提交 |
| 验收提交 | `6ee61553` |
| 提交说明 | `fix(data-factory): restore L1 Core/A2A contract and ship installable package` |
| 验收日期 | 2026-07-31 |
| 操作系统 | Windows |
| Python | 3.11.15 |
| openJiuwen（agent-core） | 0.1.16 |
| pytest | 8.4.2（与 `pyproject.toml` `[test]` / `[dev]`：`pytest>=8.3,<9` 一致） |

## 3. 验收范围

本次验证以下能力：

1. 按运行模式接收清单/样本与配置，并完成入口结构校验；
2. 异步任务生命周期：`submit` / `query_status` / `get_result` / `cancel` / `sync_execute`；
3. openJiuwen Workflow 0.1.0 版本 DAG 编排（含质检空合格集短路）；
4. 合成 / 质检 / 去重 / 划分（mock 路径）与交付投影；
5. `core_bridge` → `OpenAIModelClient`（无静默 HTTP 回落）；
6. A2A 操作适配与 `--serve-a2a`（AgentCard + A2AServer）；
7. `pip`/`build` 制品含 `data_factory` 包（`.[data-factory]` extra）；
8. 远程合成（百炼）、质检（智谱）、Embedding（百炼）连通性。

## 4. 自动化测试结果（离线，默认 CI 路径）

执行命令：

```powershell
cd community/finance/workshop/builder/intent-agent-builder
$env:PYTHONUTF8 = "1"
$env:DF_REMOTE_LLM = "0"
python -m pip install -e ".[data-factory,test]"
python -m pytest tests/data_factory -q -m "not integration"
```

结果（2026-07-31，pytest 8.4.2）：

```text
81 passed, 17 deselected, 2 warnings
```

说明：

- `17 deselected` 为标记 `integration` 的远程相关用例（见第 5 节），离线默认不执行；
- 2 条警告来自 openjiuwen / Pydantic 上游弃用接口，不影响结论。

### 4.1 Feature 覆盖（离线）

| Feature | 验收重点 | 主要自动化证据 | 结果 |
| --- | --- | --- | --- |
| FEAT-001 | 入口校验、任务壳、A2A 适配、进程入口 | `test_validation`、`test_lifecycle`、`test_agent_a2a`、`test_a2a_serve`、`test_packaging` | 通过 |
| FEAT-002 | 可配置合成（含 mock） | `test_synthesis_*` | 通过 |
| FEAT-003 | 规则 + 模型质检（mock） | `test_inspection` | 通过 |
| FEAT-004 | 去重与相似关系（mock embedding） | `test_dedupe` | 通过 |
| FEAT-005 | 划分与泄漏防护（mock） | `test_split` | 通过 |
| FEAT-006 | 交付投影与报告最小集 | `test_delivery` | 通过 |
| FEAT-007 | 完整链路旅程 | `test_journey_full_pipeline` | 通过 |
| FEAT-008 | 单阶段旅程 | `test_journey_single_stage` | 通过 |
| 编排 / 桥接 | Workflow、core_bridge | `test_workflow_orch`、`test_core_bridge_llm` | 通过 |

### 4.2 关键行为（离线已确认）

- `data_factory*` 进入 setuptools 发现集合；wheel 内含 `data_factory/__main__.py`；
- 标准安装入口提供 `.[data-factory]`（A2A / FastAPI / Uvicorn）；
- 缺 openjiuwen 时生产入口以 `CORE_UNAVAILABLE` 失败；LLM 路径无静默 HTTP 回落；
- `full_pipeline` 在质检合格集为空时停止下游；
- 单阶段不隐式串联未请求阶段；
- L1 与实现一致：独立进程、硬依赖 openjiuwen-core、A2A（`--serve-a2a` 接线）。

## 5. 远程 LLM / Embedding 测试

远程用例为 **opt-in**：`tests/data_factory/remote.env` 中 `DF_REMOTE_LLM=1`，并分别配置
三套独立 API key（见 `remote.env.example`）。密钥与 `remote_runs/` 产物不入库。

| 用例组 | 数量 | 本次验收状态 | 说明 |
| --- | --- | --- | --- |
| 连通性：百炼合成 chat | 1 | **已执行并通过**（2026-07-31） | `test_remote_bailian_synthesis_chat` |
| 连通性：智谱质检 chat | 1 | **已执行并通过**（2026-07-31） | `test_remote_zhipu_inspection_chat` |
| 连通性：百炼 embedding-v4 | 1 | **已执行并通过**（2026-07-31） | `test_remote_bailian_embedding_v4` |
| 全链路 smoke | 1 | **已执行并通过**（2026-07-31） | `test_remote_full_pipeline_smoke`（默认截断 1 意图） |
| 分阶段远程（合成/质检/去重/划分） | 4 | **未在本截点重跑** | `test_remote_synthesis_stage_user_style` 等；开发期曾跑通 |
| 覆盖套件（5 意图 + 业务分支） | 6 | **未在本截点重跑** | `test_remote_coverage.py`；开发期曾 6 passed，合入前建议复验 |

复验命令：

```powershell
cd community/finance/workshop/builder/intent-agent-builder
# 确保未在 shell 中强制 DF_REMOTE_LLM=0（会覆盖 remote.env）
Remove-Item Env:DF_REMOTE_LLM -ErrorAction SilentlyContinue
python -m pytest tests/data_factory/test_remote_integration.py -v
python -m pytest tests/data_factory/test_remote_coverage.py -v
```

约定模型（可由 env 覆盖）：

| 能力 | 默认服务 | 默认模型 |
| --- | --- | --- |
| 合成 | 百炼 OpenAI 兼容 | `qwen3.7-max` |
| 质检 | 智谱 | `glm-5.1` |
| Embedding | 百炼 OpenAI 兼容 | `text-embedding-v4` |

## 6. 已知限制与未执行项

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 远程分阶段用例（合成/质检/去重/划分） | 未在本报告截点重跑 | 连通性 + full_pipeline smoke 已复验；4 个 stage 用例建议补跑 |
| 远程 coverage（5 意图 + 分支） | 未在本报告截点重跑 | 开发期曾 6 passed；合入前建议再跑一遍 |
| synth↔inspect Workflow 回边 | 未启用 | 0.1.0 版本 DAG 仅预留 iteration；见 L2 §11 |
| agent-runtime 产品级一键部署 | 未执行 | 本包已提供 HTTP A2A；与独立 runtime 产品打包可外接 |
| 多意图组合合成 / 多 style 一次任务 | 未做 | 见 L2 §11 |
| 对外样本 `.csv`/`.jsonl` | 不做 | 0.1.0 公开样本格式为 `.xlsx` |
| 模型质量 / 业务准确率阈值 | 未验收 | 无权威标注集与阈值 |
| 性能与容量 | 未执行 | 未测并发、吞吐、P95 |
| 容器 / K8s 部署 | 未执行 | — |
| 安全专项（渗透） | 未执行 | 已避免提交真实密钥 |

真实模型输出非确定性；远程复验时允许样本文本差异，但应保持任务成功/失败语义与交付字段稳定。

## 7. 复验方法

离线门禁（合入最低要求）：

```powershell
cd community/finance/workshop/builder/intent-agent-builder
$env:PYTHONUTF8 = "1"
$env:DF_REMOTE_LLM = "0"
python -m pytest tests/data_factory -q -m "not integration"
```

通过条件：

1. 全部非 `integration` 用例通过；
2. packaging 用例确认 wheel 含 `data_factory`；
3. A2A serve 相关用例在已安装 `.[data-factory]` 时通过；
4. 报告与文档不含真实 API key。

远程增强（发布前建议）：

1. 连通性 3 项通过；
2. `test_remote_full_pipeline_smoke` 通过；
3. `tests/data_factory/test_remote_coverage.py` 全绿；
4. `remote_runs/` 仅本地保留，不入库。
