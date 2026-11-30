---
schema: speckit-shared-contract/v1
contract_id: CONTRACT-DIALOGUE-013-01
title: 外呼双模式会话、事实与状态提交
status: accepted
owner: Dialogue Management
collaborators: []
review:
  decided_by: Euphoria_Yan
  decided_at: '2026-10-29T01:34:26Z'
  decision_source: conversation
related_features:
- FEAT-013
- FEAT-014
- FEAT-015
compatibility: backward-compatible
---

# 外呼双模式会话契约候选 v1

状态：accepted。Euphoria_Yan 于 2026-10-29T01:34:26Z 在技术方案评审后选择继续拆任务；包含本会话契约。适用于 FEAT-013、014、015。

- 新增 `/api/v2/sessions` 创建会话（scenario_id、mode=strict/autonomous）；`/api/v2/sessions/{id}` 读取；`/api/v2/sessions/{id}/turns` 提交（operation_id、expected_revision、utterance）。旧 API 保持原义。
- 创建时锁定场景、流程、审核资产和目标版本，mode 不可改。切换模式创建新会话；普通页面刷新只读取既有状态。
- 会话包含 session_id、revision、mode、scenario_snapshot、current_node、goals、facts、gaps、turns、status。严格模式的 current_node 由流程控制；自主模式的轨迹表达实际行动，不套强制 SOP 路径。
- 事实包含 fact_id、key、value、source_type、source_ref、quote、valid；引用只允许当前会话客户轮次或明确工具结果，禁止 assistant 自证。更正保留旧事实与替代关系，不能抹去历史。
- 完成条件引用有效事实。严格输出必须带审核资产引用并过原门禁；自主输出只在显式自主仿真模式允许自由表达，仍过配置的业务边界检查。
- 同一 operation_id 和相同输入返回保存结果；同键不同输入、错误 revision 明确冲突，不重复执行。故障回执与合法状态分开；重试使用新操作键并读取最新 revision。
- 每会话单飞；本版部署单进程。模型调用在事务外，提交采用版本检查；迟到结果丢弃。会话及回合存本机 SQLite，终态不继续普通业务，新增对话需新会话。
- 明确失败代码与可恢复性，不向页面返回凭据、服务端路径或隐藏推理。失败不提交非法候选状态，错误不得冒称成功。
- 入口保留 localhost、Host/同源和请求体限制；不提供生产认证或多租户保证。真实模型与模拟处理分开记录，时间来自实际测量。


## 2026-10-29 用户确认：模型理解与模式边界

Euphoria_Yan 在本次会话明确要求充分使用模型理解自然语言，并确认“严格模式里面的跳转识别也可以用模型；严格模式和自主模式的区别应该是是否有明确的对话状态节点”。本条覆盖之前严格模式使用关键词提取/中断判定的实现说明。

- 两种模式均由配置的真实 Flash 理解完整对话，提出有客户引用的事实、更正/撤回和中断意图。随后由模型另一次语义核验检查完整原文中的支持关系及遗漏。
- 严格模式保留明确状态节点：模型识别信息及转移条件，程序依据有效事实检查前置条件、推进节点并调用审核话术门禁。
- 自主模式围绕目标规划，不采用严格图的固定节点；current_node 表达本轮实际行动，goals/facts/gaps仍供核对完成条件。
- 程序校验JSON类型、来源轮次/摘录、有效事实ID、旧引用、版本、依赖条件和审核资产，不再用语言关键词规则判定客户的否定、假设、撤回和结束意图。
- 模型理解、语义核验各自产生实际调用回执；模型或核验失败时整批不更新状态，明确显示本轮尚未理解/核实，不推断客户同意或撤回。
- v2 两种模式都需要模型配置；原v1历史入口不变。对外会话字段与Fact schema不变，模型内部增量包含retractions和interruption。语义核验是经验性防护，不构成任意自然语言正确性保证。

语义上下文窗口：模型读取本轮完整客户发言、最近16轮对话和全量持久事实及引用；不声称任意长度对话均完整放入模型上下文。超出窗口的长程指代/语义恢复尚未验收。
