# Multi-Modal Audit Demo

银行提额解控场景的多模态材料审核示例：基于 `agent-core-java` 的 DeepAgent 能力，用 **Java 代码编排**
一条五步审核流水线，其中三个视觉子 agent（图片分类 / 合规性 / 相关性）并行调用多模态大模型完成审核。

API Key 只通过环境变量传入，不要写入仓库文件。

## 审核流程

```text
输入（申请人/对手方/交易信息 + 材料图片）
  -> Step 1  图片分类（视觉子 agent image-classifier，逐张分类：身份类/关系证明类/来源类）
  -> Step 2  合规性审核（视觉子 agent compliance-reviewer：公章/签名/伪造/涂改检查）
  -> Step 3  数据合并（纯 Java 规则：分类结果 + 系统参数 -> 各子 agent 的输入材料清单）
  -> Step 4  完整性审核（视觉子 agent completeness-reviewer）\
                                          } 两者只依赖 Step 3，线程池并行执行
  -> Step 5  相关性审核（视觉子 agent relevance-reviewer）/
  -> Final   汇总（纯 Java 规则：四步结果 -> 最终通过/不通过结论）
```

要点：

- **Java 主控，非 LLM 编排**：流程顺序、超时、并行度全部由 `AuditPipeline` 的 Java 代码控制，
  主 agent 仅作为子 agent 注册中心使用，不发起模型调用。
- **Step 4/5 并行**：完整性与相关性无相互依赖，通过固定线程池并行执行，节省一个步骤的时延。
- **图片共享缓存**：`AuditImageCache` 在流水线启动时统一完成图片解码/缩放/JPEG 重压缩/base64 编码，
  三个视觉子 agent 的 `load_images` 工具直接命中缓存，避免重复压缩。
- **差异化 thinking**：分类子 agent 关闭深度思考（快），合规/完整性/相关性开启（准）。

## 1. 打包安装 Core

示例依赖 `agent-core-java` 0.1.14，先在本地安装（PowerShell）：

```powershell
mvn `
  -f "<你的 agent-core-java 仓路径>/pom.xml" `
  clean install -DskipTests
```

## 2. 配置环境变量

```powershell
chcp.com 65001 > $null
$utf8 = [System.Text.UTF8Encoding]::new($false)
[Console]::InputEncoding = $utf8
[Console]::OutputEncoding = $utf8
$env:JAVA_TOOL_OPTIONS = "-Dfile.encoding=UTF-8"

# 文本模型（当前流水线仅用于配置展示，主控不调模型）
$env:DEEPSEEK_API_KEY = "<your-deepseek-api-key>"
$env:DEEPSEEK_BASE_URL = "https://api.deepseek.com"
$env:DEEPSEEK_MODEL = "deepseek-v4-pro"

# 视觉模型（三个视觉子 agent 实际调用）
$env:VISION_API_KEY = "<your-vision-api-key>"
$env:VISION_BASE_URL = "<your-vision-model-base-url>"
$env:VISION_MODEL = "qwen3-vl-plus"

# demo 入口的图片基目录（绝对路径）
$env:AUDIT_IMAGE_BASE = "D:/dataset/images"
```

| 环境变量 | 必填 | 说明 |
|---|---|---|
| `DEEPSEEK_API_KEY` | 是 | 文本模型 Key（缺失时启动即报错，快速失败） |
| `DEEPSEEK_BASE_URL` / `DEEPSEEK_MODEL` | 否 | 默认 `https://api.deepseek.com` / `deepseek-v4-pro` |
| `VISION_API_KEY` | 是 | 视觉模型 Key |
| `VISION_BASE_URL` | 是 | 视觉模型 OpenAI 兼容端点 |
| `VISION_MODEL` | 否 | 默认 `qwen3-vl-plus` |
| `AUDIT_IMAGE_BASE` | demo 入口必填 | 材料图片所在目录 |

## 3. 三种运行入口

```powershell
# 入口 1：单次审核 demo（命令行，输出 JSON 报告）
mvn -q exec:java `
  "-Dexec.mainClass=com.openjiuwen.example.multimodal.audit.demo.AuditDemo" `
  "-Dexec.args=D:/dataset/images"

# 入口 2：可视化界面（内嵌 HTTP 服务 + SSE 实时进度，浏览器上传图片）
mvn -q exec:java `
  "-Dexec.mainClass=com.openjiuwen.example.multimodal.audit.AuditServerMain"
# 打开 http://localhost:8080/

# 入口 3：评测（批量跑 cases.json 中的用例并对拍期望值）
mvn -q exec:java `
  "-Dexec.mainClass=com.openjiuwen.example.multimodal.audit.evaluation.AuditEvaluationMain" `
  "-Dexec.args=--cases=de00002"
```

评测入口的用例数据文件 `cases.json` 不随仓库分发（含业务数据），通过环境变量指定：

```powershell
$env:AUDIT_CASES_FILE = "D:/dataset/cases.json"   # 不设时探测 ./audit-eval/cases.json
```

`cases.json` 格式（最小示例）：

```json
{
  "image_base_dir": "D:/dataset/images",
  "cases": [
    {
      "case_id": "case-001",
      "applicant": { "name": "张*", "id_number": "3301**********0055", "card No": "6217****5618" },
      "counterparty": { "name": "*思达", "account_number": "*4988" },
      "transaction": { "amount": "5000", "time": "2026-04-17 10:31:18" },
      "system_params": { "risk_classification": "加强", "time_limit_4_months": "否" },
      "images": ["feng.png", "转账.png"],
      "expected": {
        "classification": [ { "image": "feng.png", "category": "身份类" } ],
        "compliance": { "overall": "通过" },
        "completeness": { "final_result": "通过" },
        "relevance": { "final_result": "强相关" }
      }
    }
  ]
}
```

评测报告输出为 `report-<时间戳>.json`（已 gitignore，不入库）。

## 4. 代码结构

```text
src/main/java/com/openjiuwen/example/multimodal/audit/
├── AuditPipeline.java         # 五步流水线编排（Step4/5 并行）
├── AuditAgentFactory.java     # 主 agent + 4 个子 agent 装配（独立 Model 实例）
├── AuditModelConfig.java      # 模型配置（全部环境变量，Key 缺失快速失败）
├── AuditImageCache.java       # 图片压缩/base64 共享缓存
├── LoadImagesTool.java        # 子 agent 的图片加载工具（读缓存）
├── AuditStepListener.java     # 步骤事件回调接口
├── AuditServerMain.java       # 内嵌 HTTP + SSE 可视化服务入口
├── demo/AuditDemo.java        # 命令行单次审核入口
└── evaluation/AuditEvaluationMain.java  # 批量评测入口
src/main/resources/audit/
├── prompts/                   # 四个子 agent 的提示词
└── web/index.html             # 可视化前端单页
```
