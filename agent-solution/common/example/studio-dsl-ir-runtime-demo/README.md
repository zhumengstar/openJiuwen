# studio-dsl-ir-runtime-demo

FEAT-031 §4 示例：从 Studio IR 装配 `Workflow`，注入 `model_map`，调用真实 OpenAI 兼容 LLM API。

## 安全约定

- **密钥不入库**：只通过环境变量或本地 `.env`（已在仓库根 `.gitignore`）提供。
- 仓库只保留 [`.env.example`](.env.example) 占位符。
- 进程日志只打印 `apiKey` 掩码，不打印明文。

请把密钥口头/私聊给我即可，或你本机自行 `cp .env.example .env` 填写——**不要**把 key 贴进源码、PR、issue。

## 前置

1. 本机已安装 `agent-core-ext-studio-dsl:0.1.1` 与 `agent-core-java:0.1.15`（内部 Nexus 或本地 `mvn install`）。
2. Java 17+。

本地安装 studio-dsl（若尚未进 `.m2`）：

```bash
mvn -f ../../agent-core-ext-java/pom.xml \
  -pl :agent-core-ext-studio-dsl -am install -DskipTests
```

## 配置

```bash
cd common/example/studio-dsl-ir-runtime-demo
cp .env.example .env
# 编辑 .env：LLM_API_KEY / LLM_BASE_URL / LLM_MODEL
```

## 运行

```bash
./scripts/run.sh
# 或
./scripts/run.sh --query "今天天气怎么样，一句话回答"
```

等价：

```bash
set -a && source .env && set +a
mvn -q exec:java -Dexec.args="--query 你好"
```

## 路径说明

| 步骤 | 行为 |
| --- | --- |
| 读 IR | 默认 classpath `ir/demo_llm_flow_ir.json`；可用 `--ir` / `--bundle` |
| 改写 model | 把 IR 内 `__LLM_MODEL__`（及任意 modelName）改成 `LLM_MODEL`，`modelType`→`LLM_PROVIDER`（默认 `OpenAI`） |
| 装配 | `StudioIrSdk.loadResult` + `IrModelMapping`（endpoint/apiKey/provider） |
| Session | `llm_extra_configs.model_map` ← `toSessionModelMap()` |
| 调用 | `workflow.invoke(inputs, session, null)` → 真实 HTTP LLM |

可选离线 bundle（fetch 产物）：

```bash
./scripts/run.sh --bundle /path/to/bundle --ir ir/xxx.json --query "hi"
```

## 与 §4 MUST 的关系

本示例演示「IR → assemble → 真 LLM」联调路径；正式 §4 闭环仍以 `agent-core-ext-studio-dsl` / `studio-dsl-fetch` 模块测试与矩阵为准。
