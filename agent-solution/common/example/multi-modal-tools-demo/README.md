# Multi-Modal Tools Demo

基于 `agent-core-java`（develop，0.1.17）的 ReActAgent，集成 `agent-core-ext-multimodal-tools` 中的全部图片工具，
让视觉模型自行决定何时看图、裁剪、旋转、缩放、截屏、结构化提取文档内容，以及何时对难读内容做多数投票核对。

API Key 只通过环境变量传入，不要写入仓库文件。

## 集成的工具

| 工具 | 作用 | 挂载方式 |
|---|---|---|
| `image_observe` | 查看一张或多张图片，可带 region / rotation / min_side 看局部 | `ObservationToolSuite.registerOnto` |
| `image_crop` | 按原图像素区域裁剪，小区域自动放大到 min_side | 同上 |
| `image_rotate` | 顺时针旋转，画布外接扩展 | 同上 |
| `image_resize` | 等比缩放（width / height / longest_edge / scale / clarity 五选一） | 同上 |
| `desktop_screenshot` | 截取本机桌面；无桌面会话时显式失败 | 同上（`LocalRobotConnector`） |
| `document_extract` | 对文档页面做一次结构化提取（版面/图表/表格/图形/页眉页脚/文本与数字），只描述不作答；可选 `focus` | `MultimodalObservationTools.createDocumentExtractTool`，需注入视觉模型 |
| `vote_answer` | 对「问题 + 图片」并行采样 k 次并多数投票；可选 `context` 传入提取结果 | `MultimodalObservationTools.createVoteTool`，需注入视觉模型 |

`document_extract` 与 `vote_answer` 配合实现两阶段问答：先提取结构化描述，再把描述原文作为 `vote_answer` 的
`context` 传入，答题提示会声明描述可能有误、与图片冲突时以图片为准。

七个工具共用同一个 `ObservationToolServices`，因此任一工具返回的 `asset.assetId` 都能以 `asset:<assetId>`
交给其他工具，例如先 `image_crop` 裁出表格，再把裁剪结果交给 `vote_answer` 投票。

工具返回的图片走 core 的多模态通道（`data.multimodal`），由 ReActAgent 以 `image_url` 内容块发给模型；
工具消息本身只保留结构化摘要，不含 base64。

```text
用户消息（图片路径 + 问题）
  -> image_observe 看整页
  -> image_crop / image_rotate / image_resize 看清局部（结果图直接展示给模型，返回 asset:<id>）
  -> document_extract([asset:<id>]) 信息密集时先做结构化提取（可选）
  -> vote_answer(question, [asset:<id>], context=提取结果) 对没把握的读数多数投票
  -> 最终回复：答案 + 依据
```

## 1. 安装依赖

```bash
# core（develop 分支，0.1.17）
mvn -f <agent-core-java 仓路径>/pom.xml install -DskipTests
# 多模态工具模块（solution common 分支，0.1.3）
mvn -f <agent-solution 仓路径>/pom.xml install -DskipTests \
    -pl common/agent-core-ext-java/agent-core-ext-multimodal-tools -am
```

## 2. 配置环境变量

```bash
export VISION_API_KEY='<your-vision-api-key>'
export VISION_BASE_URL='https://<openai-compatible-endpoint>/v1'
export VISION_MODEL='qwen3-vl-plus'
```

| 环境变量 | 必填 | 说明 |
|---|---|---|
| `VISION_API_KEY` | Agent 模式必填 | 视觉模型 Key；`--self-test` 可不填（跳过 `document_extract` 与 `vote_answer`） |
| `VISION_BASE_URL` | Agent 模式必填 | OpenAI 兼容端点 |
| `VISION_MODEL` | 否 | 默认 `qwen3-vl-plus`，必须是支持图片输入的模型 |
| `VISION_PROVIDER` | 否 | 默认 `OpenAI` |
| `VISION_TEMPERATURE` | 否 | Agent 主循环与 `document_extract` 的温度，默认 0 |
| `VOTE_TEMPERATURE` | 否 | 投票采样温度，默认 0.7（采样之间要有差异，投票才有意义） |
| `VISION_MAX_TOKENS` | 否 | 单次回复最大 token，默认 4096 |
| `VOTE_SAMPLES` | 否 | 投票采样数，默认 3，上限 9 |
| `VOTE_TIMEOUT_SECONDS` | 否 | 一次投票的总时限，默认 300 |
| `DOCUMENT_EXTRACT_TIMEOUT_SECONDS` | 否 | 一次提取的时限，默认 300 |

Linux 下请使用 UTF-8 locale（如 `LANG=C.UTF-8`），否则含中文的图片路径会解析失败。

## 3. 运行

在本模块目录下执行（不要加 `-q`：`exec:java` 下日志走 Maven 的日志系统，`-q` 会把输出一起屏蔽）：

```bash
# 工具自测：不经过 Agent，直接调用各工具；无 Key 也能跑
mvn compile exec:java -Dexec.args="--self-test"

# Agent 问答：不带 --image 时生成示例页面并使用内置问题，结尾打印标准答案便于对照
mvn compile exec:java

# 自己的图片（多张用逗号分隔，支持本地路径、http(s) URL、data URL）
mvn compile exec:java -Dexec.args="--image /data/page1.png,/data/page2.png --question '第二页表格里 2023 年的营收是多少？'"
```

示例页面是 2400×1600 的报表页：右下角是小字号销售表（整页缩到 2048 后数字偏小，适合裁剪放大或投票核对），
右侧有一行竖排批注（适合旋转后阅读）。内置问题同时考查这两处，标准答案为
`East Q3 = 4,286; vertical note: "Audited 2026-10-22 by Finance Dept."`。

`desktop_screenshot` 在无桌面会话的环境（服务器、容器、headless JVM）中返回 `ENVIRONMENT_UNAVAILABLE`，属预期行为。

## 4. 代码结构

| 类 | 说明 |
|---|---|
| `MultimodalToolsDemo` | 入口：解析参数，选择 Agent 模式或 `--self-test` |
| `MultimodalToolsAgent` | 创建 ReActAgent，挂载七个工具，提供 `ask` 与 `close`（卸载工具） |
| `DemoModelConfig` | 从环境变量读取视觉模型配置，构建 `document_extract` 与 `vote_answer` 使用的模型 |
| `ToolSelfTest` | 直接调用各工具并打印结果（base64 替换为长度说明） |
| `SampleImages` | 生成示例页面 |

单测（`mvn test`）不调用真实模型，覆盖工具挂载与卸载、工具之间的资产传递、工具消息不含 base64、配置解析。
