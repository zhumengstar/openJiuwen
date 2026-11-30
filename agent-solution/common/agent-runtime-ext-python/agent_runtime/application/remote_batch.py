# coding: utf-8

"""远端委派批次的结算规则（Feat-Func-004b §4.6，application 层）。

## 本模块只做判定，不碰 I/O

屏障是否达成、哪些成员还在等、回灌怎么组装——这些是**用例编排规则**，不需要知道成员是
怎么跑的、结果从哪来。批次的执行（并发预算、成员派发、远端会话标识派生、跨轮快照）在
适配层，见 `adapters/outbound/remote/batch_runner.py`。

切分依据是碰不碰外部世界。总体设计的领域层边界表就落位单列了裁定：批次协调组件落
`adapters/outbound/remote/`，application 只留不碰 I/O 的结算规则。

**本模块不得依赖任何适配层类型**——依赖守门器已开穷尽模式，会实际阻断。

## 「汇聚完成」与「可回填恢复」是两个判定

不可合并：成功、失败、拒绝、超时都是结果性终态，**要求输入也算已落定**（成员不再推进，
在等客户端），故汇聚可以完成；但只要还有成员在等输入，就不可回填——半个批次去恢复
上游智能体，它拿到的是残缺结果集。

## 单委托 = size-1 批次

单调用不走另一条代码路径，规范化为 size-1 批次由同一套规则结算。两条路径会导致
单／批语义漂移。

**同一轮可以产出多个委派**：推理型智能体经执行前中断轨（`adapters/outbound/remote/delegation_rail.py`）
委派时，模型同一轮发出的多个远端工具调用各成一个委派，批次按 N 结算（判据：
`test_two_remote_calls_in_one_turn_each_get_their_own_result`）。Python agent-core 的任务管理器
在首个中断出现后取消其余并发轨、只上抛第一个中断时，同轮只有一个委派；其他入口是否仍受这条
限制，未核实。沿革见台账 NAR-0487。
"""
from __future__ import annotations

import logging
from typing import Any, Iterable, Mapping, Optional, cast

from agent_runtime.domain.interrupt_anchor import (
    INTERACTION_TYPE,
    REMOTE_INPUT_STATE,
    REMOTE_INPUT_STATE_FIELD,
    is_blank_text,
)
from agent_runtime.domain.remote.delegation import (
    CATEGORY_OVERLOADED,
    CATEGORY_UNAVAILABLE,
    DEFAULT_INPUT_PROMPT,
    MULTIPLE_REMOTE_INPUT_PROMPT,
    OUTCOME_COMPLETED,
    OUTCOME_FAILED,
    OUTCOME_PENDING_INPUT,
    OUTCOME_SKIPPED,
    OVERLOADED_QUEUE_FULL_MESSAGE,
    OVERLOADED_QUEUE_TIMEOUT_MESSAGE,
    REMOTE_ERROR_FIELD,
    REMOTE_TASK_DID_NOT_COMPLETE,
    SKIP_REASON_MAX_DEPTH,
    MemberOutcome,
    RemoteDelegation,
    RemoteFailureDescriptor,
    SettledSibling,
)
from agent_runtime.domain.result import (
    QueryChunk,
    ResponseMetadataCyclicError,
    response_metadata_plain_copy,
)

_logger = logging.getLogger(__name__)


#: 成员会话标识的中缀，**逐字取存量**（`.legacy-oracle/applications/a2a_service/orchestrator/
#: handlers/remote_agent_handler.py` 的 `_run_one_sub_agent` 与 `_drive_sub_agent`：
#: `f"{conv_id}-sub-{entity_id}"`）。
#:
#: **不含冒号**——冒号是协议库任务标识的分段符，用它拼会让派生出来的会话标识
#: 在解析处被切错段。存量这个中缀本就不含冒号，兼容与安全在此不冲突。
MEMBER_CONTEXT_INFIX = "-sub-"


