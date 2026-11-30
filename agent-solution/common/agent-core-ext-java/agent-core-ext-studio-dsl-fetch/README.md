# agent-core-ext-studio-dsl-fetch

FEAT-031 §4 **IR 离线拉取工具**（运维 / 迁移期使用）。

把 Studio **导出的 jsonl** 里声明的工作流 IR，从 OBS（或 MinIO / 本地镜像）下载到本地 **bundle**，供运行时库装配执行。

| 本模块做什么 | 本模块不做什么 |
|--------------|----------------|
| 读导出 jsonl、按 `ir_path` 下载 IR | DSL → IR 转换（Studio 侧） |
| 写出 `bundle/`（manifest + ir + model-mapping 占位） | 装配 / 执行工作流（见 [`agent-core-ext-studio-dsl`](../agent-core-ext-studio-dsl/README.md)） |
| 运维期 CLI / 工具库 | **不要**打进业务应用运行时 classpath |
| | 导出「高码源码工程」或可视化预览界面 |

端到端装配与 Demo 冒烟步骤见下文 **§5**；运行时库细节见 [`agent-core-ext-studio-dsl`](../agent-core-ext-studio-dsl/README.md)。

**Maven**：本模块依赖 `agent-core-ext-studio-dsl`（单向 `fetch → runtime`）；仅有 bundle 目录不能代替该依赖。

---

## 1. 客户最小流程

```text
① 向 Studio / 运维拿到：export.jsonl + OBS（或 MinIO）只读凭证
② 本机执行 fetch CLI → 得到 ./bundle
③ 打开 bundle/ir/<metadata.id>.json 确认内容
④ 到运行时：StudioIrSdk.loadFromBundleResult(bundle, "ir/<id>.json", …) 再 invoke
   （或用 studio-dsl-ir-runtime-demo 冒烟）
```

本 README 只覆盖 **①～③**。装配与执行见下文 **§5** 与 runtime README。

---

## 2. 你需要准备什么

### 2.1 Studio 导出 jsonl

每行一个资源。IR 行至少要有（按 `resource_type` 取对应的 ID 字段）：

| 字段 | 说明 |
|------|------|
| `metadata.id` | 工作流 ID **事实来源**（不要用顶层 `resource_id` 凑数） |
| `metadata.agent_id` | `controller` / `agent` 行的 ID **事实来源**（`workflow` 行无此字段） |
| `metadata.ir_path` | 默认模式唯一选用的对象键 |
| `release_version.ir_path` | 仅加了 `--release` 时选用 |

`resource_type` 为 `workflow` / `controller` / `agent`（大小写不敏感）才会下载。

### 2.2 对象存储（二选一）

**生产默认：S3 兼容 OBS / MinIO**（运维提供真实值，不要自己瞎起桶名）：

| 项 | 含义 |
|----|------|
| endpoint | 如 `https://obs.xxx.com` 或 `http://host:9000`（MinIO） |
| bucket | **真实桶名** |
| access-key / secret-key | **只读**即可 |
| region | 可选，默认 `us-east-1` |

也可用环境变量（CLI 参数会覆盖 env）：

| 变量 | 含义 |
|------|------|
| `FETCH_OBS_ENDPOINT` | endpoint |
| `FETCH_OBS_BUCKET` | 桶名 |
| `FETCH_OBS_ACCESS_KEY` / `FETCH_OBS_SECRET_KEY` | 凭证 |
| `FETCH_OBS_REGION` | 可选 |

**联调可选：本地文件镜像**（`--obs-root`，非生产默认）。

### 2.3 环境

- Java 17+
- 在仓库的 `common/agent-core-ext-java` 目录下用 Maven 执行（见下）

---

## 3. 怎么跑（推荐：Maven exec）

> **重要**：`mvn package` 打出的是 **thin jar**（不含 AWS SDK）。  
> **不要** `java -jar agent-core-ext-studio-dsl-fetch-*.jar`，会报 `NoClassDefFoundError: AwsCredentials`。

### 3.1 生产 / MinIO（S3 兼容）

在 `common/agent-core-ext-java` 下：

```bash
mvn -pl :agent-core-ext-studio-dsl-fetch -am package -DskipTests

mvn -pl :agent-core-ext-studio-dsl-fetch exec:java \
  -Dexec.mainClass=com.openjiuwen.studio.dsl.fetch.cli.FetchCli \
  -Dexec.args="--export export.jsonl --bundle-dir ./bundle --endpoint https://obs.example.com --bucket real-bucket-name --access-key $AK --secret-key $SK"
```

