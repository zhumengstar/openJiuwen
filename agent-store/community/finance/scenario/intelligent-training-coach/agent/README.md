# 智能陪练智能体

| 中文名称 | 智能陪练智能体           |
| ---- | ------------------- |
| 英文名称 | intelligent-training-coach-agent |

本 Agent 存放"智能陪练"系统的 4 个核心工作流定义文件（JSONL 格式），用于对保险代理人进行模拟对练、话术推荐与表现点评，覆盖约访、寒暄、事实发现、产服讲解、异议话题处理、成交等完整销售链路。

## 基本功能

- **考点生成**：上传产品材料，AI 自动生成 6 个销售阶段的考点表
- **拟客对话**：基于客户画像，按销售阶段模拟客户回答（SSE 流式输出）
- **话术推荐**：根据对话上下文为代理人推荐合规话术（SSE 流式输出）
- **细化点评**：分阶段对代理人表现进行多维度点评评分（异步模式）

## 业务场景

| 维度 | 说明 |
|------|------|
| 角色定位 | 智能陪练系统的 AI 工作流引擎，驱动拟客对话、话术推荐与点评评分 |
| 触发方式 | 嵌入 DryRun（通过 `call_api.py` 的 `ConversationClient` 以 HTTP API 调用） |
| 输入 | 用户消息、客户画像、阶段考点、对话历史、阶段名称 |
| 输出 | SSE 流式对话文本、话术推荐文本、阶段点评 JSON（含评分与优化建议） |

## 本工程职责与 workshop 引用

| 部分 | 路径 | 说明 |
|------|------|------|
| 智能体实现 | `agent/workflow/*.jsonl` | 4 个工作流 DSL 定义文件 |
| workshop 精品真源 | `community/finance/workshop/{skills,mcp,tools}/…` | 唯一实现源，本目录不维护副本 |
| 本目录引用声明 | `skills/*.ref.yaml`、`tools/*.ref.yaml`（位于上级目录） | 指向 workshop 资产 |
| 验收 | `testcase/` | UT 7 模块 + E2E 9 场景 |

## 目录结构

```
agent/
├── workflow/
│   ├── README.md                                    # 本文件
│   ├── workflow_A-保险智能陪练-拟客工作流-v1_*.jsonl   # 拟客对话工作流
│   ├── workflow_A-保险智能陪练-话术推荐工作流-v2_*.jsonl # 话术推荐工作流
│   ├── workflow_A-保险智能陪练-细化点评-v1_*.jsonl      # 细化点评工作流
│   └── workflow_A_保险智能陪练-考点生成-v1_*.jsonl     # 考点生成工作流
```

## 快速开始

### 环境要求

- 工作流平台（支持 DSL `schema_version: V2.0` 的 `chat` 类型工作流运行环境）
- 依赖模型：Qwen3-32B、DeepSeek-V4-Flash（详见 `model/README.md`）
- 考点生成工作流依赖文件解析插件（Plugin）

### 导入步骤

1. 将本目录下的 `.jsonl` 文件导入到工作流平台。
2. 导入时平台会自动注册工作流及其依赖的模型、函数、provider 等资源（JSONL 中每行为一个独立资源记录）。
3. 确认资源完整性后，在工作流列表中即可看到对应的 4 个工作流。

### 调用方式

各工作流为 `chat` 类型，按会话方式调用：

- **考点生成**：上传产品材料文件（`product_name`），运行后得到各阶段考点表。建议作为陪练前置步骤先执行一次。
- **拟客工作流**：每次轮次传入 `query`/`customer`/`next_rule`/`stage`，返回该阶段客户回复，用于与代理人持续对练。
- **话术推荐工作流**：传入当前对话与客户画像，返回推荐话术，供代理人参考。
- **细化点评**：在某阶段对练结束后，传入该阶段考点、历史对话与阶段提示词，输出该阶段点评与评分。

## 工作流详情

### 1. 考点生成 (v1)

从产品背景材料中提取知识点，生成 6 个销售阶段的考点表。

- **节点链路**：开始 → 文件解析(Plugin) → 产品考点(LLM) → 考点整合(LLM) → 结束
- **使用模型**：DeepSeek-V4-Flash
- **流式输出**：否（task 类型工作流，同步返回）
- **模型参数**：默认
- **输入参数**：
  - `query`：用户输入（system）
  - `product_name`：产品背景材料文件（user 必填）
  - `sys`：系统变量
- **输出参数**：`response_content` —— 整合后的各阶段考点表

### 2. 拟客工作流 (v1)

模拟客户在 6 个销售阶段（约访/寒暄/事实发现/产服讲解/异议话题处理/成交）的回答，根据当前阶段调用对应的拟客 LLM。

