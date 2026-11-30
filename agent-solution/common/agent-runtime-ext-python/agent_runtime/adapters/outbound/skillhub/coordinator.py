# coding: utf-8

"""取材编排 SkillHubCoordinator（Feat-Func-005b §4.1、§4.2、§4.3）。

## 它做什么

编排下载与校验、持有材料池、按实例记账、驱动后台重试、按分类分层失败。
**每一步都要碰网络或磁盘**，故按总体设计 §3.2「切口落在碰不碰外部世界这条线上」
归适配层，不进 application。

## 两个时相，不可合并

上位要求在部署或启动阶段发起访问、不在用户 query 请求中访问 Skill Hub；但**移交**
必须发生在拿得到框架实例的那一刻，而本实现的框架适配件按 agent 标识调用执行入口、
不在构造期持有实例。故取材（网络与磁盘）与移交（交给实例）分处两个时相：
取材在启动期一次做完，移交在每次执行前做一次幂等检查。上游走的是同一条切分
（其管理器的 `start()` 与 `register()` 两个入口）。

## 分层失败：两条相反的 MUST，两条不同的代码路径

`CL-b1ee2cb47072` 要求 required skill 的配置、认证、授权、查找或移交失败时 Agent 不得 ready；
`CL-2ba7abfeec87` 要求下载或完整性校验失败不得阻塞 ready。**不能合并成一个「失败就重试」
或一个「失败就崩」**——本模块里它们是 `_FATAL` 一支向上传播、其余一支转后台重试。

## 命名：为什么不叫 Manager

`SkillManager` 是框架自己的类名（skill 注册表的持有者）。本实现若也叫 Manager，
两个名字在同一段落里指两个东西。协调器一名与本仓远端批次协调器同族。
"""
from __future__ import annotations

import asyncio
import logging
import weakref
from pathlib import Path
from typing import Awaitable, Callable, Optional, Sequence

from agent_runtime.adapters.outbound.skillhub.package import STAGING_PREFIX
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    FATAL_CATEGORIES,
    NON_RETRYABLE_CATEGORIES,
    LocalSkillEntry,
    SkillHubConfig,
    SkillHubError,
    SkillHubErrorCategory,
    SkillHubProvider,
    SkillMaterialInstaller,
)

_logger = logging.getLogger(__name__)

#: 材料目录的层级深度：落盘根下第一层是资产标识、第二层是解压后的材料根。
#:
#: **按已知布局定长枚举，不做深度遍历**。上游的协调器要遍历本地目录四层去找含
#: `SKILL.md` 的目录，那是布尔返回值逼出来的第二事实源——遍历会把 skill 包内**嵌套的
#: 子 skill 目录**也认作独立材料（上游同级详设记录了一个真实样本命中该情形）。
#: 本实现由下载方直接返回它产出了哪些材料目录；这里的定长枚举只用于**重建**
#: （进程重启或 Hub 不可达时把上次部署留下的材料捞回来），枚举面与下载方的产出面一致。
_MATERIAL_DEPTH = 2


def _sanitized(path: Path) -> str:
    """日志用的路径投影：**只取末段**。

    完整路径会暴露部署目录布局（§9.1 的禁入表）。与上游的同名脱敏一致。
    """
    return path.name