class RemoteBatchAdmission:
    """批次的**准入规则**：哪些委托被受理、未受理的怎么交代、成员会话怎么派生。

    ## 为什么在 application 而不在适配层

    总体设计 §3.2 裁定「批次协调组件本身的落位 = `adapters/outbound/remote/`；application 只留
    不碰 I/O 的结算规则」，理由逐字是「**切口落在「碰不碰外部世界」这条线上，与洋葱的分层依据
    同源**」。这三条规则**不碰外部世界**——一次整数比较、一次列表切片、一次字符串拼接，零 I/O，
    按同一条标准就该在这一层。用到的符号全在领域层。沿革见台账 NAR-0488。
    """

    @staticmethod
    def depth_exceeded(call_depth: int, *, max_call_depth: int) -> bool:
        """调用深度是否已达上限。

        **深度收敛先于并发判定**：超深的委托根本不该进入调度。反过来先判并发会让
        超深项占用预算，且产生生命周期事件——存量对超深项不产事件。
        """
        return call_depth >= max_call_depth

    @staticmethod
    def _skipped(
        delegations: Iterable[RemoteDelegation], reason: str
    ) -> dict[str, MemberOutcome]:
        """逐项归档为跳过态并带上原因。

        **跳过不是失败**——没发起过就没有失败可言。对外由投射层分流进跳过清单、
        不进结果集（Feat-Func-004b §4.5）。
        """
        return {
            delegation.tool_call_id: MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_SKIPPED,
                skip_reason=reason,
            )
            for delegation in delegations
        }

    @classmethod
    def skipped_for_depth(
        cls, delegations: Iterable[RemoteDelegation]
    ) -> dict[str, MemberOutcome]:
        """调用深度达限时整批的归档结果。"""
        return cls._skipped(delegations, SKIP_REASON_MAX_DEPTH)

    @staticmethod
    def _overloaded(delegation: RemoteDelegation, message: str) -> MemberOutcome:
        """一个没被发起的委托的过载失败。**耗时恒 0**——它没跑过（§8.2.1 对未执行项的表示）。"""
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_FAILED,
            content=message,
            error_code=CATEGORY_OVERLOADED,
        )

    @classmethod
    def overloaded_for_queue_full(
        cls, delegations: Iterable[RemoteDelegation]
    ) -> dict[str, MemberOutcome]:
        """并发配额与等待队列都满时，超出部分的归档结果：**失败，类别过载**。

        照上游 `RemoteInvocationDispatcher` 的 `submit`：运行数未达上限就发起，
        队列未满就入队，否则当场 `fail(FAILED, "REMOTE_OVERLOADED",
        "Remote invocation queue is full")`、不发起远端调用。上游 L2 `Feat-Func-019`
        的错误处理表「并发队列已满」行同此。

        存量的形态是判跳过（原因 `concurrency_limit`）。按「本体跟权威、兼容差异进补丁」的
        裁定取上游形态；与存量的差异见 `upgrade/UPGRADE-GUIDE.md` 的「远端委派超限：与 v0.1.1
        的差异」。

        **类别与文案的选择在这一层**：把它们做成调用方的形参，等于把
        「哪种情形对应哪个结果」这条纯判定留在适配层。沿革见台账 NAR-0489。
        """
        return {
            delegation.tool_call_id: cls._overloaded(delegation, OVERLOADED_QUEUE_FULL_MESSAGE)
            for delegation in delegations
        }

    @classmethod
    def overloaded_for_queue_timeout(cls, delegation: RemoteDelegation) -> MemberOutcome:
        """排队等待超时的成员结果：**失败，类别过载**，文案与队列已满不同。

        照上游 `RemoteInvocationDispatcher` 的 `failExpired`：成员从队列摘出、
        不发起远端调用，`fail(FAILED, "REMOTE_OVERLOADED", "Remote invocation queue
        wait timed out")`。**不是超时类别**：`REMOTE_TIMEOUT` 指远端调用本身太慢，
        这里远端从没收到请求，两者的排查方向不同。
        """
        return cls._overloaded(delegation, OVERLOADED_QUEUE_TIMEOUT_MESSAGE)

    @staticmethod
    def admit(
        members: list, *, budget: int, queue_limit: int, in_flight: int = 0
    ) -> tuple[list, list]:
        """三级准入判定（Feat-Func-004b §4.5；上游 `RemoteInvocationDispatcher` 的 `submit`），
        逐级下落：

        1. 并发上限内 → 立即发起
        2. 队列未满 → 排队等待，等待超时即判过载失败（由执行件计时）
        3. 队列已满 → 当场判过载失败（`overloaded_for_queue_full`），不发起、不产生命周期事件

        可同时在途的上限 = 并发预算 + 队列上限；超出者进第三级。按提交顺序切分，
        与上游先到先得的判定次序一致。返回 `(受理, 队列已满)` 两段。

        参数 in_flight：判定时已在途（运行中与排队中）的成员数，**跨批次共享**（待修清单 B29）：
        上游的预算与队列属于进程级的 `RemoteInvocationDispatcher`，别的批次占着的名额这一批用不了。
        """
        admitted = max(0, budget + queue_limit - in_flight)
        return members[:admitted], members[admitted:]

    @staticmethod
    def member_context_id(parent_context_id: str, agent_id: str) -> str:
        """派生成员调用远端时使用的会话标识——**形态逐字取存量**：`父会话-sub-目标标识`。

        ## 为什么取存量而不是对齐上游

        这是**对外可观察的 wire 值**（南向报文的 `context_id`），落在设计原则「对外兼容」
        （对外与存量逐字节等价）上。上游的形态是「单成员直传父会话、多成员三段拼接」，
        两者不同；用户裁定本条按根设计 §1.1 的默认取存量。该裁定早于「本体跟权威、兼容进补丁」
        的裁定，待按后者复判（harness 问题台账「成员远端会话标识派生与上游不一致」）。

        ## 与需求所指病灶的关系

        技术债需求六把「以主会话标识拼接实体标识作子代理会话键」列为病灶，要的是
        **按次独立的记忆命名空间**。那个能力被权威划到后续特性（`FEAT-002` 明写当前
        版本 `ServeRequest` 不承载 `stateKey`／`memoryScope`，派生规则由后续特性补齐），
        本版给不出；存量形态至少按目标标识分开。

        ## 残余风险（登记，不在本版消除）

        同一批次里两个成员指向**同一个目标**时，二者派生出同一个会话标识，在远端落进
        同一个会话——这正是存量的行为，也是需求六病灶的一部分。消除它要等承载独立记忆
        作用域的那个特性。沿革见台账 NAR-0490。
        """
        return f"{parent_context_id}{MEMBER_CONTEXT_INFIX}{agent_id}"


