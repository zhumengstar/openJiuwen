# 模型应用说明

本目录说明"智能陪练"系统各工作流所使用的大语言模型（LLM）及其配置情况。

## 按工作流功能说明

系统包含 4 个核心工作流，各工作流根据功能需求选用不同模型及参数配置：

### 1. 考点生成 (v1)

从产品背景材料中提取知识点，生成 6 个销售阶段的考点表。

| 属性 | 值 |
| --- | --- |
| **使用模型** | DeepSeek-V4-Flash |
| **流式输出** | 否（task 类型工作流，同步返回） |
| **节点链路** | 开始 → 文件解析(Plugin) → 产品考点(LLM) → 考点整合(LLM) → 结束 |
| **模型参数** | 默认 |
| **输入参数** | `query`(system)、`product_name`(产品材料文件, user必填)、`sys`(系统变量) |
| **输出参数** | `response_content` — 整合后的各阶段考点表 |

### 2. 拟客工作流 (v1)

模拟客户在 6 个销售阶段（约访/寒暄/事实发现/产服讲解/异议话题处理/成交）的回答，根据当前阶段调用对应的拟客 LLM。

| 属性 | 值 |
| --- | --- |
| **使用模型** | Qwen3-32B（6 个阶段 LLM 节点） |
| **流式输出** | 是（SSE，`text/event-stream`，`stream=True`） |
| **节点链路** | 开始 → 意图识别 → 判断(Branch) → 按阶段分流到 6 个拟客 LLM → 结束；闲聊走无意义输出(Code) → 结束 |
| **模型参数** | 默认 |
| **输入参数** | `query`(system)、`customer`(客户画像, user)、`next_rule`(引导话题, user)、`stage`(当前阶段, user)、`sys`(系统变量) |
| **输出参数** | `response_content` — 拼接当前阶段客户回复 |

### 3. 话术推荐工作流 (v2)

识别代理人意图后，为其推荐合规、匹配话术风格的回复。

| 属性 | 值 |
| --- | --- |
| **使用模型** | DeepSeek-V4-Flash |
| **流式输出** | 是（SSE，`text/event-stream`，`stream=True`） |
| **节点链路** | 开始 → 意图识别 → 话术推荐模型(LLM) → 结束；闲聊走无意义输出(Code) → 结束 |
| **模型参数** | temperature=0.7 |
| **输入参数** | `query`(system)、`customer`(客户画像, user)、`stage_history`(阶段历史对话, user)、`next_rule`(引导话题, user)、`sys`(系统变量) |
| **输出参数** | `response_content` — 话术推荐结果 |

### 4. 细化点评 (v1)

对代理人某阶段的表现进行精细化点评，按 7 大评分模块（约访/寒暄/事实发现/方案讲解/价值塑造/异议话题[LSCPA]/成交，总分 100）输出 JSON 评分。

| 属性 | 值 |
| --- | --- |
| **使用模型** | DeepSeek-V4-Flash |
| **流式输出** | 否（异步模式，后台线程执行 + 前端轮询结果） |
| **节点链路** | 开始 → 阶段点评(LLM) → 结束 |
| **模型参数** | temperature=0.1, enable_thinking=true |
| **输入参数** | `query`(system)、`stage_keypoint`(阶段考点, user)、`stage_history`(阶段历史对话, user)、`stage_name`(阶段提示词, user)、`sys`(系统变量) |
| **输出参数** | `response_content` — 阶段点评 JSON（含 performance_analysis 与 optimization_suggestions，强制非空校验） |

## 业务流程与模型拓扑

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


## 环境配置

在 `dryrun/api_config.json` 中，各环境对模型的调用方式有所不同：

| 环境 | auth_required | 说明 |
| --- | :---: | --- |
| openJiuwen agent-studio | true | 无 |

## 参数策略说明

| 工作流 | 模型 | 流式输出 | temperature | enable_thinking | 策略原因 |
| --- | --- | :---: | --- | :---: | --- |
| 考点生成 | DeepSeek-V4-Flash | 否 | 默认 | 默认 | 知识提取任务，需平衡准确性与创造性 |
| 拟客工作流 | Qwen3-32B | 是 | 默认 | 默认 | 角色扮演需丰富多样的客户回复 |
| 话术推荐 | DeepSeek-V4-Flash | 是 | 0.7 | 默认 | 较高温度增加推荐话术多样性 |
| 细化点评 | DeepSeek-V4-Flash | 否 | 0.1 | true | 低温度确保评分稳定，开启深度推理提升点评质量 |
