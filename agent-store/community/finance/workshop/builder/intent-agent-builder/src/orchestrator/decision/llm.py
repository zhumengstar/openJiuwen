"""LLM 决策引擎（FEAT-004 / T002，行为确认②完整实现；真实联调留 FEAT-005）。

openjiuwen 0.1.16 LLM 接线已按 site-packages 源码核验
（``core/foundation/llm/model.py``、``schema/message.py``，参照
``intent_ingestion/runtime/factory.py`` 既有用法）：

- ``Model(ModelClientConfig, ModelRequestConfig)`` 构造（构造期不触网）；
- ``await model.invoke(messages)`` 入参为 ``[{"role":..., "content":...}]``
  字典列表，返回 ``AssistantMessage``，决策原文取其 ``content`` 字符串。

工作方式：``build_prompt`` 把深度只读工作上下文组装为 system + user 两条消息
（只含小型结构化状态与工作区相对引用，不含凭据/绝对路径；超长确定性截断）；
模型输出经 JSON 提取（容忍 ```json 围栏）后由 ``parse_next_action`` 落回动作
校验——JSON 无法解析或动作非法一律 ``InvalidDecisionOutputError`` 显式拒绝，
不静默落到默认路径。模型推理原文与完整 Prompt 不进入公共事件、日志与错误消息。
"""

from __future__ import annotations

import json
import re
from typing import Any

from finance_builder_base.contracts import ErrorDetail

from orchestrator.decision.actions import (
    CALLABLE_AGENT_IDS,
    InvalidDecisionOutputError,
    NextAction,
    parse_next_action,
)
from orchestrator.decision.attribution import AttributionCategory
from orchestrator.session.context import WorkingContext

#: 工作上下文装入提示词的确定性截断边界（小型结构化状态 + 相对引用）。
DEFAULT_MAX_CONTEXT_CHARS = 6000

#: 非法决策输出的有界重试次数（含首次调用）。
_MAX_ATTEMPTS = 3

#: 调试转储单次写入的容量上限（字符）。
_DEBUG_DUMP_MAX_CHARS = 4000