- **节点链路**：开始 → 意图识别 → 判断(Branch) → 按阶段分流到 6 个拟客 LLM → 结束；闲聊直接走无意义输出(Code) → 结束
- **使用模型**：Qwen3-32B（6 个阶段 LLM 节点）
- **流式输出**：是（SSE，`text/event-stream`，`stream=True`）
- **模型参数**：默认
- **输入参数**：
  - `query`：用户输入（system）
  - `customer`：客户画像（user，默认含客户甲/60岁/企业主等 JSON）
  - `next_rule`：引导话题（user）
  - `stage`：当前阶段（user，默认"寒暄"）
  - `sys`：系统变量
- **输出参数**：`response_content` —— 拼接当前阶段客户回复

### 3. 话术推荐工作流 (v2)

识别用户意图后，为代理人推荐合规、匹配话术风格的回复。

- **节点链路**：开始 → 意图识别 → 话术推荐模型(LLM) → 结束；闲聊走无意义输出(Code) → 结束
- **使用模型**：DeepSeek-V4-Flash
- **流式输出**：是（SSE，`text/event-stream`，`stream=True`）
- **模型参数**：temperature=0.7
- **输入参数**：
  - `query`：用户输入（system）
  - `customer`：客户画像（user）
  - `stage_history`：阶段历史对话（user）
  - `next_rule`：引导话题（user，默认"大额寿险核心功能"）
  - `sys`：系统变量
- **输出参数**：`response_content` —— 话术推荐结果

### 4. 细化点评 (v1)

对代理人某阶段的表现进行精细化点评，按 7 大评分模块（约访/寒暄/事实发现/方案讲解/价值塑造/异议话题[LSCPA]/成交，总分 100）输出 JSON 评分。

- **节点链路**：开始 → 阶段点评(LLM) → 结束
- **使用模型**：DeepSeek-V4-Flash
- **流式输出**：否（异步模式，后台线程执行 + 前端轮询结果）
- **模型参数**：temperature=0.1, enable_thinking=true
- **输入参数**：
  - `query`：用户输入（system）
  - `stage_keypoint`：阶段考点（user，含关键知识点/示例/阶段目标）
  - `stage_history`：阶段历史对话（user）
  - `stage_name`：阶段提示词（user）
  - `sys`：系统变量
- **输出参数**：`response_content` —— 阶段点评 JSON（含 performance_analysis 与 optimization_suggestions，强制非空校验）

## 模型与参数策略

| 工作流 | 使用模型 | 流式输出 | temperature | enable_thinking | 策略原因 |
| --- | --- | :---: | --- | :---: | --- |
| 考点生成 | DeepSeek-V4-Flash | 否 | 默认 | 默认 | 知识提取任务，需平衡准确性与创造性 |
| 拟客工作流 | Qwen3-32B | 是 | 默认 | 默认 | 角色扮演需丰富多样的客户回复 |
| 话术推荐 | DeepSeek-V4-Flash | 是 | 0.7 | 默认 | 较高温度增加推荐话术多样性 |
| 细化点评 | DeepSeek-V4-Flash | 否 | 0.1 | true | 低温度确保评分稳定，开启深度推理提升点评质量 |

### 典型业务流程

```
考点生成（一次性）
    │  DeepSeek-V4-Flash
    ▼
┌─────────────────────────────────────┐
│  拟客工作流 ◀──▶ 话术推荐工作流       │  循环对练
│  Qwen3-32B       DeepSeek-V4-Flash  │
└─────────────────────────────────────┘
    │ 阶段结束
    ▼
  细化点评（输出评分）
  DeepSeek-V4-Flash
```

## 文件结构说明

每个 `.jsonl` 文件由多行 JSON 组成，每行是一个独立资源记录：

- 包含 `resource_type: workflow` 的行为工作流 DSL 主记录（含 nodes/edges/inputs/outputs 定义）
- 其余行为该工作流依赖的模型、函数、provider 等资源记录

> 注：部分行因单行体积超过 128KB，直接文本读取可能受限，可通过按行解析的 JSONL 工具查看。

## 配置与安全

- 工作流导入后，API 地址需在 `dryrun/api_config.json` 中配置
- 禁止提交 API Key；敏感凭据通过 DryRun 前端配置页面在线修改，持久化到 SQLite 加密数据库
- 如需调整评价规则，主要修改"细化点评"与"考点生成"工作流中 LLM 节点的 system_prompt
- 如需调整客户行为，主要修改"拟客工作流"各阶段 LLM 节点

## 版本与维护

- 当前文件命名带 `_YYYYMMDDhhmmss` 后缀，表示导出时间戳
- 工作流部署方式请参考 `doc/DryRun部署指导.docx` 的"1.节 Agent Workflow 部署"章节
