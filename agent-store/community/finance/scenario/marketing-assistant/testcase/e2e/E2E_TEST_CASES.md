# E2E 测试用例 — openJiuwen 坐席智能助手工作流

## 前置条件

1. openJiuwen 5 个服务全部在跑(管理员 PowerShell 跑 `.\setup.ps1 -Status` 确认):
   - frontend(3000)、backend(8000)、runtime(8186)、sandbox(5001)、gateway(8188)
2. LLM API key 已在 Studio 重新配置(模型管理里把 LLM 的 API key 重输一遍——`.env` 的 `SERVER_AES_MASTER_KEY` 已设固定值,旧密文会报 `MAC check failed`)
3. 检索服务可达:工作流环境变量 `RETRIEVAL_API_HOST`/`RETRIEVAL_API_PORT` 指向已部署的 retrieval_api(`http://${RETRIEVAL_API_HOST}:${RETRIEVAL_API_PORT}/search`)
4. 工作流已导入 Studio(Intelligent_Assistant 工作流)

## 工作流链路

```
开始(query + history)
  └─ 预处理(is_trivial_response + compress_stutter → final_text, filter_label)
      └─ 选择器(filter_label)
          ├─ True(无效附和) → 无效语句回复 → 结束
          └─ False(有效) → 一轮检索(/search)
              └─ 选择器_2(有无结果)
                  ├─ 有结果 → 结果处理 → 输出_1
                  └─ 无结果 → 问题改写+补全(LLM) → 二轮检索 → 选择器_3 → ...
                      └─ 意图分类模型(LLM) → 结果处理 → 输出_2
                          └─ 意图处理模块(透传) → 兜底大模型(LLM 生成话术) → 输出_3 → 结束
```

## 测试场景

### 场景 1:无效附和语句过滤(走无效分支)

| 项 | 内容 |
|---|---|
| 用例ID | E2E-001 |
| 输入 | `query = "嗯嗯"`(纯附和,无业务意图) |
| 步骤 | Studio 工作流运行,输入 query="嗯嗯" |
| 预期 | 预处理 `filter_label=True` → 走"无效语句回复"分支 → 返回无效提示话术,**不触发检索** |
| 通过条件 | 1) 工作流在"无效语句回复"节点结束;2) 全程未调用检索 /search;3) 输出为预设无效回复语 |

### 场景 2:有效 query 一轮检索命中(走检索分支)

| 项 | 内容 |
|---|---|
| 用例ID | E2E-002 |
| 输入 | `query = "退保怎么办理"`(明确业务问题) |
| 步骤 | Studio 工作流运行,输入 query="退保怎么办理" |
| 预期 | 预处理 `filter_label=False` → 一轮检索 /search 命中 → 结果处理 → 输出 FAQ 话术 |
| 通过条件 | 1) 一轮检索节点 `status=success`、`total_results >= 1`;2) 输出含"退保"相关 FAQ 内容;3) 未走到问题改写/二轮检索 |

### 场景 3:口语磕巴 + 一轮无结果 → 问题改写 → 二轮检索

| 项 | 内容 |
|---|---|
| 用例ID | E2E-003 |
| 输入 | `query = "那个那个保险怎么买买"`(含磕巴+口语) |
| 步骤 | Studio 工作流运行,输入该 query |
| 预期 | 预处理 `compress_stutter` 清理为"那保险怎么买" → 一轮检索无结果/低分 → 问题改写 LLM 改写 → 二轮检索命中 → 输出 |
| 通过条件 | 1) 预处理 `final_text` 已去磕巴;2) 一轮检索 `total_results=0` 或低于阈值;3) 问题改写节点产出改写 query;4) 二轮检索有结果 |

### 场景 4:意图分类命中 → 意图处理 → 兜底大模型生成话术

| 项 | 内容 |
|---|---|
| 用例ID | E2E-004 |
| 输入 | `query = "对比某保险公司A"`(典型异议意图) |
| 步骤 | Studio 工作流运行,输入 query="对比某保险公司A" |
| 预期 | 检索 → 意图分类 LLM 输出"对比某保险公司A" → 意图处理模块(当前 JSON 为透传)→ 兜底大模型 LLM 生成话术 |
| 通过条件 | 1) 意图分类输出"对比某保险公司A";2) 兜底大模型输出一段连续话术(≤200字);3) 话术含"某保险公司A"对比相关内容 |
| 备注 | 若"意图处理模块"已替换为 strategy_dict 匹配代码,则预期改为:直接返回"对比某保险公司A"对应话术策略,不走兜底 LLM |

### 场景 5:兜底大模型(意图无法分类)

| 项 | 内容 |
|---|---|
| 用例ID | E2E-005 |
| 输入 | `query = "随便聊聊"`(无明确业务意图,意图分类落"其他") |
| 步骤 | Studio 工作流运行,输入该 query |
| 预期 | 意图分类未命中预设类 → 兜底大模型 LLM 生成通用引导话术 |
| 通过条件 | 1) 意图分类输出"其他"或未匹配;2) 兜底大模型输出一段话术(≤200字,口语化、有引导性);3) 输出无分段/无标题/无思考过程 |

## 执行方式(手工)

1. 浏览器打开 `http://localhost:3000`,登录 Studio
2. 进入 Intelligent_Assistant 工作流画布
3. 点击"运行/调试",按各场景输入 `query`(及 `history` 如需)
4. 观察各节点执行状态 + 最终输出,对照"通过条件"判定
5. 失败时查 backend.log(`setup_scripts_windows\backend.log`)定位节点报错

## 已知风险(执行前确认)

- **AES MAC check failed**:LLM 节点会失败 → 必须先在 Studio 重配 LLM API key
- **检索服务**:若检索服务不可达,一轮/二轮检索节点报 `connection_error`
- **意图处理模块透传**:当前 JSON 该节点为 `return input` 占位,非 strategy_dict 匹配(场景4 预期依此)