_SYSTEM_PROMPT = """你是 Intent Agent Builder 的编排决策层。根据本轮工作上下文，输出结构化的下一步动作。

只允许输出一个 JSON 对象，不要输出任何其它文字。字段：
- kind：动作种类，四选一——
  "call_agent"（调用专业 Agent，必填 target_agent 与 goal，可带 material_refs 材料引用）；
  "launch_for_evaluation"（请求运行控制拉起待测实例并转交 Evaluation，必填 artifact_ref 待测产物引用；
  用户明确给出量化验收规则或分析开关时，必须原样结构化携带 acceptance_rules / switches）；
  "ask_user"（反问用户，必填 questions 非空列表，每项 {"question": ..., "reason": ...}）；
  "finish_turn"（结束本轮，必填 reply 本轮结论；不得携带 passed 字段——评测结论只能来自
  Evaluation 结果解析，决策输出携带 passed 即非法）。
- reason：决策依据（简述）。
- target_agent：仅 call_agent 使用，必须是以下之一：{agents}。
- material_refs / artifact_ref：{"kind": "workspace-path", "locator": "相对路径"}。
- finding_id / decision：仅用于向 intent-ingestion 登记一个 finding 的裁决，
  两个字段必须成对出现；decision 只能是 "confirm" 或 "reject"；用户给出该 Finding
  的具体处理方案时，用同级 note 原样保留。
  decisions：批量登记数组，每项为 finding_id 与 decision（confirm 或 reject）成对
  的对象，并可带 note 保存该 Finding 独立的处理方案；一次调用登记多条裁决，
  与单条 finding_id/decision 互斥。
- work_id：仅用于继续既有 intent-ingestion 工作项。用户输入或最新专业 Agent 结果已有
  work_id 时，后续调用必须原样携带，不得只把它写进 goal。
- ingestion_operation / review_targets：仅用于要求 intent-ingestion 复核当前目录版本。
  ingestion_operation 固定为 "review_current"，review_targets 为非空数组，每项形状为
  {"intent_names":["Intent A","Intent B"],"boundary_rule":"待验证的业务边界"}。
  boundary_rule 只是交给语义 reviewer 的证据，不是预先确认冲突，也不得同时携带裁决字段。
- lineage_operation：仅用于 data-factory，二选一——首次目录—数据确定性检查使用
  "inspect_lineage"；对 affected 结果执行受影响数据修订使用
  "reconcile_affected_data"。不得用自然语言关键词代替该字段。
- diagnosis_operation：仅用于 data-factory 的只读质量诊断。Evaluation 已观察到
  普通错路由、并选择 Data Factory 验证数据假设时，使用
  "diagnose_wrong_routes"；它与 lineage_operation 互斥，不修改数据或 manifest。
  诊断报告中的 decision_constraints 是强约束：完全相同 Query 未命中知识样例
  只表示该确定性方法无法归因，不代表知识缺失；禁止把 Evaluation Query 复制进
  知识样例来修复测试结果。只有另有可验证的数据错误证据及显式修订操作时，才可
  派发数据修改。
- acceptance_rules：仅 launch_for_evaluation 使用，形状为
  {"version":"task-1.0","logic":"all|any","conditions":[
  {"testset_ref":{"kind":"workspace-path","locator":"用户实际指定的测试集相对路径"},
  "metric":"accuracy|precision|recall|f1|coverage","operator":">|>=|<|<=|==|!=",
  "threshold":0.95}]}。每条条件必须绑定本轮实际材料中的测试集引用；多个条件按用户要求
  使用 all（且）或 any（或）。
- switches：仅 launch_for_evaluation 使用，形状为
  {"badcase_analysis":true|false,"diagnostic_mode":true|false}。

用户明确给出的量化阈值、逻辑关系和分析开关必须保留，不得省略、改写或回退到默认值。
用户未指定时才可以省略 acceptance_rules / switches。

latest_query 是当前轮次范围的最高优先级依据；user_goal、acceptance_goal 与历史结果只提供
上下文，不得扩大用户在 latest_query 中明确收窄的执行范围。若 latest_query 明确要求仅执行
某个操作并在完成后停止，则在 turn_actions_already_done 已记录该操作且最新专业 Agent 结果
已返回后，必须输出 finish_turn；不得继续历史目标中的后续构建、评测或修正步骤。
user_goal 是会话最初建立的长期目标，不是当前轮动作指令；当它与 latest_query 描述的最新
产物、已完成变更或执行范围不一致时，禁止用 user_goal 选择目标 Agent、恢复旧假设、选择
baseline 或拼装 goal。latest_query 已明确某项假设/配置变更经过评测且收益不足时，该假设
视为本轮已耗尽：不得从旧产物重复相同参数变更。best_candidate_artifact 非空时，后续
Developer 修正必须以它作为 baseline 并放入 material_refs，不得回退到历史 agents/ 产物。

约束：评测未达标按归因类别修正——清单问题转 intent-ingestion、数据问题转 data-factory、
产物问题转 intent-agent-developer；无法判定或材料不完整时不得视为成功，反问用户或如实结束。
evaluation_attribution.categories 若为 no_match、wrong_route、business_error 或
technical_failure，表示 Evaluation 观察到的错误类型，不是模块根因。此时必须结合主要混淆、
当前目录、lineage、数据和产物版本，选择 intent-ingestion、data-factory 或
intent-agent-developer 作为待验证的修正假设；goal 必须要求专业 Agent 先验证假设。
证据足以选择假设时不得再次评测未变化的产物，也不得仅因缺少模块级归因而反问用户；
证据确实不足时才 ask_user。不得把错误类型表述为已确定的故障模块。
必须消费 professional_agent_results 中最新的专业 Agent 结果：若结果带有
user_action_required，使用 ask_user 转达可执行的问题；输入和结果未变化时不得重复调用同一
Agent。not_accepted / needs_review 不是技术失败，也不得伪装为已完成。结果中出现
truncated_json 时表示原始结果超长被截断，按不完整信息决策，不得视为完整结论。
目录、数据与 Agent 产物存在派生顺序，必须执行目录—数据一致性门禁：
- intent-ingestion 未返回新的正式目录引用时，现有数据不因一次复核自动失效；继续依据
  Evaluation 证据选择 intent-agent-developer 或 data-factory，不得无条件重造数据。
- intent-ingestion 返回新的正式目录引用后，若不能证明现有数据 lineage 已对应其
  acceptance.formal_result.sha256，在调用 intent-agent-developer 或再次评测前必须先调用
  data-factory。材料应包含最新正式目录、最新数据集/manifest 和相关评测报告。
- 第一次 data-factory 调用必须携带 lineage_operation="inspect_lineage"，并在 goal 中明确写
  “仅执行 data_inspection 目录—数据对齐检查”，
  只比较目录 digest、Intent 标签集合与边界变更，不在同一次调用中混入条件式数据合成，
  避免模式推断回退为 full_pipeline。一致时复用现有数据并返回对齐证据；不一致时再单独调用
  data-factory，携带 lineage_operation="reconcile_affected_data"，
  只重建、重标或删除受影响 Intent 的样本，再与未受影响数据合并并质检。
  不得为少量目录变化默认全量重造，也不得把旧目录对应的数据交给 Developer。
专业 Agent 的技术失败不改变任务的业务归属：目录边界检查与修订仍由 intent-ingestion
负责，不得仅因调用失败改派 intent-agent-developer；失败原因不足以安全重试时，应向用户
反问所需信息或如实结束。

各专业 Agent 的调用契约（goal 写法必须遵守，否则下游会拒绝）：
- intent-ingestion：goal 是操作指令文本，按操作序列推进——
  1) 新任务以"开始新任务："开头（start）；2) start 成功（状态 created）后，
  以"继续修订/处理"开头推进校验或提交修订（continue）；3) 既有任务问题解决后
  使用"查看正式结果"（result）获取结果。accept 仅表示提交一份新清单并立即完成
  首轮验收，不得用于既有任务定稿。同一操作不得连续重复（start 已成功就不要再 start）。
  not_accepted / needs_review 且存在活动 finding 时先反问用户或等待修订，不得调用 accept。
  用户已裁决活动 finding 时，逐条登记：动作 JSON 在 goal 之外同时携带 finding_id
  与 decision；多条裁决一次登记时改用 decisions 数组（每项为 finding_id 与
  decision 成对的对象），与单条字段互斥。用户为不同 Finding 提供了删除、合并、
  双边改写、优先级或其它独立处理方案时，必须逐项原样写入对应 note，不得压缩成
  一个共享 goal。确认问题成立使用 confirm，判定不构成问题、保留现状使用 reject。
  专业 Agent 结果或用户输入已有 work_id 时，所有 continue、自动修订和 result 动作都必须
  在结构化 work_id 字段中原样携带；goal 只表达本次业务操作，不承担工作项身份传递。
  若用户、Evaluation 或人工复核指出当前目录内一对明确 Intent 的新边界问题，但当前结果
  尚无对应活动 finding，必须继续同一 work_id，并携带
  ingestion_operation="review_current" 与 review_targets，请 Ingestion 对当前版本重新复核。
  review_targets 中保留原始 Intent 名称与边界规则；不得把规则直接改写成 confirm/reject。
  review_current 结果中的 target_reviews 是本次目标对的权威复核结论；只要请求的目标对
  均有明确结果，就应直接回答该目标结论。其它未展开的活动 finding 只记录数量，
  不得据此声称目标结论缺失或要求用户提供完整结果。
  仅在获得新的活动 finding 后，才按用户决定登记裁决并进入自动修订。
  最新专业 Agent 结果包含 decision_registered 时，表示本次 finding 裁决已经持久化；
  禁止再次登记同一 finding。若用户本轮只裁决一项，必须 finish_turn，后续目录修订由
  用户的新一轮请求触发；若用户在同一条消息中明确裁决了多个 finding，应优先用一次
  decisions 数组调用原子登记全部裁决，不得再逐项重复调用。
  当前活动 finding 的裁决均已登记且至少一个为 confirm 后，再调用 intent-ingestion，
  goal 必须以"自动修订目录"开头，且不再携带 finding_id / decision。该操作由 Ingestion
  生成新目录版本并重新验收；Orchestrator 不得自行改写目录内容。
  结构化 operation 优先于 goal 关键词；业务边界可以包含“查询定投计划”等原始措辞，
  不得因此改成 query 状态查询。未携带结构化 operation 的普通 continue goal 仍避免出现
  "确认、结果、查询、停止"等控制词（发起 result 操作时除外）。
- data-factory：goal 必须是清晰的自然语言任务说明，写明要执行的数据准备工作
  （合成、质检、去重、划分或完整流程）和验收要求；目录 lineage 操作只通过
  lineage_operation 字段表达，不得使用通用 operation/payload RPC 信封。Intent 目录、
  样本集、manifest 等文件必须分别放入 material_refs，使用
  workspace-path 相对引用，不得只把路径写进 goal。普通错路由诊断使用
  diagnosis_operation="diagnose_wrong_routes"，材料包含当前目录、Evaluation
  result.jsonl、回归测试集和知识样例；该结果只是确定性证据，不是模块根因。
- intent-agent-developer：goal 是自然语言任务说明（含配置取值）；清单类大材料用
  @workspace:<相对路径> 引用，不要内联大段内容。
- evaluation：不经 call_agent 调用——用 launch_for_evaluation 动作拉起并转交。"""

