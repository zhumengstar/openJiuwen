# Data Factory Agent 使用指南

Data Factory Agent 按配置完成意图样本的**合成、质检、去重**，可选划分训练/验证/测试集，并产出主数据集与报告。对外以独立进程运行，硬依赖 openjiuwen-core（PyPI：`openjiuwen`），经 A2A 提供五类任务能力。

本指南适用于 Data Factory Agent **0.1.0**。

## 1. 准备环境

进入模块目录并安装（推荐 editable + Data Factory extra）：

```powershell
cd community/finance/workshop/builder/intent-agent-builder
python -m venv .venv311
.\.venv311\Scripts\Activate.ps1
python -m pip install -U pip
python -m pip install -e ".[data-factory,test]"
```

要求：Python `>=3.11.4,<3.14`，`openjiuwen==0.1.16`。
Data Factory 的依赖统一由 `pyproject.toml` 中的 `[data-factory]` extra 管理。

验证入口：

```powershell
python -c "from data_factory.agent import create_agent; print(create_agent().runtime_registration())"
python -m data_factory
# Ctrl+C 结束；启动时 stdout 会打出一条 JSONL agent_started
```

## 2. 运行模式与材料

| `run_mode` | 必需材料 | 说明 |
| --- | --- | --- |
| `full_pipeline`（默认） | 标准意图清单 | 合成 → 质检 → 去重 →（可选）划分 |
| `data_synthesis` | 标准意图清单 | 只合成候选样本 |
| `data_inspection` | 清单 + 待检样本集 | 只质检 |
| `sample_dedupe` | 待去重样本集 | 只去重（需 embedding 配置） |
| `dataset_split` | 待划分主数据集 | 只划分（开启划分时需 embedding） |

**清单**（`.xlsx` / `.csv`）最小列：`intent_name`、`intent_description`。
**样本 / 主数据集**（`0.1.0` 公开 `.xlsx`）列：`query`、`context`、`intentlist`（JSON 数组字符串）。

仓库样例清单：

```text
tests/data_factory/fixtures/my_intent_catalog.xlsx
tests/data_factory/fixtures/acceptance_catalog.csv
```

API key **不**内置：凡调用合成 LLM、质检 LLM 或 embedding，须在请求的 `environment_config` / `similarity_config` 中提供对应 key（见 L1 §2.1）。

## 3. Python 同步执行（最快上手）

在 `community/finance/workshop/builder/intent-agent-builder` 下：

```python
from pathlib import Path
from data_factory.agent import create_agent

root = Path(".").resolve()
work = root / "tmp_df_work"
work.mkdir(exist_ok=True)

agent = create_agent()  # 生产硬依赖 openjiuwen
result = agent.sync_execute(
    {
        "run_mode": "full_pipeline",
        "intent_catalog": str(
            root / "tests/data_factory/fixtures/acceptance_catalog.csv"
        ),
        "synthesis_config": {"generator": "mock", "default_target_count": 3},
        "inspection_config": {"checker": "mock"},
        "dedupe_config": {},
        "split_config": {"enabled": False},
        "similarity_config": {
            "embedding": {
                "provider": "mock",
                "api_key": "sk-emb",
                "model": "mock",
            }
        },
        "environment_config": {
            "work_dir": str(work),
            "synthesis_llm": {"api_key": "sk-synth"},
            "inspection_llm": {"api_key": "sk-insp"},
        },
    },
    timeout_sec=120,
)
print(result["task_status"], result.get("task_result"))
print(result.get("delivery"))
```

`generator` / `checker` 为 `mock` 时不访问公网，适合联调与 CI。
真实模型时改为 `llm`，并填入真实 `base_url` / `model` / `api_key`（合成与质检应使用**独立**配置）。

## 4. 五类任务操作

| 操作 | 含义 |
| --- | --- |
| `submit_task` | 异步提交，立即返回 `task_id`，`task_status=running` |
| `query_status` | 查询 `task_status`；完成后含 `task_result` |
| `get_result` | 取交付路径与报告 |
| `cancel_task` | 取消；成功则为 `completed` + `cancelled` |
| `sync_execute` | 提交并阻塞至完成或超时 |

业务入口：`DataFactoryAgent` / `boundary`。
操作适配：`A2AOperationAdapter`（信封字段 `operation` + `payload`）。

### 4.1 JSONL 控制面

```powershell
python -m data_factory
```

向 stdin 写入一行 JSON，例如：

```json
{"operation":"sync_execute","payload":{ "...同上一节 request..." }}
```

stdout 仅输出 JSONL 事件/结果；库日志在 stderr。缺 openjiuwen → exit `2`（`CORE_UNAVAILABLE`）。

### 4.2 A2A HTTP

```powershell
python -m data_factory --serve-a2a --host 127.0.0.1 --port 8765
```

默认 JSON-RPC 地址：`http://127.0.0.1:8765/a2a/jsonrpc/`（可用 `DF_A2A_INTERFACE_URL` 覆盖）。
需已安装 `[data-factory]`（含 `openjiuwen[all-a2a]`、`a2a-sdk`、FastAPI、Uvicorn）。缺 extras → exit `3`（`A2A_DEPS_MISSING`）。

Agent Card / 线协议由 openjiuwen `A2AServer` 承担；本包不自研 A2A 线协议。

## 5. 真实远程模型（可选）

CI 默认走 mock。本机联调真实服务时：

1. 复制 `tests/data_factory/remote.env.example` → `tests/data_factory/remote.env`
2. 分别填写三套 key（**合成 ≠ embedding**，质检独立）：
   - `DF_SYNTHESIS_*`（如百炼 `qwen3.7-max`）
   - `DF_INSPECTION_*`（如智谱 `glm-5.1`）
   - `DF_EMBEDDING_*`（如百炼 `text-embedding-v4`）
3. 设 `DF_REMOTE_LLM=1`
4. 运行：

```powershell
# 连通性
python -m pytest tests/data_factory/test_remote_integration.py -k "chat or embedding_v4" -v

# smoke（默认截断 1 个意图，见 DF_REMOTE_MAX_INTENTS）
python -m pytest tests/data_factory/test_remote_integration.py::test_remote_full_pipeline_smoke -v

# 完整覆盖（清单全部意图 + 业务分支；耗时与费用更高）
python -m pytest tests/data_factory/test_remote_coverage.py -v
```

产物目录：`remote_runs/`（已 gitignore）。`remote.env` **勿提交**。

## 6. 自动化测试（离线）

```powershell
cd community/finance/workshop/builder/intent-agent-builder
$env:DF_REMOTE_LLM = "0"   # 避免误开远程
python -m pytest tests/data_factory -q -m "not integration"
```

含 Workflow、A2A 接线、packaging（wheel 含 `data_factory`）等。
验收口径见 [测试验收报告](../releases/0.1.0/reports/data-factory-acceptance.md)。

## 7. 相关文档

| 文档 | 说明 |
| --- | --- |
| [L1 架构](../architecture/data-factory-agent/L1-architecture.md) | 对外契约、模式、任务状态 |
| [L2 架构](../architecture/data-factory-agent/L2-architecture.md) | 目录、Workflow、配置默认值 |
| [测试验收报告](../releases/0.1.0/reports/data-factory-acceptance.md) | 已测 / 未测项 |