class SkillHubCoordinator:
    """取材与移交的收敛点。

    参数 provider：Skill Hub 访问 SPI 实现（内建或部署方注入）。
    参数 installer：材料移交实现。
    参数 config：部署态连接配置。
    参数 token：已解密的明文凭据，以掩码类型承载；空值表示匿名访问。
    参数 sleep：等待实现，默认 `asyncio.sleep`。**做成参数是为了判据可注入**——
        按固定间隔重试的实现，用真实时间验证要么慢得不可接受，要么靠缩短间隔间接
        验证，而后者测的不是同一件事。
    """

    def __init__(
        self,
        *,
        provider: SkillHubProvider,
        installer: SkillMaterialInstaller,
        config: SkillHubConfig,
        token: SecretValue,
        sleep: Optional[Callable[[float], Awaitable[None]]] = None,
    ) -> None:
        self._provider = provider
        self._installer = installer
        self._config = config
        self._token = token
        self._sleep = sleep or asyncio.sleep
        self._local_root = Path(config.local_dir).resolve() if config.local_dir else None

        # ── 进程内运行态（§5.3）：归 runtime、不写外部存储、进程重启即全部丢失 ──
        #
        # 三样都可从本地材料目录重建（重建路径就是启动期取材），故重启不导致能力丢失，
        # 只导致一次重新校验。它们是**本地目录的缓存，不是第二份权威状态**。

        #: 材料池：已下载且校验通过的条目，按路径去重、保持入池顺序。
        #: 用字典而非集合是为了保留顺序——移交批次的内容顺序进日志，乱序会让两次
        #: 部署的日志对不上，排查时看不出是不是同一批。
        self._verified: dict[Path, LocalSkillEntry] = {}

        #: 按实例记账：键是框架实例身份，值是已向它移交过的路径集合。
        #:
        #: **弱键**：实例被回收时条目自动消失。用强引用会让本特性成为实例泄漏的源头。
        #: **键不是资产标识**：同一资产要对每个实例各移交一次——框架的技能注册表是
        #: 实例私有的，注册进实例甲对实例乙不可见。
        self._handed: "weakref.WeakKeyDictionary[object, set[Path]]" = (
            weakref.WeakKeyDictionary()
        )

        #: 按实例的移交锁。不同实例并行、同实例串行（§4.2.2）。
        #: 移交失败的记账：目标 → {路径: 已失败次数}。**与 `_handed` 分开**。
        #:
        #: 记进 `_handed` 等于「这条不用再管了」，而 `CL-001bf0e0d569` 要的是
        #: 「Agent 已降级 ready 时保持该 skill 不可用并**继续诊断和重试**」。
        #: 失败即记进 `_handed` 会让该实例永远不会再试一次。沿革见台账 NAR-0414。
        self._handover_failures: "weakref.WeakKeyDictionary[object, dict[Path, int]]" = (
            weakref.WeakKeyDictionary()
        )
        self._target_locks: "weakref.WeakKeyDictionary[object, asyncio.Lock]" = (
            weakref.WeakKeyDictionary()
        )

        self._started = False
        #: 取材锁：启动期取材与后台重试共用一把，否则两次下载会同时往同一目录写同名文件。
        self._fetch_lock = asyncio.Lock()
        #: 任务锁：**独立于取材锁**，为的是让关停不必等待正在进行的取材。
        self._task_lock = asyncio.Lock()
        self._retry_task: Optional[asyncio.Task] = None
        self._retry_attempts = 0
        #: 本轮取材里**校验没过**的条目数。每轮开头清零。
        #:
        #: 它存在的理由：`CL-2ba7abfeec87` 要的是「下载或完整性校验失败不得阻塞
        #: ready，但该 skill 不可用，runtime 在请求链路外重试」。一轮里只要有一条材料通过校验、
        #: 且下载报了完整就判「就位」时，**校验失败的那几条被丢掉之后没有任何人再去取一次**，
        #: 该 skill 永久缺失、没有第二次机会。规格四处写着「继续获取有效材料」。
        #: 沿革见台账 NAR-0415。
        self._verify_rejections = 0
        self._stopped = False

    # ── 只读视图 ────────────────────────────────────────────────────────

    @property
    def retry_active(self) -> bool:
        """当前是否有后台重试任务在跑。"""
        task = self._retry_task
        return task is not None and not task.done()

    # ── 生命周期 ────────────────────────────────────────────────────────

    async def start(self) -> None:
        """启动 Provider 并做第一次取材。**幂等**：第二次及以后直接返回。

        失败语义分两支：
        - `provider.start()` 失败与取材的致命分类 → 向上传播，阻断内层处理器启动，
          就绪探测始终不通过；
        - 取材的可降级分类、完整性标记为假、或池为空 → 吞掉异常、记诊断、按分类
          决定是否启动后台重试，继续调内层处理器。
        """
        if self._started:
            return
        self._started = True  # 不可逆标志，保证取材只发生一次

        await self._provider.start(self._config, self._token)
        # **在位标记先算出来再进日志调用**：日志纪律判据按语法树查日志调用的实参里
        # 有没有敏感字段名，而 `"已提供" if self._token else "未提供"` 里那个标识符
        # 就在实参里。判据是按名字判的、不看语义——这是刻意的：一个「只要不真的
        # 打出来就行」的考核面，靠的是每个作者自己判断，而那守不住。
        auth_state = "已提供" if self._token else "未提供"
        _logger.info(
            "Skill Hub 取材已启动：目标=%s 凭据=%s",
            _endpoint_digest(self._config.endpoint), auth_state,
        )

        ok, category = await self._fetch_cycle(fatal_propagates=True)
        if not ok:
            await self._maybe_start_retry(category)

    async def refetch(self) -> None:
        """再做一次取材（启动之后）。取材类失败照样只降级，不向上传播。

        存在的理由是**重试标志复位后要有再次触发的入口**：不提供它时，「一轮重试
        成功后标志复位」这条设计在运行期不可达，也就无从验证（§4.3.1 末段）。
        """
        ok, category = await self._fetch_cycle(fatal_propagates=False)
        if not ok:
            await self._maybe_start_retry(category)

    async def stop(self, remaining_wait_s: Optional[float] = None) -> None:  # noqa: ARG002
        """关停：撤销后台任务、**等它收束**，之后才释放 Provider 的连接资源。

        不等待会让重试任务在连接资源已释放后继续调用——这是实现约束，
        不是可接受的残余风险（§4.1.2 竞态窗口表）。
        """
        self._stopped = True
        async with self._task_lock:
            task = self._retry_task
            self._retry_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
        try:
            await self._provider.stop()
        except Exception:  # noqa: BLE001  关停失败不该让宿主的关停流程中断
            _logger.warning("Skill Hub 访问实现关停失败", exc_info=True)

    # ── 请求期移交 ──────────────────────────────────────────────────────

    async def hand_over(self, target: Optional[object]) -> None:
        """把材料池里该实例还没收过的部分移交给它。

        参数 target：框架实例；为空表示这个部署形态下没有移交对象，
            **记诊断并返回**，请求照常处理——那不是失败。

        **失败要继续重试，但只抛一次**。`CL-001bf0e0d569`：「注册材料移交失败……
        Agent 已降级 ready 时保持该 skill 不可用并**继续诊断和重试**」。
        移交失败很多时候是瞬态的（框架侧正在装配、注册表短暂占用），失败即记进「该实例已处理」
        会让那批材料对该实例**永久缺失**。

        两件事分开：
        - **只在该批第一次失败时向上抛**。后续请求记诊断、
          不抛——每次请求都重抛会把单条材料的问题放大成该实例的永久中断（§4.2.3）。
        - **失败不记进「已处理」**，下一次请求还会再试一次，直到成功或达上限。
          上限取重试配置的 `max_attempts`（与后台重试同一口径，0 表示不设限）；
          到上限才记账收口，并记一条「不会自动恢复」的终止诊断。沿革见台账 NAR-0416。
        """
        if target is None:
            _logger.warning("Skill Hub 移交跳过：本次执行拿不到可接收 skill 的实例")
            return
        if not self._verified:
            return  # 降级态下的常态，不是错误

        lock = self._target_locks.get(target)
        if lock is None:
            lock = asyncio.Lock()
            self._target_locks[target] = lock

        async with lock:
            # **进锁后重算待移交集合**：首个调用者移交完并记账后，其余进锁者见空即返回。
            # 先算后进锁会让 N 个并发请求各算出同一批、各调一次移交实现，
            # 而框架的技能注册表非并发安全。
            done = self._handed.get(target)
            pending = [
                entry
                for path, entry in self._verified.items()
                if done is None or path not in done
            ]
            if not pending:
                return

            error: Optional[BaseException] = None
            try:
                await self._installer.install(target, tuple(pending))
            except SkillHubError as exc:
                error = exc
            if error is None:
                self._mark_handed(target, pending)
                self._clear_handover_failures(target, pending)
                _logger.info(
                    "Skill Hub 材料移交完成：实例=%s 本批=%d 池内共=%d",
                    _identity_digest(target), len(pending), len(self._verified),
                )
                return

            counts = self._note_handover_failure(target, pending)
            limit = self._config.retry.max_attempts
            #: **只收口达到上限的那几条**：`pending` 正是「池内不在 `_handed` 的」，
            #: 按批内最大值整批写进 `_handed` 会让新材料第一次失败即出局。沿革见台账 NAR-0417。
            exhausted = [e for e in pending if limit and counts[e.local_path] >= limit]
            retrying = [e for e in pending if e not in exhausted]
            if exhausted:
                # 到上限：记账收口，不再重试。**要留一条终止诊断**——
                # 不留的话运维只看到「降级了」，会一直等一个永远不来的自动恢复。
                self._mark_handed(target, exhausted)
                _logger.warning(
                    "Skill Hub 移交连续失败达到上限，停止重试：实例=%s 收口=%d 上限=%d。"
                    "这几条 skill 保持不可用，恢复需运维介入",
                    _identity_digest(target), len(exhausted), limit,
                )
            if retrying:
                _logger.warning(
                    "Skill Hub 移交仍未成功，下一次请求继续重试：实例=%s 待重试=%d 已试=%s",
                    _identity_digest(target), len(retrying),
                    max(counts[e.local_path] for e in retrying),
                )
            # **每条路径的第一次失败各抛一次**：把问题摆到调用方眼前一次就够，
            # 每次请求都重抛会把单条材料的问题放大成该实例的永久中断。
            # 判「是不是第一次」要按路径看——按批内最大值看时，新材料的首次失败
            # 会被旧材料的计数盖住，一次都抛不出来。
            if any(counts[e.local_path] == 1 for e in pending):
                raise error

    def _note_handover_failure(
        self, target: object, entries: Sequence[LocalSkillEntry]
    ) -> "dict[Path, int]":
        """记一次移交失败，返回**本批每条路径各自的**失败次数。

        **按路径计数而不是按目标计数**：池子会随后台重试补进新材料，
        新材料不该继承旧材料的失败次数。

        **返回逐路径的计数而不是批内最大值**：调用方拿到一个数时，
        收口与抛错都成了按批的动作——旧材料一达上限，同批的新材料就被一起写进已收口集合，
        它第一次失败即永久出局。返回逐路径的计数，调用方才能只收口该收口的那几条。
        沿革见台账 NAR-0418。
        """
        failures = self._handover_failures.get(target)
        if failures is None:
            failures = {}
            self._handover_failures[target] = failures
        counts: "dict[Path, int]" = {}
        for entry in entries:
            failures[entry.local_path] = failures.get(entry.local_path, 0) + 1
            counts[entry.local_path] = failures[entry.local_path]
        return counts

    def _clear_handover_failures(
        self, target: object, entries: Sequence[LocalSkillEntry]
    ) -> None:
        """移交成功后清掉这些路径的失败计数。

        不清的话，一条「失败一次后终于成功」的材料会把那一次失败永久留在账上；
        它若因后续某次批量失败再被记一次，就会提前到达上限。
        计数要表达的是**连续失败**，成功即归零。
        """
        failures = self._handover_failures.get(target)
        if not failures:
            return
        for entry in entries:
            failures.pop(entry.local_path, None)

    def _mark_handed(self, target: object, entries: Sequence[LocalSkillEntry]) -> None:
        """记账：**成功、或失败次数达到重试上限**才记（§4.2.3 的重复到达表）。

        `_handed` 决定下一次哪些材料算 `pending`（池内不在其中的），所以记进来
        就等于「这条不再重试」；失败但没到上限的必须留在 `_handed` 之外继续重试。
        沿革见台账 NAR-0419。
        """
        done = self._handed.get(target)
        if done is None:
            done = set()
            self._handed[target] = done
        for entry in entries:
            done.add(entry.local_path)

    # ── 取材 ────────────────────────────────────────────────────────────

    async def _fetch_cycle(self, *, fatal_propagates: bool) -> tuple[bool, Optional[SkillHubErrorCategory]]:
        """一轮取材：扫本地已有材料 → 下载 → 逐条校验 → 入池。

        返回 `(是否就位, 失败分类)`。就位的判据是**下载完整、池非空、且本轮无校验拒绝**：
        - 有材料被校验拒绝 → 未就位（池里那些已通过的照常可用，被拒的那几条继续重试）；
        - 池非空但下载不完整 → 未就位（有材料可用，同时继续重试补齐）；
        - 下载完整但池为空 → 未就位。**空不等于成功**——若 Hub 侧本就没有可见 skill，
          重试会持续空转，该情形由重试上限收敛。
        """
        async with self._fetch_lock:
            self._verify_rejections = 0
            # **先扫本地**：这是重启后不必重新下载的路径，也是 Hub 不可达时仍能起服务
            # 的唯一路径（§4.1.1 边界条件末行）。放在下载之后就拿不到这个效果——
            # 下载抛出时后面的语句根本不执行。
            await self._absorb_existing()

            failure: Optional[SkillHubErrorCategory] = None
            report = None
            try:
                report = await self._provider.download(self._config, self._token)
            except SkillHubError as exc:
                if exc.category in FATAL_CATEGORIES and fatal_propagates:
                    _logger.warning(
                        "Skill Hub 取材以致命分类失败，Agent 不得就绪：分类=%s", exc.category.value
                    )
                    raise
                failure = exc.category
                _logger.warning("Skill Hub 取材失败，转降级：分类=%s", exc.category.value)
            except Exception as exc:  # noqa: BLE001  未分类异常兜底归入未知
                failure = SkillHubErrorCategory.UNKNOWN
                # **只记异常类型名，不记其消息**：第三方库的异常消息可能夹带请求头或
                # 预签名地址（§9.1 的禁入表末行）。
                failure_type = type(exc).__name__
                _logger.warning("Skill Hub 取材抛出未分类异常，转降级：类型=%s", failure_type)

            if report is not None:
                await self._absorb(report.entries)

            if failure is not None:
                return False, failure
            complete = report.complete if report is not None else False
            if not complete:
                _logger.warning("Skill Hub 本轮取材不完整，转降级重试")
            elif not self._verified:
                _logger.warning("Skill Hub 本轮取材未产出任何材料，转降级重试")
            elif self._verify_rejections:
                # **有材料没过校验就不算就位。**
                #
                # 规格要的是「失败不阻塞 ready，但该 skill 不可用，runtime 在请求链路外重试，
                # 成功校验并注册后从下一轮新请求开始可用」，三件事：不阻塞、不可用、**继续重试**。
                # 只看「下载完整 + 池非空」时，一轮里只要有一条通过，就位即为真、
                # 后台重试根本不起——**校验失败的那几条被丢掉之后没有任何人再去取一次**，
                # 该 skill 永久缺失。
                #
                # 就位为假**不阻塞 ready**——阻塞只发生在致命分类那一支
                # （`fatal_propagates` 向上抛）。这里只是让后台重试起得来。沿革见台账 NAR-0420。
                _logger.warning(
                    "Skill Hub 本轮有 %d 条材料未通过校验，转降级重试补齐",
                    self._verify_rejections,
                )
            return bool(complete and self._verified and not self._verify_rejections), None

    async def _absorb_existing(self) -> None:
        """把落盘根下已有的材料目录捞进候选，走同一套校验。

        **不直接信任磁盘内容**：手工放进目录的材料若绕过校验，就会以合格材料的身份
        被移交出去。代价是每次重启多读一次每个材料的头部，远低于重新下载（§13）。
        """
        root = self._local_root
        if root is None or not root.is_dir():
            return
        for candidate in sorted(root.glob("/".join(["*"] * _MATERIAL_DEPTH))):
            if not candidate.is_dir() or candidate in self._verified:
                continue
            if candidate.name.startswith(STAGING_PREFIX):
                # **暂存残留不是材料**。解压中途失败会在资产目录下留一个带该前缀的目录，
                # 其中可能已经写完了 SKILL.md——照单全收的话，这份半成品会通过结构校验
                # 并被移交出去，而 §5.4 的「解压到临时目录再原子改名」正是为了防这件事。
                # 少了这一句，那道原子性保护在**重启后的扫描**这条路径上等于不存在。
                continue
            await self._admit(LocalSkillEntry(skill_id=candidate.parent.name, local_path=candidate))

    async def _absorb(self, entries: Sequence[LocalSkillEntry]) -> None:
        for entry in entries:
            await self._admit(entry)

    async def _admit(self, entry: LocalSkillEntry) -> None:
        """校验一个条目并决定它入不入池。**未通过校验的一律不入池**。

        入池前三道，缺一不可：
        1. 资产标识非空——空标识的条目定位不到是哪个 skill，诊断无从写起；
        2. 路径位于落盘根之下——Provider 是不可信输入的下游，响应字段被用来拼路径时
           含跨目录片段会写到根之外（§10.4）；
        3. `verify()` 通过——`CL-be7b2e1f7848` 的 MUST，算法可选而「失败即不移交」不可协商。
        """
        if not entry.skill_id.strip():
            _logger.warning("Skill Hub 条目缺资产标识，已丢弃：材料=%s", _sanitized(entry.local_path))
            return
        path = entry.local_path
        if path in self._verified:
            return  # 池按路径去重，重复入池是无操作
        if not self._within_root(path):
            _logger.warning(
                "Skill Hub 条目落点越出落盘根，已拒收：资产=%s 材料=%s",
                entry.skill_id, _sanitized(path),
            )
            return
        try:
            passed = await self._provider.verify(path)
        except SkillHubError as exc:
            _logger.warning(
                "Skill Hub 材料校验失败：资产=%s 材料=%s 分类=%s",
                entry.skill_id, _sanitized(path), exc.category.value,
            )
            self._verify_rejections += 1
            return
        except Exception:  # noqa: BLE001  校验实现的任何异常都只影响这一条
            _logger.warning(
                "Skill Hub 材料校验抛出未分类异常：资产=%s 材料=%s",
                entry.skill_id, _sanitized(path), exc_info=True,
            )
            self._verify_rejections += 1
            return
        if not passed:
            _logger.warning(
                "Skill Hub 材料未通过校验，不入池：资产=%s 材料=%s", entry.skill_id, _sanitized(path)
            )
            self._verify_rejections += 1
            return
        self._verified[path] = entry
        _logger.info("Skill Hub 材料已入池：资产=%s 材料=%s", entry.skill_id, _sanitized(path))

    def _within_root(self, path: Path) -> bool:
        root = self._local_root
        if root is None:
            return False
        try:
            resolved = path.resolve()
        except OSError:
            return False
        return resolved == root or root in resolved.parents

    # ── 后台重试 ────────────────────────────────────────────────────────

    async def _maybe_start_retry(self, category: Optional[SkillHubErrorCategory]) -> None:
        """按分类决定要不要建后台重试任务。**已有任务时复用，不叠加第二个**。

        不重试的两类：致命分类（重试不会让凭据变有效）、永不自愈的分类
        （同样的请求重发多少次都得到同样的结果）。二者都记一条终止诊断，
        说明该失败不会自动恢复——不记的话，运维只看到「降级了」，
        会一直等一个永远不来的自动恢复。
        """
        if self._stopped:
            return
        if category is not None and (
            category in FATAL_CATEGORIES or category in NON_RETRYABLE_CATEGORIES
        ):
            _logger.warning(
                "Skill Hub 该分类不进重试循环，材料不会自动恢复：分类=%s", category.value
            )
            return
        async with self._task_lock:
            if self._retry_task is not None and not self._retry_task.done():
                return
            self._retry_attempts = 0
            self._retry_task = asyncio.get_running_loop().create_task(self._retry_loop())
        _logger.info(
            "Skill Hub 后台重试已启动：首次延迟=%.1fs 间隔=%.1fs 上限=%d",
            self._config.retry.initial_delay_s,
            self._config.retry.period_s,
            self._config.retry.max_attempts,
        )

    async def _retry_loop(self) -> None:
        """请求链路外的重试。**绝不触碰框架侧的技能注册表**——它非并发安全，
        移交只在请求路径上发生（§4.3.2，与上游的同一条约束）。
        """
        retry = self._config.retry
        await self._sleep(retry.initial_delay_s)
        while True:
            self._retry_attempts += 1
            attempt = self._retry_attempts
            ok, category = await self._retry_once(attempt)
            if ok:
                _logger.info("Skill Hub 后台重试成功，材料已就位：轮次=%d", attempt)
                # **成功后回到「无任务」而不是终态**：让「有没有在跑的重试」
                # 这个读数与事实一致，`retry_active` 据它作答。
                #
                # 这一句不是「不写就会永久禁用重试」的那道防线：新的重试任务能否再次启动，
                # 由上面那道守卫判 `done()` 兜住
                # （`if self._retry_task is not None and not self._retry_task.done()`），
                # 已完成的句柄拦不住新任务。两者是**纵深**而非单点。沿革见台账 NAR-0421。
                async with self._task_lock:
                    self._retry_task = None
                return
            if category is not None and (
                category in FATAL_CATEGORIES or category in NON_RETRYABLE_CATEGORIES
            ):
                _logger.warning(
                    "Skill Hub 重试遇到不会自愈的分类，停止重试：分类=%s", category.value
                )
                async with self._task_lock:
                    self._retry_task = None
                return
            if retry.max_attempts and attempt >= retry.max_attempts:
                _logger.warning(
                    "Skill Hub 后台重试达到上限，停止重试：上限=%d。"
                    "材料池保持当前内容，恢复需运维介入",
                    retry.max_attempts,
                )
                async with self._task_lock:
                    self._retry_task = None
                return
            await self._sleep(retry.period_s)

    async def _retry_once(self, attempt: int) -> tuple[bool, Optional[SkillHubErrorCategory]]:
        """一轮重试。**吞掉一切异常**——后台任务里的未捕获异常只会在任务被回收时
        才被报出来，那时现场已经没了。
        """
        try:
            return await self._fetch_cycle(fatal_propagates=False)
        except Exception:  # noqa: BLE001  见文档字符串
            _logger.warning("Skill Hub 后台重试轮次异常：轮次=%d", attempt, exc_info=True)
            return False, SkillHubErrorCategory.UNKNOWN


def _endpoint_digest(endpoint: str) -> str:
    """endpoint 的日志投影：**只到主机部分**，路径与查询串一律截断（§9.1）。"""
    if not endpoint:
        return ""
    scheme = endpoint.find("://")
    start = endpoint.find("/", scheme + 3) if scheme >= 0 else endpoint.find("/")
    return endpoint[:start] if start > 0 else endpoint


def _identity_digest(target: object) -> str:
    """实例身份的十六进制短摘要，用于区分多实例场景下是哪个实例（§9.1 字段表）。"""
    return format(id(target), "x")[-8:]


__all__ = ["SkillHubCoordinator"]