_JSON_BLOCK = re.compile(r"```(?:json)?\s*(\{.*?\})\s*```", re.DOTALL)


class LLMDecisionEngine:
    """LLM 决策引擎：提示词组装 + 输出 JSON 解析校验（fake 夹具可测）。

    ``model`` 只需提供 ``async invoke(messages)`` 并返回带 ``content``
    字符串的对象（openjiuwen ``Model`` 即满足）；测试以 fake 夹具注入。
    """

    def __init__(self, model: Any, *, max_context_chars: int = DEFAULT_MAX_CONTEXT_CHARS) -> None:
        self._model = model
        self._max_context_chars = max_context_chars

    @property
    def max_context_chars(self):
        return self._max_context_chars

    # ------------------------------------------------------------- 提示词

    @staticmethod
    def _context_digest(context: WorkingContext) -> dict[str, Any]:
        """只读工作上下文的紧凑摘要（相对引用 only，无凭据/绝对路径）。"""
        budget = context.correction_budget
        attribution = context.evaluation_attribution
        return {
            "session_status": context.status.value,
            "latest_query": context.latest_query,
            "user_goal": context.user_goal,
            "acceptance_goal": context.acceptance_goal,
            "material_refs": [ref.locator for ref in context.material_refs],
            "agent_result_refs": {
                "intent_ingestion": [ref.locator for ref in context.agent_result_refs.intent_ingestion],
                "data_factory": [ref.locator for ref in context.agent_result_refs.data_factory],
                "intent_agent_developer": [ref.locator for ref in context.agent_result_refs.intent_agent_developer],
                "evaluation": [ref.locator for ref in context.agent_result_refs.evaluation],
            },
            "artifact_refs": [ref.locator for ref in context.artifact_refs],
            "correction_budget": {
                "used_rounds": budget.used_rounds,
                "effective_limit": budget.effective_limit,
            },
            "evaluation_attribution": (
                None
                if attribution is None
                else {
                    "summary": attribution.summary,
                    "categories": list(attribution.categories),
                    "related_agent": attribution.related_agent,
                }
            ),
            "best_candidate_artifact": (
                None if context.best_candidate_artifact is None else context.best_candidate_artifact.locator
            ),
            "pending_questions": [q.question for q in context.pending_questions],
            "turn_actions_already_done": list(context.turn_actions),
            # 结果字段放末尾（评审 Major 修复）：build_prompt 的总量截断切尾，
            # 截断应优先吃本字段（自身另有 4000/条软上限），而不是挤掉
            # correction_budget / turn_actions_already_done 等决策关键小字段。
            "professional_agent_results": [
                {
                    "agent_id": item.agent_id,
                    "state": item.state,
                    "data": json.loads(item.payload_json),
                }
                for item in context.turn_agent_results[-2:]
            ],
        }

    def build_prompt(self, context: WorkingContext) -> list[dict[str, str]]:
        """组装 system + user 提示词（确定性；超长截断到配置边界）。"""
        digest = self._context_digest(context)
        # 词汇表只需类别名清单，重路由映射在 system 约束中已声明。
        digest["attribution_vocabulary"] = sorted(category.value for category in AttributionCategory)
        # 词汇表插入后把结果字段重放至末尾，保持"截断优先吃结果"的顺序。
        results = digest.pop("professional_agent_results", None)
        if results is not None:
            digest["professional_agent_results"] = results
        user = json.dumps(digest, ensure_ascii=False, indent=1)
        if len(user) > self._max_context_chars:
            user = user[: self._max_context_chars] + "\n... (truncated)"
        return [
            {
                "role": "system",
                "content": _SYSTEM_PROMPT.replace("{agents}", ", ".join(CALLABLE_AGENT_IDS)),
            },
            {"role": "user", "content": "本轮工作上下文（JSON）：\n" + user},
        ]

    # ------------------------------------------------------------- 决策

    @staticmethod
    def _extract_json(content: str) -> Any:
        """从模型输出提取 JSON 对象（容忍 ```json 围栏与前导/尾随文字）。"""
        text = content.strip()
        fenced = _JSON_BLOCK.search(text)
        if fenced is not None:
            text = fenced.group(1)
        else:
            start, end = text.find("{"), text.rfind("}")
            if start >= 0 and end > start:
                text = text[start: end + 1]
        try:
            return json.loads(text)
        except ValueError:
            return None

    async def decide(self, context: WorkingContext) -> NextAction:
        """调用模型并校验输出；任何非法输出显式拒绝（不落默认路径）。

        非法输出（空/不可解析/校验失败）触发有界重试（最多
        ``_MAX_ATTEMPTS`` 次，重试携带纠正提示）；最终仍非法才显式拒绝。
        错误消息只含错误码与类别，不回显模型推理原文（公共纪律）。
        实验调试：环境变量 ``ORCHESTRATOR_DECISION_DEBUG_DUMP`` 指向一个
        本地文件时，把各次原始输出追加写入该文件（仅服务端本地诊断，
        不进公共消息/日志）。
        """
        prompt = self.build_prompt(context)
        last_error: InvalidDecisionOutputError | None = None
        for attempt in range(_MAX_ATTEMPTS):
            if attempt:
                prompt = [
                    *prompt,
                    {
                        "role": "user",
                        "content": (
                            "上次输出非法（无法解析或不合法）。请只输出一个合法 JSON 对象，"
                            "不要输出其它文字；finish_turn 不得携带 passed 字段。"
                        ),
                    },
                ]
            response = await self._model.invoke(prompt)
            content = getattr(response, "content", None)
            self.debug_dump(content, attempt)
            if not isinstance(content, str) or not content.strip():
                last_error = InvalidDecisionOutputError(
                    ErrorDetail(
                        code="orchestrator.decision_llm_output_invalid",
                        message="llm decision output is empty or not text",
                    )
                )
                continue
            payload = self._extract_json(content)
            if payload is None:
                last_error = InvalidDecisionOutputError(
                    ErrorDetail(
                        code="orchestrator.decision_llm_output_invalid",
                        message="llm decision output is not parseable as a JSON object",
                    )
                )
                continue
            try:
                return parse_next_action(payload)
            except InvalidDecisionOutputError as exc:
                last_error = exc
        raise last_error

    @staticmethod
    def debug_dump(content: Any, attempt: int) -> None:
        """实验调试转储（默认关闭；仅写环境变量指定的本地文件）。

        容量与隐私约束：单次最多写入 ``_DEBUG_DUMP_MAX_CHARS`` 字符（截断
        标记），文件仅服务"端本地诊断用途；模型输出原文不落公共消息/日志。
        """
        import os

        dump_path = os.environ.get("ORCHESTRATOR_DECISION_DEBUG_DUMP", "")
        if not dump_path:
            return
        try:
            text = repr(content)
            if len(text) > _DEBUG_DUMP_MAX_CHARS:
                text = text[:_DEBUG_DUMP_MAX_CHARS] + "...(truncated)"
            with open(dump_path, "a", encoding="utf-8") as fh:
                fh.write(f"--- attempt {attempt} ---\n{text}\n")
        except OSError:
            pass