class RemoteBatchSettlement:
    """批次结算规则。全部为静态判定，不持有状态、不做 I/O。"""

    @staticmethod
    def barrier_satisfied(outcomes: dict[str, MemberOutcome]) -> bool:
        """屏障：全部成员达稳定态（完成 / 结构化失败）才可恢复上游智能体。

        成员处于要求输入态时屏障不满足——父任务挂起等客户端输入（§4.4），
        而不是带着半个批次去恢复。

        空结果集判**未达成**：没有成员意味着批次尚未产出任何结果，
        此时回填等于拿空结果集去恢复。
        """
        return bool(outcomes) and all(member.is_settled for member in outcomes.values())

    @staticmethod
    def pending_members(outcomes: dict[str, MemberOutcome]) -> list[MemberOutcome]:
        """仍在等待客户端输入的成员。

        屏障未达成时**并列暴露全部**，不只报第一个——客户端需要一次看到所有待补充项，
        逐个暴露会让它以为补完一个就完了。
        """
        return [member for member in outcomes.values() if member.outcome == OUTCOME_PENDING_INPUT]

    @staticmethod
    def public_interrupt(
        waiting: Iterable[MemberOutcome], tool_names: Mapping[str, str]
    ) -> dict[str, Any]:
        """等输入的成员 → 父 Task 的中断值（上游 `RemoteInvocationBatchMapper.publicInterrupt`）。

        形态逐字照上游：`{type: "__interaction__", state: "input_required", message, items}`，只有一个
        成员时同样是这个信封。每项 `toolCallId` 必有、`toolName` 有才写、`message` 为成员的提示；外层
        `message` 只有一个成员时取它的提示，多个时为 `Multiple remote agents require input`。权威 L2
        `Feat-Func-019` 父 Task 公开中断一节与 `Feat-Func-004` §2.4（INPUT_REQUIRED 与定向续接契约）
        要求客户端按 `items[].toolCallId` 定向回答。

        `tool_names`：调用标识 → 工具名。本轮重跑的成员取自委派，续轮从快照还原的同批成员取自快照
        （`WaitingSibling.tool_name`，上游 `restore` 同）；取不到的那几项不写。沿革见台账 NAR-0491。
        """
        items: list[dict[str, Any]] = []
        for member in waiting:
            item: dict[str, Any] = {"toolCallId": member.tool_call_id}
            tool_name = tool_names.get(member.tool_call_id) or ""
            if tool_name.strip():
                item["toolName"] = tool_name
            item["message"] = member.content or DEFAULT_INPUT_PROMPT
            items.append(item)
        return {
            "type": INTERACTION_TYPE,
            REMOTE_INPUT_STATE_FIELD: REMOTE_INPUT_STATE,
            "message": items[0]["message"] if len(items) == 1 else MULTIPLE_REMOTE_INPUT_PROMPT,
            "items": items,
        }

    @staticmethod
    def build_backfill(
        outcomes: dict[str, MemberOutcome], delegations: Iterable[RemoteDelegation]
    ) -> "dict[str, str | dict[str, Any]]":
        """构造**单次**回灌映射：上游智能体的定位键 → 成员结果值。

        **值的类型是两支的联合**：成功项是远端内容本身、非成功项是结构化结果
        （权威 `CL-1a1ec6f08169` 的 MUST，见 `MemberOutcome.to_backfill_value`）。

        键做一次翻译：runtime 内部按委托关联键关联，上游智能体按**节点标识**回灌
        （逐项分发进各自的节点会话）。无节点标识的委派回退用委托关联键作键——
        回退是为不丢结果，但会落错节点，故同时告警。沿革见台账 NAR-0492。
        """
        by_call = {delegation.tool_call_id: delegation for delegation in delegations}
        backfill: "dict[str, str | dict[str, Any]]" = {}
        for tool_call_id, outcome in outcomes.items():
            delegation = by_call.get(tool_call_id)
            key = (delegation.node_id if delegation else "") or tool_call_id
            if delegation is not None and not delegation.node_id:
                _logger.warning(
                    "委派缺 node_id，回灌回退用 tool_call_id 作键：tool_call_id=%s agent=%s",
                    tool_call_id, delegation.agent_id,
                )
            backfill[key] = outcome.to_backfill_value(delegation.agent_id if delegation else "")
        return backfill

    @staticmethod
    def build_response_metadata(
        outcomes: dict[str, MemberOutcome],
        siblings: Iterable[SettledSibling] = (),
    ) -> dict[str, dict[str, Any]]:
        """落定后的元数据映射（Feat-Func-001b §4.5.1）：委托关联键 → 完成成员的元数据。

        这一次落定时处于完成态且元数据非空的成员，加批次内更早轮次已落定的同伴
        （经 `SettledSibling.response_metadata`），**按 `toolCallId` 分组、不合并不同调用**
        （上游 `BatchResolution.responseMetadata` 按 toolCallId 分组）：两个成员带同名键不同值时，
        各自的键各留一份，不同调用的同名字段互不覆盖。非完成成员的元数据构造时已归一
        为空，不会进映射。
        """
        grouped: dict[str, dict[str, Any]] = {}
        for sibling in siblings:
            if sibling.response_metadata:
                grouped.setdefault(sibling.tool_call_id, dict(sibling.response_metadata))
        for tool_call_id, outcome in outcomes.items():
            if outcome.response_metadata:
                grouped[tool_call_id] = dict(outcome.response_metadata)
        return grouped


