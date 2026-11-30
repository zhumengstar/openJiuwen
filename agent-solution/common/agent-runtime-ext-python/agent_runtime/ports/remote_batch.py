# coding: utf-8

"""远端委派批次的执行端口（Feat-Func-004b §3.1）。

## 它划的是哪条线

编排层要的是「把这组委托跑完，给我各成员的结果」；**怎么跑**——并发预算、成员派发、
远端会话标识派生、批次跨轮快照——全是与外部世界打交道的活，归适配层。

本端口只表达前者。它是**编排端口**，不是存储端口：方法面里没有任何存取语义，
实现方内部如何持久化批次状态，编排层不知道也不需要知道。

## 与「不新增批次存储 SPI」的关系

上游《并行下游智能体任务生成与交接》详细设计禁止新增批次存储 SPI，要求协调器直接复用
已有的任务存储。本端口不违反该条：它不是存储抽象，实现方正是**直接复用注入的任务存储**，
不新增落盘通道、不新增键前缀、不新增过期策略。

## 签名里不得出现协议类型

参数与返回一律是领域对象或纯 Python 类型。端口是编排层与适配层的接触面，
一旦让 `Task`、卡片或客户端类型出现在这里，协议对象就等于被带进了内核。
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Callable, Iterable, Mapping, Optional, Protocol, Union, runtime_checkable

from agent_runtime.domain.context import ServeRequest
from agent_runtime.domain.remote.delegation import (
    MemberOutcome,
    RemoteContinuationRejected,
    RemoteDelegation,
    SettledSibling,
)
from agent_runtime.domain.result import QueryChunk
from agent_runtime.ports.remote import CancellationSignal


@dataclass(frozen=True)
class ReadyBatchResume:
    """批次成员已全部落定、影子还在：以快照里同一份结果重新恢复本地智能体（`waiting_member` 的第四种答复）。

    对应上游 `RemoteInvocationBatchCoordinator.resumeReadyBatch` 交回的 `batchMapper.resolution(batch)`：
    影子是 `READY_TO_RESUME` 时不再调用任何远端成员，编排层以同一个结果集合重新执行本地智能体的续跑
    （权威 L2 `Feat-Func-019`：Core 报错时保留快照，「后续仍使用该快照中的同一 `batchId` 和结果集合
    重新执行 Core resume，不重新调用已完成的远端成员」）。

    参数 results：这个批次每个成员落定时的回灌值，按快照条目的次序；编排层按
    `node_id or tool_call_id` 组回灌映射，与续轮补齐同批结果的键同一规则。
    参数 request：影子里存的原请求（`run_batch` 的 `parent_request`）恢复出的执行请求，照上游
    `RemoteInvocationBatchMapper.continuationRequest`；影子里没存时为 `None`（上游同样回落到调用方手里那一份）。
        推送回调触发的自动续跑没有入站请求，拿它恢复本地智能体，身份、流式标记与消息才与原请求一致（待修清单 N134）。
    """

    results: tuple[SettledSibling, ...]
    request: Optional[ServeRequest] = None

    @property
    def tool_call_ids(self) -> tuple[str, ...]:
        """这个批次的全部成员，供续跑正常结束后删影子（`complete_resume`）。"""
        return tuple(result.tool_call_id for result in self.results)


@runtime_checkable
class RemoteBatchRunner(Protocol):
    """跑一个远端委派批次，产各成员结果。"""

    async def run_batch(
        self,
        delegations: Iterable[RemoteDelegation],
        *,
        parent_context_id: str = "",
        parent_task_id: str = "",
        #: **本轮**的链路标识（需求九）：南向会话上下文若只从首跳快照取，第二轮起南向带的
        #: 仍是首轮那个值，下游按它记的日志与本轮日志串不起来。
        #: **形参次序与实现一致**——端口与实现的参数序列有判据逐项比对。沿革见台账 NAR-0702。
        parent_trace_id: str = "",
        agent_id: str = "",
        call_depth: int = 0,
        #: 成员的**发起边界与中间输出**的转发钩子；不传即不转发。
        #:
        #: **同步回调、参数全是领域对象**——本端口明禁协议类型入参（见模块说明），
        #: 这一条同样适用于回调的参数面。做成协程会让批次的消费循环等在转发上，
        #: 而转发的下游是父流：父流慢就会把远端调用一起拖慢。
        #:
        #: **它承载两类帧**：成员真正被发起时的一帧 `node_start`（见下方必须保证的第五条），
        #: 与该成员随后的每一帧过程输出。实现须经它送发起边界，否则全部 `node_start`
        #: 静默消失。沿革见台账 NAR-0703。
        on_member_output: Optional[Callable[[RemoteDelegation, QueryChunk], None]] = None,
        #: 本批次的**协作式取消标志**；不传即本批次不可协作式取消。
        #:
        #: **它不是可选能力，是正确性的一部分**——取消发生而实现读不到它时，
        #: 成员会被归结为完成态，半截内容当完整答复上对外面。这一点与上面的
        #: 转发钩子相反：钩子缺失只是少几帧过程输出，取消标志缺失是**错误的落态**。
        #: 故实现方不得按签名探测「调用器支不支持」来决定传不传，须无条件透传。
        cancel_signal: Optional[CancellationSignal] = None,
        #: 本轮的执行请求。实现把它按上游 `RemoteInvocationBatchMapper.requestSnapshot` 的形态存进批次影子
        #: （会话标识、流式标记、非空白的用户／空间／租户、消息、去掉续接保留键的元数据），批次全部落定后
        #: 推送回调触发的自动续跑据它恢复原请求（`ReadyBatchResume.request`，待修清单 N134）。不传即不存，
        #: 自动续跑回落到续跑入口自己的调用上下文。
        parent_request: Optional[ServeRequest] = None,
    ) -> dict[str, MemberOutcome]:
        """并发执行批次，按委托关联键归档结果。

        参数 delegations：同轮产生的全部委托。空集合返回空字典，不视为异常。
        参数 parent_context_id：父请求的会话标识。多成员批次据此按目标派生远端会话标识；
            同一目标的成员共用派生会话，不同目标的成员各自独立。
        参数 parent_task_id：父任务标识，用于定位承载批次快照的影子任务。
        参数 agent_id：发起委派的本地智能体标识，与父任务标识共同定位影子任务。
        参数 call_depth：本次派发所处的调用深度。**必须逐层传递**——递归深度收敛
            靠它判定「达限即拒」；端口漏了这个参数，实现即使有也接不上，
            深度会恒为初值而收敛静默失效。
        返回：委托关联键 → 成员结果。**含未达稳定态的成员**（如仍在等客户端输入），
            由调用方按结算规则判定屏障是否达成。

        实现者必须保证：
          - **成员失败隔离**：单个成员失败转为该成员的结构化失败结果，不取消同批其他成员；
          - **超出并发预算的委托先排队，不得静默丢弃**：队列已满、或排队等待超时的成员
            须出现在结果里，落态为失败、类别 `REMOTE_OVERLOADED`，且不发起远端调用
            （照上游 `RemoteInvocationDispatcher` 的 `submit` 与 `failExpired`）。
            队列上限配 0 时不排队，超出并发预算的成员当场判过载。
            存量形态是截断进跳过清单，本体按「本体跟权威」取上游形态；
          - **批次标识跨轮一致**：有成员等待客户端输入时父任务挂起，续轮到达后各成员
            必须重新得到与首轮完全相同的远端会话标识，否则远端会话对不上；
          - 结果按委托关联键归档，**不得按完成顺序、工具名或目标智能体匹配**；
          - **成员真正被发起时，经 `on_member_output` 送出一帧发起边界**：
            用 `QueryChunk.of_event("node_start", data={"entity_name": <被调方标识>})`
            构造——**事件名必须落在 `of_event` 的事件名位**（即结果块的 `event_type`），
            不能只写进 `data`。编排层按这个位置识别它并转成对外的边界帧；
            换个载体则该帧被当成普通过程输出，收敛边界随之归零、事件名在 wire 上丢失。
            「真正被发起」是硬边界：
            深度超限、队列已满与排队超时的成员**不得**产生这一帧——存量对超限项一帧不发
            （`remote_agent_handler.py` 的 `_handle_delegate` 起的派发准入，超限项只进跳过清单）。
            **这一条只有实现者能保证**：准入判定在实现内部，调用方看不见谁被发起了，
            而它决定对外的收敛边界发给谁。
          - **`cancel_signal` 无条件透传给每个成员调用，且成员调用须逐帧检查它**：
            置位时该成员归结为取消态（`outcome` 取消值）、批次照常收敛，
            **不得归结为完成**。存量在同一情形报
            `{"event":"node_end","status":"cancelled","reason":"用户取消"}`
            （`remote_agent_handler.py` 的 `_build_sub_agent_card`），归成完成即对外兼容破坏：
            集成方收到 `status=done` 与一段半截文本，无从知道这一轮被取消过。
            **不得按签名探测决定传不传**——探测落空时静默失能，而失能的表现
            恰是上面那个错误落态。

        沿革见台账 NAR-0704。
        """
        ...

    async def waiting_member(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_id: str,
        targeted_inputs: Optional[Mapping[str, str]] = None,
    ) -> Union[tuple[RemoteDelegation, ...], ReadyBatchResume, RemoteContinuationRejected, None]:
        """判本轮续接是否指向远端等待点，或指向一个已全部落定、影子还在的批次；四种答复。

        参数 parent_task_id、agent_id：定位本父任务的批次，与 `run_batch` 同义。
        参数 tool_call_id：本轮续接的锚点（首轮对外中断投影的续接锚点），可为空。
            **它不是定向输入**：锚点只是最近一帧中断的标识，只用来判「这个等待点是否已被另一条续接占住」。
        参数 targeted_inputs：本轮的定向续轮输入（委托关联键 → 输入文本，`ServeRequest.remote_tool_inputs`），
            由入站适配层从本轮消息里带 `metadata.toolCallId` 的文本片段解析出来；为空即本轮未定向。

        **续接先续远端等待点、再续本地智能体**（上游 L2 `Feat-Func-008` §1.2（能力对齐矩阵）「同 Task 续接」行：
        「Runtime 必须先恢复原本地或远端等待链」；上游 `A2AEnabledServeOrchestrator` 的
        `tryResumePending` 先于 `runAgentAndCaptureInterrupt`）。编排层据返回值决定这一轮交给谁：

        | 返回 | 含义 | 编排层 |
        |---|---|---|
        | `None` | 没有远端等待点 | 续接交给本地智能体 |
        | 委派元组（一至多个） | 选中的远端成员已被本次续接占住 | 以各成员的输入续发远端 |
        | `ReadyBatchResume` | 批次成员已全部落定、影子还在（见下方第一条） | 不调远端，以其中的结果集合恢复本地智能体 |
        | `RemoteContinuationRejected` | 有远端等待点但不能续发，或本轮带定向输入而没有可续的远端成员 | 产出错误帧，不调本地智能体 |

        实现者必须保证：
          - **批次成员已全部落定而影子还在时，答 `ReadyBatchResume`，不调远端**（上游 `resume` 见影子为
            `READY_TO_RESUME` 即走 `resumeReadyBatch`，交回 `batchMapper.resolution(batch)`）。影子要到本地智能体
            以批次结果续跑完成时才删（`complete_resume`，照上游 `completeResume`），续跑被取消、抛错或产出错误帧时它留着；
            最后一个等输入的成员被推送回调落定时，执行端口经宿主装配的续跑入口重入父任务、以批次结果恢复本地
            智能体（`ports/callback.py` 的 `ContinuationSource`，照上游 `recoverShadow` 的 `submitContinuation`），
            未装配续跑入口时影子留着、等客户端再发一轮。「全部落定」看快照里最近写入的
            那个批次：每个成员都在完成、失败或超时态且带回灌值；有成员还在排队或运行中不算。
            带定向输入时目标都须是这个批次的成员（本轮的定向文本不用，上游同），有一个不是即按定向顺序报第一个
            `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`（正文为「码: 委托关联键」）。**不带定向输入时还要本轮的续接锚点
            为空或就是这个批次的成员**：锚点是本地智能体自己的中断时，那份快照是早先一轮留下的，客户端这一轮
            回答的是本地中断，交本地智能体——上游对每个请求都先查影子，快照活不过下一个请求，本仓只对续接与
            带定向输入的请求查，快照可能活过一个新轮次；
          - **本轮带定向输入、却没有成员在等输入、也没有已全部落定的批次时不交本地，拒绝**（上游 `resume`）：
            没有批次快照即 `REMOTE_BATCH_PARENT_MISMATCH`；有快照（成员还在排队或运行中）时某个目标不是批次
            成员即 `REMOTE_TOOL_INPUT_TARGET_UNKNOWN`，否则 `REMOTE_BATCH_PARENT_MISMATCH`。交本地会把回应远端的
            输入当成本地智能体的续接输入。编排层对不是续接、但带了定向输入的请求同样调本方法；**端侧工具的续接除外**：
            原 Task 上的中断项全部是端侧工具时，编排层不调本方法、直接交本地智能体（上游
            `A2AEnabledServeOrchestrator.isClientToolResume` 先于 `resume`），那时文本片段上的
            `metadata.toolCallId` 指的是本地智能体挂起的工具调用，不是远端成员；
          - **挑选续发的成员照上游 `resumeWaitingBatch`**（上游 L2 `Feat-Func-019` §6.3 与 §10）：
            没有定向输入时，等输入的成员恰好一个即选它，不止一个即拒（`REMOTE_TOOL_INPUT_TARGET_REQUIRED`），
            不挑其中一个续发——屏障只看得到被续发的那一个，会以半个批次恢复本地智能体；
            有定向输入时只选被定向的成员，目标不在批次里拒（`REMOTE_TOOL_INPUT_TARGET_UNKNOWN`）、
            目标不在等输入拒（`REMOTE_TOOL_INPUT_STATE_CONFLICT`），任一目标不合法即整条拒绝、一个不选；
            没被定向的等输入成员保持等输入；
          - 命中时把认领**记在进程内**（照上游 `RemoteInvocationCoordinatorState` 的实例字段
            `activeByParent`），**不改写批次快照**：续发期间快照上被选中的成员仍是等输入（上游
            `resumeWaitingBatch` 置排队的是内存批次对象，不调 `saveShadow`）。写进快照的认领在进程
            崩溃后无人清除，这个等待点从此续不上；记在内存里，重启即释放。选中多个成员时它们共用
            一条认领、一个认领标记；
          - 本父任务的批次上已有进程内认领时拒绝（`REMOTE_BATCH_ALREADY_ACTIVE`），**与锚点无关**，
            也无论此时有没有别的成员在等输入：锚点为空、指向别的成员，或被占着的成员已被回调改掉
            等输入态时照样拒——同一等待点只被一条续接推进一次（`CL-c9a64a25cfd9`，MUST）。
            这一判定先于目标核对。锚点指向的成员在快照上停在排队或运行中时同样拒绝
            （本层早先版本写出的快照形态）；
          - 选中的成员缺远端任务标识或目标智能体时拒绝（`REMOTE_BATCH_MEMBER_INVALID`），
            不以空标识续发——那会让远端新建一个 Task；
          - 返回的每个委派携带首轮远端 Task 的标识（`remote_task_id`）；
          - 返回的委派携带同批其他成员已落定的结果（`batch_siblings`），编排层据此回灌整个批次，
            不以半个批次恢复本地智能体（上游 `RemoteInvocationBatchMapper` 的 `restore` 与 `resolution`）；
          - 返回的委派携带同批仍在等输入、本轮没被定向到的成员（`waiting_siblings`），编排层据此判屏障：
            它们还在等，本地智能体就不恢复，父任务再次挂起并把它们一并暴露（上游 `resolveSettledBatch`）；
          - **读快照的存储异常原样上抛，不当作没有快照**：吞掉就退回「交给本地智能体」，
            正是本方法要消除的那种静默。

        沿革见台账 NAR-0705。
        """
        ...

    async def complete_resume(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_ids: tuple[str, ...],
    ) -> None:
        """本地智能体以批次结果续跑完成：删掉这个批次的影子任务（照上游 `completeResume`）。

        参数 parent_task_id、agent_id：定位本父任务的批次，与 `run_batch` 同义。
        参数 tool_call_ids：本次回灌所属批次的全部成员（本轮跑的与同批已落定的），
            用来确认影子装的是这个批次。

        编排层在本地智能体的这一轮续跑**正常结束**时调用它——结束于终答或结束于本地智能体
        自己的又一次中断都算；续跑被取消、抛错或产出错误帧时不调用（上游 `runAgentAndCaptureInterrupt`
        的 `onComplete` 调 `completeResume`，取消与 `onError` 调 `abortResume`、不删影子）。
        调用发生在处置续跑新产生的委派**之前**，下一个批次的影子不会被这一次删掉。

        **为什么必须删**：批次落定、本地智能体已拿到整批结果之后，快照上的成员条目
        若还在，一条迟到的「要求输入」回调会把失败或超时的成员改回等输入（回调认领照上游
        只跳过已完成的成员），下一次对本地中断的续接就被路由到远端。删掉之后，迟到回调
        认领不到任何成员：`claim_callback` 返回假并把它记进早到回调表（上游 `recoverCallback`
        找不到影子时 `rememberEarlyCallback`、返回假，推送接收端回「未找到绑定」）。

        实现者必须保证：
          - 只删装着这个批次的影子：影子的成员条目里没有 `tool_call_ids` 中任何一个时不删
            （上游按 `runtime.remoteBatchId` 与影子里的 `batchId` 比对，不等不删）；
          - 没有影子时为空操作；
          - 不抛：本地智能体的输出已经交给客户端，删除失败记错误日志，不把一轮已完成的续跑改判成失败。
        """
        ...

    async def release_wait_point(
        self,
        *,
        parent_task_id: str,
        agent_id: str,
        tool_call_id: str,
        claim: str = "",
    ) -> None:
        """释放被 `waiting_member` 占住、却没有真正续发的等待点。

        参数 parent_task_id、agent_id：定位本父任务的批次，与 `run_batch` 同义。
        参数 tool_call_id：被占住的成员。
        参数 claim：`waiting_member` 交出的委派上的认领标记（`RemoteDelegation.claim_token`）。
            非空时，实现者必须只在进程内的认领仍是它时才释放——等待点已被另一条续接
            认领时，迟到的还回不得释放那条认领，否则同一等待点会被推进两次
            （`CL-c9a64a25cfd9`）。空值按 `tool_call_id` 释放，供不经认领的调用方使用。
            定向续轮一次占住的多个成员共用一条认领：释放其中任一个即释放整条，其余的释放为空操作。

        编排层在占住等待点之后、批次开跑之前收到协作式取消或流被关闭时调用它：
        此时远端没有收到补充、本地智能体也没有被恢复，不还回去，这个等待点此后恒被判
        「已被另一条续接推进」（`CL-c9a64a25cfd9`：同一等待点只被一条合法续接推进一次，
        而不是永远不再被推进）。

        实现者必须保证：
          - 只释放进程内的认领，不改写批次快照（认领从未改写它）；带认领标记时还须标记仍是它；
          - 不抛：调用方正处在取消或关闭流的收尾路径上。
        """
        ...