可选参数直接写进同一段 `-Dexec.args`（**不要**抄方括号）：

- `--region cn-north-4`
- `--release`（改用 `release_version.ir_path`）

**PowerShell**（Windows）：

```powershell
cd ...\agent-solution\common\agent-core-ext-java

mvn -pl :agent-core-ext-studio-dsl-fetch -am package -DskipTests

# endpoint 写成纯 URL，不要从 Markdown 粘成 [http://...](http://...)
mvn -pl :agent-core-ext-studio-dsl-fetch exec:java `
  "-Dexec.mainClass=com.openjiuwen.studio.dsl.fetch.cli.FetchCli" `
  "-Dexec.args=--export workflowtest1.jsonl --bundle-dir ./bundle --endpoint http://127.0.0.1:9000 --bucket agent-builder --access-key $env:AK --secret-key $env:SK"
```

成功日志示例：

```text
Fetched 1 IR object(s) → ...\bundle via S3CompatibleObjectStore
BUILD SUCCESS
```

### 3.2 本地镜像桩（无 OBS 时）

把 OBS 上的对象按相同 key 摆到某个目录后：

```bash
mvn -pl :agent-core-ext-studio-dsl-fetch exec:java \
  -Dexec.mainClass=com.openjiuwen.studio.dsl.fetch.cli.FetchCli \
  -Dexec.args="--export export.jsonl --obs-root /path/to/obs-mirror --bundle-dir ./bundle"
```

---

## 4. 成功后得到什么

```text
bundle/
  manifest.json          # irPathToLocal、warnings、modelMapping 指针等
  model-mapping.json     # modelName → endpoint/apiKey（先是空占位）
  ir/<metadata.id>.json  # 已下载的 IR（可打开查看节点/连线）
```

说明：

- **能打开看的「工作流长什么样」** → 主要看 `ir/<metadata.id>.json`（这是 IR，不是生成高码工程）。
- `model-mapping.json` **没有真密钥**；填实或运行时 `IrModelMapping` overlay（**勿提交密钥**）。
- 子工作流 `reference.path` 若不在本次导出中 → **WARN 跳过**，整次 fetch **仍成功**（见 `manifest.warnings`）。
- 不同 `metadata.id` sanitize 后撞名 → `FETCH_WORKFLOW_ID_CONFLICT`。

### ir_path 策略（二选一、禁止回落）

| 参数 | 选用字段 | 缺字段 |
|------|----------|--------|
| 默认 | 仅 `metadata.ir_path` | `FETCH_IR_PATH_MISSING` |
| `--release` | 仅 `release_version.ir_path` | 同上，不回落 metadata |

---

## 5. 拉取之后客户做什么

1. 确认 `bundle/ir/<id>.json` 存在（`<id>` = 导出行 `metadata.id`，例如 `654c8120-ded3-464b-b68e-0380b887ef13`）。  
2. 在 `common/agent-core-ext-java` 安装运行时（若尚未）：  

```bash
mvn -pl :agent-core-ext-studio-dsl -am install -DskipTests
```

3. **装配并执行**（二选一）：用 Demo 冒烟，或接到自有应用。

`manifest.json` **不必**当作主 IR 路径传入；SDK 会自己读它。主入口始终是：

```text
bundleDir + "ir/<metadata.id>.json"
```

### 5.1 用 Demo 冒烟（推荐先走通）

目录：`common/example/studio-dsl-ir-runtime-demo`  
（说明见 [`studio-dsl-ir-runtime-demo/README.md`](../../example/studio-dsl-ir-runtime-demo/README.md)）

**macOS / Linux：**

```bash
cd common/example/studio-dsl-ir-runtime-demo
cp .env.example .env
# 编辑 .env：LLM_API_KEY / LLM_BASE_URL / LLM_MODEL

# --bundle 指向 fetch 产出的 bundle 根目录；--ir 为相对路径
./scripts/run.sh \
  --bundle /绝对路径/agent-core-ext-java/bundle \
  --ir ir/<metadata.id>.json \
  --query "hello"
```

**Windows PowerShell：**

Demo 会自动读**当前目录**下的 `.env`（无需手动 source）。中文路径经 `mvn -Dexec.args` 易乱码，建议先把 bundle 拷到英文路径：

