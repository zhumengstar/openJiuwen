# coding: utf-8
# 超长行全在注释与文档串：权威路径必须连写才可复制跳转，Markdown 表格断行即损坏。
# 对齐上游 checkstyle 对 Javadoc 续行的同类排除；代码行宽由 ruff formatter 保证。
# pylint: disable=line-too-long


"""完成回调的接收入口（Feat-Func-001b §3.1 落位、§3.2 包结构）。

## 为什么必须本版自建

协议库的路由目录只提供卡片、JSON-RPC、自定义 REST 三类，**没有回调接收路由**；
库内与回调相关的代码全在**投递侧**（受信校验、配置存储、发送）。故权威列为强制能力的
「固定接收入口」在 Python 侧无库支持，须自建。

## 落位

它是对外 HTTP 入口、承载协议对象与鉴权，**落在进站适配层**，与 JSON-RPC 桥接同层。
它的回灌动作**经编排入口进入**，不直连领域层或端口实现——这是类图上「只有执行桥接与
回调接收两处向内、且都只经编排入口」那条约束。

## 五步，顺序不可调换（§4.6）

1. **鉴权** —— 未通过即拒绝，**不得进入任务存储或业务处理**
2. **受信来源校验** —— 复用与投递侧同一份受信清单
3. **幂等去重** —— 按通知标识原子判重，重复通知直接返回成功且不产生副作用
4. **关联本地绑定** —— 由通知定位到本地父任务
5. **回灌** —— 经编排入口进入，不直连领域层

**顺序即安全边界**：把去重或关联提到鉴权之前，等于让未鉴权请求触达存储。

## 幂等为什么必须原子

用「存在性查询 + 写入」两步是读后写：多副本并发下双双判为未见过，于是重复回灌。
而回灌会恢复等待中的执行链、**有副作用非天然幂等**。故必须单条原子命令判重——
端口的条件写入正是为此存在。
"""

from __future__ import annotations

import hashlib
import json
import logging
from typing import Any, Optional, Protocol, runtime_checkable

from agent_runtime.ports.cache import RuntimeRedisClient
from agent_runtime.ports.callback import CallbackSink
from agent_runtime.ports.contract import satisfies

_logger = logging.getLogger(__name__)

#: 通知标识的请求头。形态对齐上游同名实现。
NOTIFICATION_ID_HEADER = "X-A2A-Notification-Id"

#: 幂等判重键的命名空间。
#:
#: **前缀取 `a2a:`**，遵从数据架构视图「键命名空间按属主」那条：runtime 自己的键
#: 一律用该前缀，业务方的键由其自行定义。依据是权威 FEAT-003 的键空间隔离要求——
#: 属主可辨的前缀是隔离得以实施的前提，共用一个宽泛前缀就无从按属主清理或迁移。
#: 与详设 §5 的键面表一致。沿革见台账 NAR-0064。
DEFAULT_DEDUPE_KEY_PREFIX = "a2a:push-notify:"

#: 判重键的存活期。取值须长于「同一通知的最大重试跨度」，
#: 短了会让迟到的重试被当成新通知重复回灌。
DEFAULT_DEDUPE_TTL_S = 604800


class CallbackRejected(Exception):
    """回调被拒绝。携带对外状态码与原因，由路由层译为 HTTP 响应。"""

    def __init__(self, status: int, reason: str) -> None:
        super().__init__(reason)
        self.status = status
        self.reason = reason


@runtime_checkable
class CallbackAuthorizer(Protocol):
    """回调鉴权扩展点。

    **权威不固定认证授权协议**，只要求回调能力必须具备授权校验的位置。故此处只定接口，
    不定协议——宿主注入自己的实现（签名校验、令牌、双向证书皆可）。

    未注入时的行为见 `PushCallbackReceiver` 的构造说明：**默认拒绝**，不默认放行。
    """

    async def authorize(self, headers: dict, body: dict) -> bool:
        """判定该回调是否被授权。返回否即拒绝，不抛异常。"""
        ...


