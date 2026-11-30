# Intent Ingestion Agent 使用指南

Intent Ingestion Agent 用于验收已经完成初步分层的 Intent 清单。它会检查清单格式和
Layer 树结构，发现可能存在的语义冲突，并在必要时请用户确认或提交修订。只有当前
版本完成全部检查且不存在未决问题时，Agent 才会生成正式的标准 Intent 清单。

本指南适用于 Intent Ingestion Agent 0.1.0。

## 1. 准备环境

进入模块目录，并创建独立的 Python 环境：

```powershell
cd community/finance/workshop/builder/intent-agent-builder
conda create -n intent-agent-builder-0.1.0 python=3.11 -y
conda activate intent-agent-builder-0.1.0
python -m pip install -e ".[test,runtime]"
```

配置与 OpenAI API 兼容的模型服务。凭据只通过环境变量传入，不要写入源码、示例或
提交记录：

```powershell
$env:INTENT_MODEL_PROVIDER = "__YOUR_LLM_PROVIDER__"
$env:INTENT_MODEL_NAME = "<model-name>"
$env:INTENT_MODEL_API_BASE = "https://<service-host>/v1"
$env:INTENT_MODEL_API_KEY = "__YOUR_API_KEY__"
$env:SSL_CERT_PATH = python -c "import certifi; print(certifi.where())"
```

openJiuwen 0.1.16 在启用 TLS 校验时要求显式提供 CA 证书路径。上例使用当前 Python
环境中的系统 CA 集合；生产环境也可以把 `SSL_CERT_PATH` 设置为组织批准的
证书文件。

## 2. 准备 Intent 清单

Agent 接受 `.csv` 或 `.xlsx` 文件。清单只要求三个字段：

| 字段 | 含义 | 示例 |
| --- | --- | --- |
| `intent_name` | Intent 名称 | `车辆出险报案` |
| `intent_description` | Intent 的业务边界和处理目标 | `登记车辆事故并发起理赔流程` |
| `layer` | 从业务范围到当前 Intent 的完整层级路径 | `保险服务.车辆保险.车辆出险报案` |

可以直接复制仓库样例：

```text
examples/intent_ingestion/first-acceptance/intents.csv
```

Layer 路径使用 `.` 连接父子节点。清单必须包含路径中出现的父节点，例如：

```csv
intent_name,intent_description,layer
保险服务,面向个人和家庭提供的风险保障服务,保险服务
车辆保险,围绕机动车风险提供的保险服务,保险服务.车辆保险
车辆出险报案,登记车辆事故并发起理赔流程,保险服务.车辆保险.车辆出险报案
```

Excel 文件应在一个非空工作表中提供相同的表头和数据。多个非空工作表会被视为输入
含义不明确。

## 3. 运行第一次验收

在 `community/finance/workshop/builder/intent-agent-builder` 下新建 `quickstart.py`：

```python
import asyncio
import json
import os
from pathlib import Path

from intent_ingestion.runtime import (
    ModelSettings,
    create_intent_ingestion_agent,
)


project_root = Path(__file__).resolve().parent


def build_agent():
    storage_root = Path(
        os.getenv(
            "INTENT_STORAGE_ROOT",
            str(Path.home() / ".intent-agent-builder" / "intent-ingestion"),
        )
    )
    return create_intent_ingestion_agent(
        storage_root=storage_root,
        material_root=project_root,
        settings=ModelSettings(
            provider=os.getenv("INTENT_MODEL_PROVIDER", "openai"),
            model=os.environ["INTENT_MODEL_NAME"],
            api_base=os.environ["INTENT_MODEL_API_BASE"],
            api_key=os.environ["INTENT_MODEL_API_KEY"],
            verify_ssl=True,
            ssl_cert=os.environ["SSL_CERT_PATH"],
        ),
    )


def main():
    input_file = (
        project_root
        / "examples"
        / "intent_ingestion"
        / "first-acceptance"
        / "intents.csv"
    )
    response = asyncio.run(
        build_agent().handle(
            "请验收这份已经分层的 Intent 清单",
            attachments=[input_file],
            data={"operation": "accept"},
            conversation_id="quickstart",
        )
    )
    print(json.dumps(response.to_dict(), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
```

运行：

```powershell
python quickstart.py
```

响应中的关键字段如下：

| 字段 | 含义 |
| --- | --- |
| `ok` | 本次调用是否正常完成；不代表清单一定通过验收 |
| `work_id` | 当前验收任务的标识，后续修订和查询使用同一个值 |
| `status` | 当前状态或验收结论 |
| `result.structure` | Layer 树结构检查结果 |
| `result.semantic` | 语义候选发现和严格复核结果 |
| `result.feedback` | 问题证据、影响位置和修改建议 |
| `result.acceptance` | 当前版本的综合验收结论 |

常见状态：

| 状态 | 含义 | 用户操作 |
| --- | --- | --- |
| `passed` | 检查完整，且没有未决问题 | 获取正式结果 |
| `not_accepted` | 存在已确认的结构或语义问题 | 修改清单后重新提交 |
| `needs_review` | 有问题需要业务人员判断，或检查尚未完整 | 确认问题或提交修订 |
| `input_required` | 输入缺失或格式无效 | 按 `error.action` 补充材料 |
| `failed` / `integration_failed` | 模型或 Runtime 等依赖执行失败 | 检查配置和服务日志 |

`ok=true` 且 `status=not_accepted` 是正常的业务验收结果，不是程序执行失败。