```powershell
# 可选：避开中文路径
New-Item -ItemType Directory -Force D:\tmp\studio-bundle | Out-Null
Copy-Item -Recurse -Force "...\agent-core-ext-java\bundle\*" D:\tmp\studio-bundle\

cd "...\agent-solution\common\example\studio-dsl-ir-runtime-demo"
copy .env.example .env
notepad .env   # 填写 LLM_API_KEY / LLM_BASE_URL / LLM_MODEL

# --bundle 与 --ir 之间必须有空格；用变量避免引号粘连
$execArgs = "--bundle D:\tmp\studio-bundle --ir ir/<metadata.id>.json --query hello"
mvn -q -DskipTests package exec:java "-Dexec.args=$execArgs"
```

成功标志：

- 日志出现对应 `workflowId=<metadata.id>`
- `Pregel graph engine execution completed`
- `state=COMPLETED`

Windows 中文路径注意点见上文 §5.1（可将 bundle 拷到 `D:\tmp\studio-bundle`）。

### 5.2 接到自有 Java 应用

依赖 `agent-core-ext-studio-dsl`，在业务代码中：

```java
Path bundleDir = Path.of("/绝对路径/agent-core-ext-java/bundle");
String mainIr = "ir/<metadata.id>.json";

// modelName 需与 IR / model-mapping.json 中一致；密钥勿写死进仓库
IrModelMapping overlay = IrModelMapping.filledPlaceholders(
        Set.of("your-model-name"),
        "https://your-llm-endpoint",
        System.getenv("LLM_API_KEY"));

IrAssembleResult packed =
        StudioIrSdk.loadFromBundleResult(bundleDir, mainIr, overlay);

Map<String, Object> global = new LinkedHashMap<>();
global.put(
        "llm_extra_configs",
        Map.of("model_map", packed.modelMapping().toSessionModelMap()));

WorkflowSession session =
        new WorkflowSession(
                "<metadata.id>",
                null,
                "session-" + UUID.randomUUID(),
                InMemoryState.create(null, global, null, null, null),
                null);

WorkflowOutput out =
        packed.workflow()
                .invoke(
                        Map.of("userFields", Map.of("query", "hello", "user", "u1")),
                        session,
                        null);
```

缺映射会报 `IR_MODEL_MAPPING_MISSING`：检查 IR 里的 `configs.model.modelName`，或先编辑 `bundle/model-mapping.json` 填实 `endpoint`/`apiKey`。

需要接入 FEAT-002 时：

```java
WorkflowAgent agent = StudioIrSdk.toWorkflowAgent(packed.workflow(), "<metadata.id>", "desc");
```

---

## 6. 常见错误

| 现象 / 码 | 处理 |
|-----------|------|
| `NoClassDefFoundError: AwsCredentials` | 不要 `java -jar` thin 包；用上面的 `mvn exec:java` |
| `FETCH_OBS_UNAVAILABLE` | endpoint / bucket / AK/SK 未配齐 |
| `FETCH_OBS_KEY_MISSING` | 桶里没有该 `ir_path` 对象 |
| `FETCH_OBS_READ_FAILED` | 权限或网络读失败 |
| `FETCH_EXPORT_MISSING` / `FETCH_EXPORT_INVALID` | jsonl 路径不对或行非法 |
| `FETCH_IR_PATH_MISSING` | 缺当前模式下的 `ir_path` 字段 |
| `FETCH_WORKFLOW_ID_MISSING` | 缺 `metadata.id`（workflow）/ `metadata.agent_id`（controller/agent） |
| `FETCH_WORKFLOW_ID_CONFLICT` | 两个 id sanitize 后文件名相同 |
| endpoint 写成 Markdown 链接 | 只保留 `http://host:9000` |
| PowerShell 参数粘连 | `--bundle-dir` 与下一参数之间留空格 |

---

## 7. OBS / MinIO 集成测试（可选，开发用）

```bash
export FETCH_OBS_IT=true
export FETCH_OBS_ENDPOINT=http://127.0.0.1:9000
export FETCH_OBS_BUCKET=test
export FETCH_OBS_ACCESS_KEY=minioadmin
export FETCH_OBS_SECRET_KEY=minioadmin
mvn -pl :agent-core-ext-studio-dsl-fetch test -Dgroups=obs-it
```

实现说明：默认 `S3CompatibleObjectStore`（**path-style**）；`--obs-root` → `FilesystemObjectStore` 仅测试/镜像桩。
