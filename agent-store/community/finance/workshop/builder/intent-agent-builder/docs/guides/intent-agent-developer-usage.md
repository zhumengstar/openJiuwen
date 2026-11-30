# Intent Agent Developer 使用指南

Intent Agent Developer 根据标准意图和 Router 配置生成可部署的
IntentAgent 产物，也可以依据调用方提供的评测材料调整配置并生成新产物。
Developer 不执行评测，也不依赖其他业务模块。

## 1. 能力边界

Developer 以 Python API 作为模块入口：

- Configuration Skill 根据 Router Schema 校验并生成配置；
- Assembly Skill 在指定目录组装、构建并验证独立 IntentAgent 产物；
- Optimization Skill 根据给入的评测材料调整 Schema 允许修改的配置字段；
- `create_developer_agent()` 创建已注册上述三个 Skill 的 Developer Agent；
- `create_runtime_app()` 将同一 Agent 实例绑定到 openJiuwen agent-runtime。

A2A/HTTP 服务边界由 agent-runtime 提供，Developer 主工程不注册 console
script。生成后的 IntentAgent 产物具有独立的 `intent-agent` 运行入口。

## 2. 环境准备

在 `community/finance/workshop/builder/intent-agent-builder` 目录安装依赖：

```powershell
python -m pip install -e ".[dev,runtime]"
```

运行时要求 Python 3.11～3.13。当前支持 `vector_similarity` Router。

## 3. 准备输入

### 3.1 标准意图

标准意图使用 UTF-8 JSONL，每行只能包含 `intent_name` 和
`intent_description`：

```json
{"intent_name":"基金业务.购买","intent_description":"购买基金产品"}
```

完整示例见
[standard-intents.jsonl](../../examples/intent-agent-developer/standard-intents.jsonl)。

### 3.2 Router 配置

Router 配置使用 YAML，字段必须符合
[Vector Similarity Router Schema](../../src/intent-agent-developer/intent_agent/routers/vector_similarity/config.schema.json)。
完整示例见
[vector-similarity.yaml](../../examples/intent-agent-developer/vector-similarity.yaml)。

配置约束：

- 敏感字段只接受 `${ENV_NAME}` 占位符，真实值在产物运行时由环境变量提供；
- 模型连接必须显式配置 `verify_ssl`；
- `verify_ssl: true` 时必须通过 `ssl_cert` 提供证书路径；
- 当前模型 Provider 支持 `OpenAI`、`DeepSeek`、`DashScope`、
  `SiliconFlow`、`Anthropic` 和 `OpenRouter`。

示例 YAML 中的环境变量占位符只在运行生成产物时解析。生成产物本身不需要
连接真实模型或 Knowledge Service。

## 4. 生成 IntentAgent 产物

下面的代码直接使用仓库示例，通过 Configuration 和 Assembly 生成产物：

```python
from pathlib import Path

import yaml
from developer import (
    ArtifactAssemblySkill,
    AssemblyRequest,
    ConfigurationRequest,
    RouterConfigurationSkill,
    SkillStatus,
)
from intent_agent.descriptor import RouterDescriptorRegistry

root = Path.cwd()
example = root / "examples" / "intent-agent-developer"
routers = root / "src" / "intent-agent-developer" / "intent_agent" / "routers"

supplied_config = yaml.safe_load(
    (example / "vector-similarity.yaml").read_text(encoding="utf-8")
)
configured = RouterConfigurationSkill(
    RouterDescriptorRegistry.discover(routers)
).generate(
    ConfigurationRequest(
        router_type="vector_similarity",
        mode="gate",
        standard_intents_jsonl=(example / "standard-intents.jsonl").read_text(
            encoding="utf-8"
        ),
        supplied_config=supplied_config,
    )
)
if configured.status is not SkillStatus.SUCCESS:
    raise RuntimeError(configured.error or configured.missing_inputs)

assembled = ArtifactAssemblySkill().assemble(
    AssemblyRequest(
        template_root=root,
        artifact_root=root / "artifacts",
        configuration=configured.output,
    )
)
if assembled.status is not SkillStatus.SUCCESS:
    raise RuntimeError(assembled.error)

print(assembled.output.artifact_path)
```

每次 Assembly 调用都会在目标目录创建一个基于 UTC 时间的独立目录，不覆盖
已有产物。产物不是单独的 exe，而是一份可以阅读和再次构建的完整源码，
同时提供便于安装部署的 wheel：

```text
<artifact_id>/
├─ src/
│  └─ intent_agent/          # IntentAgent 完整源码及所选 Router
├─ config/
│  └─ intent-agent.yaml
├─ data/
│  └─ standard-intents.jsonl
├─ dist/
│  └─ *.whl                 # 根据本产物源码构建的安装包
├─ pyproject.toml            # 本产物独立使用的构建配置
├─ artifact-manifest.yaml
└─ validation-report.json
```

因此，产物同时包含：

- IntentAgent 完整运行代码和所选 Router；
- 包内配置和标准意图快照；
- 独立 `pyproject.toml` 和 `intent-agent` 入口；
- 根据本产物源码构建的 wheel；
- `artifact-manifest.yaml`；
- `validation-report.json`。

