# studio-dsl-ir-father-subworkflow-demo

FEAT-031 示例：父 Studio IR 并行调用两个 `jiuwen.workflowComposite` 子工作流，再经仲裁 LLM 到 End。

## 验什么

| 项 | 说明 |
|---|---|
| Bundle 装配 | `manifest.json` 映射父 → 两个子 IR |
| 子工作流调用 | 意图描述召回 + 相似问召回并行汇合 |
| Embedding code | 父图本地 Python |
| 应急 code + branch | 默认 `--verify-all`：在**临时** bundle 上接到主路径（导出原文件未改） |
| 仲裁 LLM | 真 HTTP（默认 DeepSeek），或 `--offline` stub |
| End I/O | 打印「最终回复」框；在线模式要求仲裁文本非空 |

**不验：**

- 真实 Elasticsearch（副本里仍是 `DESC_OK` / `SIM_OK` stub）

原始导出文件（`agent-solution/` 下的 json / jsonl）**不会被修改**。  
`--bundle DIR` 也会先复制到临时目录再改 model / 接线，源目录只读。

## 安全

- **不要把 API Key 写进源码、IR、README 或提交**
- 使用环境变量或本机 `.env`（已在仓库根 `.gitignore`）
- **进程环境优先**：已 `export` 的变量不会被 `.env` 覆盖（`scripts/run.sh` 与 Java `loadDotEnv` 一致）

```bash
export LLM_API_KEY='…'
export LLM_BASE_URL=''
export LLM_MODEL=''
```

## 运行

```bash
mvn -f ../../agent-core-ext-java/pom.xml -pl :agent-core-ext-studio-dsl -am install -DskipTests

cd common/example/studio-dsl-ir-father-subworkflow-demo
chmod +x scripts/run.sh

# 真 LLM + 应急节点一并验（默认 verify-all）
./scripts/run.sh --query "查一下余额"

# 无 key / 离线
./scripts/run.sh --offline --query "查一下余额"
```

## 主路径（verify-all）

`start → 应急 code → branch → Embedding → (并行) 两子工作流 → LLM → end`