class PushCallbackReceiver:
    """完成回调的接收器。

    构造参数 orchestrator：编排入口。回灌**只经它**进入，不直连领域层或端口实现。
    构造参数 cache：存储端口，用于幂等判重。
    构造参数 authorizer：鉴权扩展点。**不注入即默认拒绝全部回调**——
        默认放行会让一个未配置鉴权的部署对外敞开一个能触发执行的入口，
        而部署方往往不知道自己没配。默认拒绝会在第一次回调时就暴露配置缺失。
    构造参数 dedupe_key_prefix：判重键前缀，部署方可覆盖。
    构造参数 dedupe_ttl_s：判重键存活期。
    """

    def __init__(
        self,
        orchestrator: Any,
        cache: RuntimeRedisClient,
        *,
        authorizer: Optional[CallbackAuthorizer] = None,
        dedupe_key_prefix: str = DEFAULT_DEDUPE_KEY_PREFIX,
        dedupe_ttl_s: int = DEFAULT_DEDUPE_TTL_S,
        #: 批二：安全决策上报面（DFX-001 审计五类决策之一）。
        #: 签名 `(conversation_id=?, decision=?, resource=?, reason=?, tenant_id=?)`。
        #: 不注入则不上报（未启用批二时零行为）。
        security_observer: Optional[Any] = None,
    ) -> None:
        self._orchestrator = orchestrator
        self._cache = cache
        self._authorizer = authorizer
        self._prefix = dedupe_key_prefix
        self._ttl_s = dedupe_ttl_s
        self._security_observer = security_observer

    def _dedupe_key(self, notification_id: str) -> str:
        return f"{self._prefix}{notification_id}"

    def _record_security(self, decision: str, reason: str, headers: Optional[dict] = None) -> None:
        """安全决策上报。失败只记日志，不影响判定本身。

        租户与会话照上游 `AuditSecurityDecisionAspect`（扩展 origin/common 现行版）：租户取本次请求的 `x-tenant-id` 头，
        缺失或空白落 `unknown`；会话在鉴权这一刻取不到（鉴权早于会话绑定），落 `unknown`。此前会话取回调体里的远端 taskId、
        租户恒为空，正常租户查不到自己的安全证据（基线即存在）。沿革见台账 NAR-0065。
        """
        observer = self._security_observer
        if observer is None:
            return
        tenant = str((headers or {}).get("x-tenant-id") or "").strip()
        try:
            observer(
                conversation_id=_UNKNOWN,
                decision=decision,
                resource="push-notification-callback",
                reason=reason,
                tenant_id=tenant or _UNKNOWN,
            )
        except Exception:  # noqa: BLE001
            _logger.warning("安全决策上报失败（忽略）", exc_info=True)

    async def receive(self, headers: dict, body: dict) -> dict:
        """接收一次回调。返回给路由层的结果映射。

        参数 headers：请求头，键不区分大小写由路由层归一。
        参数 body：已解析的请求体。
        返回：`{"status": "accepted"}` 或 `{"status": "duplicate"}`。
        抛出：`CallbackRejected`——鉴权未过或通知标识缺失。

        **返回重复不是错误**：重试同一通知本就该被幂等吸收，对投递方而言这是成功。
        若返回错误，投递方会继续重试，而每次都被判重复——重试永不收敛。

        托管模式（Feat-Func-037b §4.4.4）把本方法拆成 `precheck`（进程级：鉴权前置
        加通知标识校验）与 `accept`（按实例：判重、回灌与失败回滚）两步，中间夹实例
        选择；单实例路径仍走本方法，次序与对外形态逐字不变。
        """
        notification_id = await self.precheck(headers, body)
        return await self.accept(body, notification_id)

    async def precheck(self, headers: dict, body: dict) -> str:
        """进程级前置：鉴权前置加通知标识校验，返回通知标识。

        抛 `CallbackRejected`——鉴权未过（403）或通知标识缺失/头体不一致（400）。
        不含任何存储访问，故可在实例选择之前、跨实例共享鉴权件地执行。
        """
        # ── 一 · 鉴权前置，在触碰存储之前 ──
        if self._authorizer is None:
            _logger.error(
                "回调接收未配置鉴权扩展点，拒绝全部回调——默认放行会让该入口对外敞开且部署方无从察觉"
            )
            self._record_security("deny", "回调鉴权未配置", headers)
            raise CallbackRejected(403, "回调鉴权未配置")

        if not await self._authorizer.authorize(headers, body):
            # 只记拒绝事实，不记请求头与请求体——它们可能含凭据与业务内容
            _logger.warning("回调鉴权未通过，已拒绝")
            self._record_security("deny", "回调鉴权未通过", headers)
            raise CallbackRejected(403, "回调鉴权未通过")
        self._record_security("allow", "回调鉴权通过", headers)

        # ── 三 · 取通知标识 ──
        #
        # 两侧都去首尾空白后再判：网关那一跳常给请求头补一个前导空格，
        # 而那时对端两处写的本是同一个值。不 trim 会把等价的两个判成分歧。
        header_id = _trimmed(_header_value(headers, NOTIFICATION_ID_HEADER))
        body_id = _trimmed(_string_member(body, "notificationId"))

        notification_id = header_id or body_id
        if not notification_id:
            # 缺通知标识则无法判重，放行等于允许重复回灌
            raise CallbackRejected(400, "回调缺少通知标识，无法幂等判重")

        # **头体都带则必须一致**，不是静默择一（`CL-a1c72d0ab599` 的同一入口事实；
        # 上游 `A2aPushNotificationCallbackController.java` 的 `handleCallback` 逐字如此）。
        #
        # 两个标识不一致意味着对端的两处写值来自不同的源，而判重按这个标识做：
        # 取头，则体里那个标识对应的通知永远不会被判重；取体亦然。
        # **静默择一等于为对端的缺陷选一个受害者**，且对外表现完全正常。
        #
        # 这一判在判重之前：拒绝掉的报文不得在判重存储里留痕，
        # 否则该标识被这次非法请求先占住，后续合法通知会被当成重复吸收。
        if header_id and body_id and header_id != body_id:
            _logger.warning("回调的通知标识在请求头与请求体不一致，已拒绝")
            raise CallbackRejected(400, "回调的通知标识在请求头与请求体不一致")

        return notification_id

    async def accept(self, body: dict, notification_id: str) -> dict:
        """按实例受理：原子判重、关联回灌与失败回滚。

        参数 notification_id：由 `precheck` 校验过的通知标识。
        抛 `CallbackRejected`——同一标识异载荷（409）。
        """
        # ── 四 · 原子判重，三态（§5.3.1）──
        #
        # 写入的是**报文摘要**而非固定值：固定值只能认出「这个标识来过」，
        # 认不出「同一标识这次带了不同的报文」。后者是对端的实现缺陷或标识复用，
        # 静默按重复吸收会把一份真实结果丢掉。
        #
        # 两步：条件写入成功即首次；失败则读回既存摘要比对——
        # 相同为重复（幂等吸收），不同为冲突（回 409）。
        #
        # **二次读不构成读后写风险**：同一标识的摘要一经写入即不再变更，读到的必是终值；
        # 判重的原子性已由第一步的条件写入保证。
        digest = _body_digest(body)
        dedupe_key = self._dedupe_key(notification_id)
        claimed = await self._cache.setnx(dedupe_key, digest, ttl_s=self._ttl_s)
        if not claimed:
            existing = await self._cache.get(dedupe_key)
            if existing is not None and existing != digest:
                _logger.warning(
                    "同一通知标识携带了不同报文，判为冲突：notification_id=%s",
                    notification_id,
                )
                raise CallbackRejected(409, "同一通知标识的报文与首次不一致")
            _logger.info("回调重复，已幂等吸收：notification_id=%s", notification_id)
            return {"status": "duplicate"}

        # ── 五 · 关联本地绑定，再回灌 ──
        task_id = _extract_task_id(body)
        if not task_id:
            # 关联不到本地任务时不回灌——回灌一个不知道属于谁的结果，
            # 比不回灌更糟：它会以某种方式落到某个执行链路上
            _logger.warning("回调无法关联本地任务，已受理但不回灌")
            # 回灌没发生：占位同样释放（同下方理由），否则这条报文会占住通知标识。
            await self._release_claim(dedupe_key, digest)
            return {"status": "accepted", "backfilled": False}

        # **回灌没发生就释放幂等占位**，让重投还有机会（对齐上游）。
        #
        # 占位已经写下、回灌却没发生时，投递方按 `backfilled=false` 重投，
        # 而重投会被第一步的条件写入判成「重复」而幂等吸收——
        # **那一份真实结果再也进不来，且两侧都看不出异常**。
        #
        # 上游同法且是新增修法：其回调控制器在 `finally` 里判
        # `if (!isHandled) callbackStore.removeIfMatch(notificationId, payloadHash)`，
        # 配套存储接口新增 `removeIfMatch`（提交 `77b6867`
        # 「rollback failed callback idempotency claims」）。释放在下面的 `finally` 里做。
        backfilled = False
        try:
            backfilled = await self._backfill(task_id, body)
        finally:
            # **回灌抛异常也要释放**（上游 `handleValidatedCallback` 的 `finally`）：只在正常返回
            # 假时释放，回灌抛错后重投会被判成「重复」而报成功，真实结果再也进不来。
            if not backfilled:
                await self._release_claim(dedupe_key, digest)
        # **如实上报**：回灌没真发生时（例如未注入批次执行件）报 False，投递方据此可以重试。
        # 沿革见台账 NAR-0066。
        return {"status": "accepted", "backfilled": backfilled}

    async def _release_claim(self, dedupe_key: str, digest: bytes) -> None:
        """释放本次写下的幂等占位；**占位已被改写时不动它**。

        期间可能有另一条同标识的报文写了新占位，无条件删会把别人的删掉——
        那条报文随后被重投时会当成首次，于是回灌两次。
        上游把方法命名为 `removeIfMatch` 正是这个原因。

        **释放失败只记一行**：它是补偿动作，失败不该让这次回调的对外结果改变
        （结果已经是「受理但未回灌」）。代价是那个占位留到过期为止。
        """
        try:
            existing = await self._cache.get(dedupe_key)
            if existing != digest:
                _logger.info("幂等占位已被改写，不释放：key=%s", dedupe_key)
                return
            await self._cache.delete(dedupe_key)
        except Exception:  # noqa: BLE001  见方法文档：补偿失败不改变对外结果
            _logger.warning(
                "释放幂等占位失败，该标识将保留到过期：key=%s",
                dedupe_key,
                exc_info=True,
            )

    # 不按请求头判定回调来源：真实的服务间回调不带来源头，会被整批拒掉；而任意调用方
    # 自报一个主机头就能通过——请求头由调用方自由填写，伪造它没有成本。一个可自报的字段
    # 不构成约束。
    #
    # 来源信任由上一步的鉴权扩展点承担（**不注入即拒绝全部回调**），对齐上游：
    # 其回调接收入口把信任交给宿主的授权体系，不做任何请求头判定；
    # 权威 `CL-52b095a4b44e` 也只要求「具备授权校验位置」，未指定校验方式。
    #
    # 投递侧的受信清单与此无关——那管的是「我方往哪里发」，是出站方向。
    # 沿革见台账 NAR-0067。

    async def _backfill(self, task_id: str, body: dict) -> bool:
        """把回调结果交回执行链路。返回**是否真的完成了回灌**。

        **只经编排入口**：适配层不得越过编排直连领域层或端口实现（§3.3 类图约束）。
        编排入口未提供回灌方法时记录并放弃——不静默吞掉，也不擅自绕道。

        **返回值不是「调用有没有成功」，是「结果有没有真的回到执行链路」**。
        二者分叉时对外报告会撒谎：投递方收到「已回灌」即停止重试，
        而结果实际从未被处理。
        """
        # **按契约判定，不按属性探测**：探测成功只说明「有这个名字」。编排层为
        # 「记录收到但未处理」保留了同名方法，探测必然成功——于是对外恒报已回灌。
        if not satisfies(self._orchestrator, CallbackSink):
            _logger.error("编排入口不满足回调回灌契约，本次回调无法交回执行链路：task=%s", task_id)
            return False
        # **两个事实都要**：能力标志是装配期事实（这个部署接没接回灌通道），
        # 认领结果是运行期事实（这一次有没有匹配到批次）。只看前者时，
        # 「接上了但本次没匹配到」会被报成已回灌，投递方据此停止重试而结果并未落定。
        claimed = await self._orchestrator.accept_push_callback(task_id, body)
        return bool(self._orchestrator.can_backfill_callback) and bool(claimed)