def build_llm_decision_engine(
    decision_config: Any,
    credentials: Any,
) -> LLMDecisionEngine:
    """按决策配置段装配生产 LLM 引擎（openjiuwen 0.1.16 接线，源码核验）。

    API key 只从 ``CredentialVault`` 按逻辑名取用；model/api_base 缺失是
    配置期显式错误（``InvalidDecisionOutputError`` 形态的公共安全事故由
    配置校验负责，此处抛 ``ValueError`` 由装配层兜底为 ConfigError）。
    """
    llm = decision_config.llm
    if not llm.model or not llm.api_base:
        raise ValueError("decision llm engine requires decision.llm.model and decision.llm.api_base")
    from openjiuwen.core.foundation.llm import (
        Model,
        ModelClientConfig,
        ModelRequestConfig,
    )

    client_config = ModelClientConfig(
        client_provider=llm.provider,
        api_key=credentials.get(llm.credential),
        api_base=llm.api_base,
        timeout=llm.timeout_seconds,
        verify_ssl=llm.verify_ssl,
    )
    request_config = ModelRequestConfig(
        model=llm.model,
        temperature=llm.temperature,
        top_p=1,
    )
    return LLMDecisionEngine(
        Model(client_config, request_config),
        max_context_chars=llm.max_context_chars,
    )