#: 流结束而远端没给出终态时的成员失败文案（待修清单 N93）。上游原文为
#: 「Remote agent '<名>' closed the stream before a terminal event」，本侧对外文案用中文、事实相同。
STREAM_CLOSED_BEFORE_TERMINAL = "远端在给出终态前关闭了流"


class RemoteMemberOutcomeRules:
    """单个远端成员的结果归结规则——**纯判定，无 I/O**。

    ## 为什么在 application 而不在适配层

    根设计 §3.2 的切口标准逐字：「批次协调组件本身的落位 = `adapters/outbound/remote/`；
    **application 只留不碰 I/O 的结算规则**……切口落在「碰不碰外部世界」这条线上」。
    本规则的输入是**已经消费完的结果块**，输出是一个值对象，全程不碰外部世界——
    按那条切口它属 application。沿革见台账 NAR-0493。
    """
    @staticmethod
    def classify(
        delegation: RemoteDelegation,
        texts: list[str],
        error: Optional[QueryChunk],
        interrupt: Optional[QueryChunk],
        final_text: str = "",
        *,
        terminal_seen: bool = False,
        answer: str = "",
        response_metadata: Optional[Mapping[str, Any]] = None,
    ) -> MemberOutcome:
        """把消费到的结果块归结为一个成员结果。

        **判定顺序即优先级**，不可调换：

        1. **错误优先于中断**——远端先要求输入、随后失败时，最终事实是失败
        2. **中断优先于完成**——有中断说明远端在等输入，此时的文本是提示不是结果
        3. **无终态判不可用**——流结束而既没错误、也没中断、也没收到完成，不论之前产出过多少产物，
           都说明远端没给出结局（上游 `completeOutcomeOnStreamEnd` 落 `REMOTE_UNAVAILABLE`，待修清单 N93）。
           **不判完成**：把没说完的话当作成功，会让父智能体拿着半截结果继续推理

        完成时的内容**取终答，不拼增量**（§8.2.0）——终答帧在本版是双写的
        （既作 artifact、又随终态），一起拼会让同一段文本出现两次。
        远端完成而未给终答时回落为增量拼接。

        **失败的类别与远端自报的描述分开放**：类别取错误帧的 `code`（本地归类，远端失败终态恒为
        `REMOTE_BUSINESS_FAILURE`），远端自报的描述从错误帧数据的 `remoteError` 解码进
        `remote_failure`——照上游 `RemoteInvocationBatchMapper.applyOutcome`：`fail(FAILED,
        outcome.resultCategory(), ...)` 之后另存 `member.remoteFailure = outcome.remoteFailure()`。
        本地产出的错误帧（超时、不可达）没有这个键，解码得 `None`。

        **失败正文已由传输件从状态与当前任务产物中取定**，照上游 `completeTaskOutcome`；本规则只照
        `applyOutcome` 在结果仍为 Java 空白时取「Remote task did not complete」。不得再取逐帧终答或增量，
        它们可能来自已被替换的产物或重订阅前的旧流。参数 answer 为既有调用方保留，不再作为失败回落来源。
        """
        if error is not None:
            message = error.message or ""
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content=REMOTE_TASK_DID_NOT_COMPLETE if is_blank_text(message) else message,
                error_code=error.code or CATEGORY_UNAVAILABLE,
                remote_failure=RemoteFailureDescriptor.decode(error.data.get(REMOTE_ERROR_FIELD)),
            )
        if interrupt is not None:
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_PENDING_INPUT,
                content=interrupt.content or "",
                error_code="INPUT_REQUIRED",
            )
        if not terminal_seen:
            # **流结束而没有终态 = 远端不可用，不论之前产出过什么**。
            #
            # 上游 `A2ARemoteAgentClient.completeOutcomeOnStreamEnd`：流正常结束时结果还没落定，
            # 就以「Remote agent '<名>' closed the stream before a terminal event」令本次调用失败，
            # `RemoteInvocationBatchMapper.applyOutcome` 按原文归类——原文不含限流与协议类字样，
            # 落 `REMOTE_UNAVAILABLE`。不判协议错误；流里产出过普通产物时也不判完成、不回灌
            # 产物拼接——那会把没说完的话当成结果。沿革见台账 NAR-0494。
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content=STREAM_CLOSED_BEFORE_TERMINAL,
                error_code=CATEGORY_UNAVAILABLE,
            )
        # 完成态的远端元数据深拷贝：嵌套不随输入共享，浅拷贝只拷外层、改嵌套会
        # 波及已落盘成员结果。plain-copy 遇只读映射归一（copy.deepcopy 会崩），失败按空
        # （元数据是附加结果，不拖垮正文的成功；两个完成分支共用这一份，不各拷一次）。
        # 沿革见台账 NAR-0495。
        try:
            _completion_meta = cast(
                "dict[str, Any]",
                response_metadata_plain_copy(response_metadata or {}),
            )
        except ResponseMetadataCyclicError:
            # 带环对象复制失败（进程内构造的带环对象）：显式失败，
            # 不退化为空映射（001b 第 796 行；整改批 4 第 2 节裁定）。
            # **按类型分流，不按文字**（lead-0394）：宿主遍历异常不在此列。
            _logger.warning(
                "远端成员元数据复制失败（循环引用），成员按失败处理", exc_info=True
            )
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_FAILED,
                content="远端成员的响应元数据存在循环引用",
                error_code="REMOTE_BUSINESS_FAILURE",
            )
        except Exception:  # noqa: BLE001
            _logger.warning(
                "远端成员元数据复制失败，元数据按空处理", exc_info=True
            )
            _completion_meta = {}
        if not final_text and not texts:
            # **收到终态、正文为空 = 完成**。
            #
            # 上游 `A2ARemoteAgentClient` 的 `completeTaskOutcome` 逐字如此：
            # 终态是 `TASK_STATE_COMPLETED` 时 `taskText.isBlank() ? statusText : taskText`，
            # 而**状态原样带出**（`resultCategory(COMPLETED)` 返回 `"COMPLETED"`），
            # 回落后仍为空也不改判。存量同法：COMPLETED 恒正常返回。沿革见台账 NAR-0496。
            return MemberOutcome(
                tool_call_id=delegation.tool_call_id,
                outcome=OUTCOME_COMPLETED,
                content="",
                # 空正文完成同样带出远端元数据（Feat-Func-001b 用例 49）。
                response_metadata=_completion_meta,
            )
        return MemberOutcome(
            tool_call_id=delegation.tool_call_id,
            outcome=OUTCOME_COMPLETED,
            content=final_text or "".join(texts),
            # 完成成员的远端元数据随结果走；非完成分支构造时归一为空（构造器兑底）。
            response_metadata=_completion_meta,
        )