def _body_digest(body: dict) -> bytes:
    """报文的稳定摘要，用作判重记录的值。

    **键序无关**：序列化时排序，否则同一份报文因字典序不同而摘要不同，
    正常重试会被误判为冲突。

    **取摘要而非原文**：回调报文可能很大，判重记录只需能区分「是不是同一份」。
    """
    payload = json.dumps(body, sort_keys=True, ensure_ascii=False, default=str)
    return hashlib.sha256(payload.encode("utf-8")).hexdigest().encode("ascii")


def _trimmed(value: str) -> str:
    """去首尾空白；全空白等于没带。对齐上游 `trimToEmpty`（`:195-200`）。"""
    return str(value or "").strip()


def _string_member(body: dict, name: str) -> str:
    """取载荷里的字符串成员；**非字符串等于没带**。

    对齐上游 `stringMember`（`:184-193`）：不是字符串就返回「不存在」，
    而不是把它转成字符串。转了会让 `notificationId: 123` 与请求头里的
    `"123"` 判成一致——两个不同类型的值在 wire 上本就不是同一个标识。
    """
    value = body.get(name)
    return value if isinstance(value, str) else ""


def _header_value(headers: dict, name: str) -> str:
    """按大小写不敏感取请求头。HTTP 头名不区分大小写，而字典键区分。"""
    lowered = name.lower()
    for key, value in headers.items():
        if key.lower() == lowered:
            return str(value or "")
    return ""


#: 安全决策里取不到的键落的值，与上游 `AuditSecurityDecisionAspect.UNKNOWN` 同字面量。
_UNKNOWN = "unknown"


def _extract_task_id(body: dict) -> str:
    """从回调载荷定位本地父任务标识。

    载荷形态对齐上游：`{"jsonrpc": "2.0", "result": {"task": {"id": ...}}}`。

    **任务对象在 `result.task` 里，不是 `result` 本身**——对标的接收控制器
    `A2aPushNotificationCallbackController.callbackTask` 正是这样取的：取 `result` 的 `task`
    成员，缺失即判请求非法。只读 `result.id` 与真实载荷差一层，回灌会因标识取不到而不发生。

    两种退化形态一并容纳（结果直给任务、顶层直给标识），但**它们不是契约**，
    只是不因载荷少一层包装就整条链路失效。沿革见台账 NAR-0068。
    """
    result = body.get("result")
    if isinstance(result, dict):
        task = result.get("task")
        if isinstance(task, dict):
            value = task.get("id") or task.get("taskId")
            if value:
                return str(value)
        value = result.get("id") or result.get("taskId")
        if value:
            return str(value)
    value = body.get("taskId") or body.get("id")
    return str(value) if value else ""