生成产物的 `pyproject.toml` 只打包 `intent_agent`，不依赖 Developer 模块。
安装 wheel 后，Windows 虚拟环境中的 `intent-agent.exe` 只是 Python
console script 的启动包装器，不是 PyInstaller 等工具生成的独立单文件
可执行程序。

## 5. 通过 agent-runtime 暴露服务

需要部署 Developer Agent 时，先创建完整 Agent，再将同一实例交给 Runtime：

```python
from pathlib import Path

from developer import create_developer_agent, create_runtime_app

agent = create_developer_agent(Path.cwd())
app = create_runtime_app(agent)
```

`create_runtime_app()` 只负责绑定服务协议，不改变 Developer 的业务输入和结果
契约。

## 6. 安装并运行生成产物

进入生成的产物目录：

```powershell
python -m venv .venv
$python = ".venv\Scripts\python.exe"
$wheel = (Get-ChildItem "dist\*.whl").FullName
& $python -m pip install $wheel

# 先按 config/intent-agent.yaml 设置环境变量
.venv\Scripts\intent-agent.exe --query "我想购买基金"
```

需要结合会话上下文改写 Query 时，准备 UTF-8 JSON 请求文件：

```json
{
  "query": "那款怎么买？",
  "context": [
    {"role": "user", "content": "我想了解基金产品"}
  ]
}
```

```powershell
.venv\Scripts\intent-agent.exe --request-file request.json
```

`context` 非空时，Vector Similarity Router 通过 openJiuwen `Model` 调用配置的
Query Rewrite 模型，再使用改写结果检索。模型配置或调用失败返回 `ERROR`，
不会回退到原始 Query。

产物还提供不访问外部服务的确定性诊断：

```powershell
.venv\Scripts\intent-agent.exe --self-check
```

该命令从 wheel 内加载配置和标准意图，注册 Router、构造 IntentAgent，并执行
一次真实路由。

## 7. 结果语义

- YAML 存在未知字段、缺少字段或不符合 Schema 时，Configuration 返回结构化
  `ERROR` 或 `NEEDS_INPUT`；
- `gate` 模式下没有有效候选时，IntentAgent 返回成功状态的 `NO_MATCH`；
- 配置或执行故障返回错误状态，不与 `NO_MATCH` 混用；
- Developer 依据输入生成或调整配置，产物验证负责确认产物可构建、可隔离安装
  并可执行实际路由，不承担外部评测职责。

## 8. 端到端验证

模块 E2E 直接使用本指南引用的 JSONL 和 YAML：

```powershell
$env:PYTHONUTF8 = "1"
$env:PYTHONDONTWRITEBYTECODE = "1"
uv run pytest tests/intent-agent-developer/test_developer_module_e2e.py `
  -p no:cacheprovider `
  --basetemp "$env:TEMP\intent-agent-developer-e2e"
```

验证链路包括：

1. 通过 Developer Python API 读取并校验 JSONL 和 YAML；
2. 根据 Vector Similarity Router Schema 生成配置；
3. 在指定目录组装带时间 ID 的 IntentAgent 产物；
4. 使用产物自己的打包配置构建 wheel；
5. 在不继承系统 site-packages 的全新虚拟环境安装 wheel 及声明依赖；
6. 从 wheel 内加载配置和意图清单，注册 Router 并构造 IntentAgent；
7. 完成无上下文 `GATE` 路由；
8. 通过本地 OpenAI 兼容端点实际调用 openJiuwen Query Rewrite；
9. 完成带上下文 `GATE` 路由，并验证 Prompt 包含 Context 和 Query；
10. 检查产物只包含所选 Router，并验证源文件完整性。

Knowledge Service 使用进程内替身，本地模型端点提供确定性响应，测试过程不访问
外部模型或 Knowledge Service。

## 9. 验证结果

验证环境：Windows、Python 3.13.12、uv 0.10.6、pytest 8.4.2、
Ruff 0.16.0、mypy 1.20.2、openJiuwen `>=0.1.16,<0.2`。

| 检查项 | 结果 |
|---|---|
| Ruff | PASS |
| mypy | PASS，26 个源码文件 |
| Developer 模块全量测试 | 133 passed，4 warnings |
| Builder 全量测试 | 240 passed，3 skipped，4 warnings |
| Python API/产物端到端测试 | PASS |
| 阻塞问题 | 无 |

执行完整检查：

```powershell
uv run ruff check src/intent-agent-developer tests/intent-agent-developer
uv run mypy

$env:PYTHONUTF8 = "1"
$env:PYTHONDONTWRITEBYTECODE = "1"
uv run pytest tests/intent-agent-developer `
  -p no:cacheprovider `
  --basetemp "$env:TEMP\intent-agent-developer-full" `
  -q
uv run pytest `
  -p no:cacheprovider `
  --basetemp "$env:TEMP\intent-agent-builder-full" `
  -q
```

## 10. 已知限制

- 当前只提供 `vector_similarity` Router；
- 未验证真实模型服务和真实 Knowledge Service 的网络兼容性；
- 未执行与其他业务模块的联调；
- 尚未在 Linux 和 macOS 环境验证；
- 全量测试产生 4 条来自 openJiuwen 依赖内部的 Pydantic 弃用告警，
  Developer 没有新增相应用法，当前功能不受影响。