## 4. 使用自定义分层原则

未提供原则文件时，Agent 使用缺省三层结构：

| 层级 | 名称 | 定义 |
| --- | --- | --- |
| L1 | 业务领域 | 稳定且相对独立的业务范围 |
| L2 | 业务主题 | 围绕共同业务对象或能力组织下级 Intent |
| L3 | 用户意图 | 可以被独立识别和处理的用户目标 |

如果场景采用其他层数，可以提供 UTF-8 编码的 Markdown 文件。层级必须从 `L1`
连续编号：

```markdown
| 层级 | 名称 | 定义 |
| --- | --- | --- |
| L1 | 业务领域 | 稳定且相对独立的业务范围 |
| L2 | 价值流 | 面向同一业务价值组织下级活动 |
| L3 | 业务活动 | 可被进一步细分的业务活动 |
| L4 | 用户意图 | 可以被独立识别和处理的用户目标 |
```

在第一次验收时加入：

```python
data={
    "operation": "accept",
    "layer_principles": "path/to/layer-principles.md",
}
```

当前 Agent 配置只有一个可选项：

```yaml
output_format: same_as_input
```

它表示正式清单保持当前输入的 CSV 或 XLSX 格式。

## 5. 处理问题并提交修订

### 5.1 对一个问题作出判断

当 `status=needs_review` 时，从 `result.feedback.items` 取得 `finding_id`：

```python
import asyncio

from quickstart import build_agent

agent = build_agent()
decision = asyncio.run(
    agent.handle(
        "这个问题不是冲突，两项 Intent 的业务边界不同",
        data={
            "operation": "continue",
            "work_id": "<work-id>",
            "decision": "reject",
            "finding_id": "<finding-id>",
        },
        conversation_id="quickstart",
    )
)
```

- `confirm`：确认该问题是冲突，问题继续阻止验收通过；
- `reject`：确认该候选不是冲突，将该问题标记为已解决；
- `note`：只补充说明，不改变问题状态，也不要求 `finding_id`。

### 5.2 提交完整修订清单

用户修改清单后，通过同一个 `work_id` 提交新版本：

```python
import asyncio
from pathlib import Path

from quickstart import build_agent

agent = build_agent()
revised = asyncio.run(
    agent.handle(
        "我已经修改清单，请重新验收",
        attachments=[Path("path/to/revised-intents.xlsx")],
        data={
            "operation": "continue",
            "work_id": "<work-id>",
        },
        conversation_id="quickstart",
    )
)
```

每次修订都会形成新的输入版本。旧版本和既有判断继续保存在任务目录中。

如果同时更换分层原则或 Agent 配置，相当于改变验收基线，必须明确设置：

```python
"confirm_baseline_change": True
```

## 6. 获取正式结果

只有 `passed` 状态会生成正式清单：

```python
import asyncio
import json

from quickstart import build_agent

agent = build_agent()
result = asyncio.run(
    agent.handle(
        "获取正式验收结果",
        data={
            "operation": "result",
            "work_id": "<work-id>",
            "include_report": True,
        },
        conversation_id="quickstart",
    )
)
print(json.dumps(result.to_dict(), ensure_ascii=False, indent=2))
```

`result.formal_result` 包含：

- `intent_list`：相对于 `storage_root` 的正式清单位置；
- `output_format`：`csv` 或 `xlsx`；
- `sha256`：正式清单的内容摘要；
- `report`：可选验收报告位置；只有 `include_report=true` 时生成。

未通过、待人工判断、检查未完成或依赖失败时，不会生成正式清单和验收报告。

## 7. 接入 openJiuwen Runtime

需要以服务方式运行时，可以复用同一个 Agent 实例：

```python
from intent_ingestion.runtime import create_runtime_app
from quickstart import build_agent

app = create_runtime_app(build_agent())

if __name__ == "__main__":
    app.run()
```

启动后默认提供：

- `GET /health`：健康检查；
- `POST /query`：标准 Agent 查询入口。

Runtime 请求中的文件路径必须位于创建 Agent 时配置的 `material_root` 内。当前已完成
Runtime 适配与接口测试，但生产环境的容器化、多实例和外部持久化部署仍需结合部署
方案验证。

## 8. 故障排查

| 现象 | 常见原因 | 处理方式 |
| --- | --- | --- |
| 提示缺少 `layer` 等字段 | 表头不完整 | 使用三个标准字段重新导出 CSV/XLSX |
| 提示父节点缺失 | Layer 路径中的中间节点没有独立记录 | 补充对应父节点 Intent |
| 提示路径过深或过浅 | 清单层数与分层原则不一致 | 修改清单，或提供匹配的原则文件 |
| 状态为 `needs_review` | 模型无法可靠判定候选是否冲突 | 由业务人员确认，或修订描述 |
| 状态为 `failed` | 模型服务不可用或返回格式不符合契约 | 检查模型地址、名称、凭据和服务日志 |
| 修改原则后被拒绝 | 验收基线发生变化但未确认 | 复核新原则后设置 `confirm_baseline_change=True` |
| 找不到正式结果 | 当前版本尚未通过 | 先解决所有未决问题并重新验收 |

## 9. 下一步

- 查看
  [Intent Ingestion Agent 0.1.0 测试验收报告](../releases/0.1.0/reports/intent-ingestion-acceptance.md)；
- 查看[Intent Ingestion Agent L1 架构](../architecture/intent-ingestion/L1-architecture.md)；
- 查看[部署说明](../deployment/README.md)。
