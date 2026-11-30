# coding: utf-8
# 判据按上游 ext-java 的同包语义组织：测试与被测件在 Java 侧同包，
# 读内部状态不构成受保护访问；fixture 参数同名是 pytest 的注入约定。
# pylint: disable=protected-access


"""取材编排与移交记账的判据（Feat-Func-005b §4.1、§4.2、§4.3）。

覆盖详设 §12.2 的 T-01／T-02／T-03／T-05／T-06／T-11～T-15／T-26，以及 §12.1 的
V8（致命分类阻断就绪）、V9（取材类降级）、V15 的协调器一侧（路径逃逸拒收）、
V16（移交幂等）、V17（多实例各得其材）、V18（重试可重启与有上限）、V19（不可重试分类）。

**期望值来源是独立事实源**：分类到处置的映射取自详设 §4.3.1 的分类表（该表逐条挂
上位条款与兄弟模块实测契约）；分层失败的两条相反规则取自上位 `FEAT-005:40` 与
`FEAT-005:41`；按实例记账的三条理由取自 §4.2.3 与上游协调器
（`openJiuwen/agent-solution/common/agent-runtime-ext-java/agent-service-adapters/
agent-service-adapters-agentcore-ext/src/main/java/com/openjiuwen/service/adapters/
agentcore/ext/middleware/skillhub/SkillHubManager.java` 的 `processedForAgent` 注释）。

**这组判据必须能红**：把致命分类判定改成恒假、把「记账在抛出之前」调换顺序、
或把重试成功后的标志复位删掉，对应判据立刻失败。
"""
from __future__ import annotations

import asyncio
import dataclasses
from pathlib import Path
from typing import Optional, Sequence

import pytest

from agent_runtime.adapters.outbound.skillhub.coordinator import SkillHubCoordinator
from agent_runtime.adapters.outbound.skillhub.package import STAGING_PREFIX
from agent_runtime.ports.secret import SecretValue
from agent_runtime.ports.skill_hub import (
    LocalSkillEntry,
    SkillDownloadReport,
    SkillHubConfig,
    SkillHubError,
    SkillHubErrorCategory,
    SkillHubRetryConfig,
)

# ── 替身 ────────────────────────────────────────────────────────────────


class FakeProvider:
    """满足 `SkillHubProvider` 全部方法面的替身。

    **默认实现留痕**：每个方法都把自己记进 `calls`，判据可断言「不该被调的没被调」
    （例如 T-01 里池已就位时后台重试不该再调 download）。
    """

    def __init__(
        self,
        *,
        reports: Optional[Sequence[object]] = None,
        verify_result: Optional[dict] = None,
    ) -> None:
        #: 逐次 download 的产出。每调一次弹一个；用尽后复用最后一个。
        #: 元素是 `SkillDownloadReport` 或要抛出的异常。
        self._reports = list(reports or [])
        self._verify_result = dict(verify_result or {})
        self.calls: list[str] = []
        self.download_count = 0
        #: 置一个事件即让 download 卡在它上面，用于制造「取材在飞」的关停窗口。
        self.block_download: Optional[asyncio.Event] = None

    async def start(self, config: SkillHubConfig, token: SecretValue) -> None:
        self.calls.append("start")

    async def download(
        self, config: SkillHubConfig, token: SecretValue
    ) -> SkillDownloadReport:
        self.calls.append("download")
        self.download_count += 1
        if self.block_download is not None:
            # 让判据能把关停信号打在「一轮取材正在飞」的窗口里。收尾块记痕，
            # 使「先等取材收束、后释放连接资源」这个顺序可被断言，而不是只能看结果。
            try:
                await self.block_download.wait()
            except asyncio.CancelledError:
                self.calls.append("download-unwound")
                raise
        if not self._reports:
            return SkillDownloadReport(entries=(), complete=True)
        item = self._reports.pop(0) if len(self._reports) > 1 else self._reports[0]
        if isinstance(item, BaseException):
            raise item
        assert isinstance(item, SkillDownloadReport)
        return item

    async def verify(self, skill_path: Path) -> bool:
        self.calls.append("verify")
        outcome = self._verify_result.get(skill_path.name, True)
        if isinstance(outcome, BaseException):
            raise outcome
        return bool(outcome)

    async def stop(self) -> None:
        self.calls.append("stop")


class FakeInstaller:
    """满足 `SkillMaterialInstaller` 方法面的替身，逐次记录移交了什么。"""

    def __init__(self, *, fail_times: int = 0) -> None:
        self._fail_times = fail_times
        #: 每次移交的 (目标, 路径元组)，判据据此断言移交次数与批次内容。
        self.calls: list[tuple[object, tuple[Path, ...]]] = []

    async def install(self, agent: object, entries: Sequence[LocalSkillEntry]) -> None:
        self.calls.append((agent, tuple(e.local_path for e in entries)))
        if self._fail_times > 0:
            self._fail_times -= 1
            raise SkillHubError(SkillHubErrorCategory.INSTALL_FAILED, "计数未增长")


class Target:
    """框架实例替身。**必须是可弱引用的普通对象**——按实例记账用弱键持有。"""


# ── 夹具 ────────────────────────────────────────────────────────────────


def _config(tmp_path: Path, **retry_kwargs) -> SkillHubConfig:
    return SkillHubConfig(
        enabled=True,
        endpoint="https://hub.invalid",
        local_dir=str(tmp_path),
        retry=SkillHubRetryConfig(**retry_kwargs) if retry_kwargs else SkillHubRetryConfig(),
    )


def _plan(root: Path, name: str) -> LocalSkillEntry:
    """按落盘布局算出一个材料条目，**但不建目录**。

    分成「算路径」与「建目录」两步，是因为协调器每轮取材都会先扫落盘根下已有的
    材料目录（重启复用路径）。夹具若在启动前就把目录建好，那条材料会经**扫描**
    进池，于是「重试成功后材料才入池」这类判据测到的其实是扫描，不是重试。
    """
    return LocalSkillEntry(skill_id=name, local_path=root / name / f"{name}-v1")


def _realize(entry: LocalSkillEntry) -> LocalSkillEntry:
    """把条目对应的材料目录真的落到盘上（含带前置元数据的 SKILL.md）。"""
    entry.local_path.mkdir(parents=True, exist_ok=True)
    (entry.local_path / "SKILL.md").write_text("---\ndescription: x\n---\n", encoding="utf-8")
    return entry


def _material(root: Path, name: str) -> LocalSkillEntry:
    """算路径并立即落盘——给「材料本来就在」的那批判据用。"""
    return _realize(_plan(root, name))


def _build(config: SkillHubConfig, provider, installer, *, sleep=None) -> SkillHubCoordinator:
    return SkillHubCoordinator(
        provider=provider,
        installer=installer,
        config=config,
        token=SecretValue(""),
        sleep=sleep,
    )


async def _pool(coord: SkillHubCoordinator, installer: FakeInstaller) -> tuple[Path, ...]:
    """材料池的内容，**经移交这条公开路径读**：向一个从未收过材料的新实例移交一次，看它收到什么。

    新实例的待移交集合就是整个池、按入池顺序；池为空时移交是无操作，移交实现一次都不被调。
    每次观察都用新实例——记账按实例，复用同一个会被「已移交」挡掉，读到的就不是整个池了。
    """
    before = len(installer.calls)
    await coord.hand_over(Target())
    received = installer.calls[before:]
    assert len(received) <= 1, f"一次移交不该调移交实现两次：{received}"
    return received[0][1] if received else ()


# ── T-01 取材成功 ────────────────────────────────────────────────────────


async def test_t01_fetch_succeeds_pool_filled_and_no_retry(tmp_path):
    """两个条目全部下载并校验通过：池两条，且不创建后台重试任务。"""
    a, b = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a, b), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer)

    await coord.start()

    assert await _pool(coord, installer) == (a.local_path, b.local_path)
    assert coord.retry_active is False
    await coord.stop()


async def test_start_is_idempotent(tmp_path):
    """`start()` 重复调用只有第一次生效（§4.1.3）：不重复建连接、不重复下载。"""
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    coord = _build(_config(tmp_path), provider, FakeInstaller())

    await coord.start()
    await coord.start()
    await coord.start()

    assert provider.calls.count("start") == 1
    assert provider.download_count == 1
    await coord.stop()


# ── 校验失败要继续重试 ─────────────────────────────────────────────────


async def test_a_material_that_fails_verification_keeps_the_retry_running(tmp_path):
    """一条校验通过、一条没过：Agent 照常降级就绪，**但后台重试必须在跑**。

    `CL-2ba7abfeec87` 要的是三件事——「下载或完整性校验失败**不得阻塞 ready**，
    但**该 skill 不可用**，runtime 在**请求链路外重试**，成功校验并注册后从下一轮
    新请求开始可用」。此前实现只做到前两件：一轮里只要有一条通过、且下载报了完整，
    就位即为真，**校验失败的那几条被丢掉之后没有任何人再去取一次**——
    该 skill 永久缺失、没有第二次机会。

    怎样才会失败：把就位判据改回「下载完整且池非空」即红。
    """
    good, bad = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(
        reports=[SkillDownloadReport(entries=(good, bad), complete=True)],
        verify_result={bad.local_path.name: False},
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (good.local_path,), "过了校验的那条应当入池"
    assert coord.retry_active is True, (
        "有材料没过校验，后台重试必须在跑——否则该 skill 永久缺失")
    await coord.stop()


async def test_a_verification_that_raises_also_keeps_the_retry_running(tmp_path):
    """校验实现抛异常与返回假同处置：都要继续重试。

    两条路在代码里是分开的两支，只判其中一支时另一支的回归看不见。
    """
    good, bad = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(
        reports=[SkillDownloadReport(entries=(good, bad), complete=True)],
        verify_result={bad.local_path.name: RuntimeError("校验件自己炸了")},
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (good.local_path,)
    assert coord.retry_active is True
    await coord.stop()


# ── T-02／T-03／T-14 分层失败 ───────────────────────────────────────────


async def test_t02_incomplete_download_degrades_and_starts_retry(tmp_path):
    """`complete` 为假：启动不抛出，且后台重试任务已创建（V9，`FEAT-005:41`）。

    `FEAT-005:124`（Hub 暂时不可达或下载中断）要求的三件事在这一条里同时判：不注册
    未取到的那部分、Agent 仍可降级就绪（启动不抛出）、重试落在请求链路外（后台任务）。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=False)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (a.local_path,)
    assert coord.retry_active is True
    await coord.stop()


@pytest.mark.parametrize(
    "category",
    [
        SkillHubErrorCategory.AUTH_FAILED,
        SkillHubErrorCategory.ACCESS_DENIED,
        SkillHubErrorCategory.NOT_FOUND,
    ],
)
async def test_t03_fatal_category_blocks_start(tmp_path, category):
    """三个致命分类向上传播、阻断启动，且不创建重试任务（V8，`FEAT-005:40`）。

    参数化的三个分类正是上位分开写的两条场景：`FEAT-005:125`（凭据缺失、无效、过期
    或 401/403）对应认证失败与拒绝访问，`FEAT-005:126`（skill 不存在或无权访问）对应
    不存在。两条都要求 required 场景快速失败且不得注册——判据据此比对「启动抛出、
    且一个重试任务都没建」，后半锁的是「不得以重试的形态把失败拖成降级」。
    """
    provider = FakeProvider(reports=[SkillHubError(category, "已脱敏")])
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=_never)

    with pytest.raises(SkillHubError) as caught:
        await coord.start()

    assert caught.value.category is category
    assert coord.retry_active is False


@pytest.mark.parametrize(
    "category",
    [
        SkillHubErrorCategory.CONNECT_FAILED,
        SkillHubErrorCategory.DOWNLOAD_FAILED,
        SkillHubErrorCategory.CHECKSUM_MISMATCH,
    ],
)
async def test_degradable_category_does_not_block_start(tmp_path, category):
    """三个取材类分类被吞下、不阻断启动，并转为后台重试（V9）。

    **这也是 `FEAT-005:108` 在 runtime 侧唯一可判的落点**。那条要求自定义 SPI 实现
    遵守与默认实现同样的下载降级语义——runtime 强制不了第三方代码，它能做的是把该
    语义施加在**边界**上：判据注入的是一个外部 Provider 实现（非内建实现），协调器
    对它的失败分类照走同一套降级与重试路径。语义落在协调器而非各实现内部，替换实现
    就无从绕过它。
    """
    provider = FakeProvider(reports=[SkillHubError(category, "已脱敏")])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == ()
    assert coord.retry_active is True
    await coord.stop()


async def test_t14_non_retryable_category_degrades_without_retry(tmp_path):
    """不支持分类：降级但**不创建重试任务**（V19，§4.3.1「是否重试」一栏）。

    该分类对应「请求本身被服务端判为非法」，同样的请求重发多少次都得到同样的结果；
    且默认 Hub 每次取制品元信息都会累加安装计数，无效重试会污染兄弟模块的运营统计。
    """
    provider = FakeProvider(reports=[SkillHubError(SkillHubErrorCategory.UNSUPPORTED, "参数非法")])
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=_never)

    await coord.start()

    assert coord.retry_active is False
    await coord.stop()


async def test_unclassified_exception_degrades_and_retries(tmp_path):
    """未分类异常兜底归入未知分类：不阻断启动，进重试（§8 末行）。"""
    provider = FakeProvider(reports=[ValueError("第三方库的原始异常")])
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=_never)

    await coord.start()

    assert coord.retry_active is True
    await coord.stop()


# ── T-05／T-06 校验 ─────────────────────────────────────────────────────


async def test_t05_verify_false_keeps_entry_out_of_pool(tmp_path):
    """`verify` 返回假的条目不入池，其余条目照常入池。

    `FEAT-005:127`（下载不完整、包损坏或完整性校验失败）要求该 skill 不得移交或注册，
    而 Agent 仍可降级就绪。材料池是移交的唯一取材面：不入池即不可能被移交，
    这比「移交时再判一次」少一条可绕过的路径。**其余条目照常入池**是同一条的后半——
    一条坏材料不得把整批拖下水。
    """
    a, b = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(
        reports=[SkillDownloadReport(entries=(a, b), complete=True)],
        verify_result={"alpha-v1": False},
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (b.local_path,)
    await coord.stop()


async def test_t06_verify_raising_keeps_entry_out_of_pool(tmp_path):
    """`verify` 抛校验失败分类：该条不入池、其余照常，且**不抛到调用方**。

    `FEAT-005:115`：校验失败时拒绝移交和注册，并**按降级首次生效规则**继续获取有效
    材料。两半在这一条里分别对应「不入池」与「不抛到调用方」——抛出去就成了阻断就绪，
    那是致命类失败的路径，与本条要求的降级相反。
    """
    a, b = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(
        reports=[SkillDownloadReport(entries=(a, b), complete=True)],
        verify_result={
            "alpha-v1": SkillHubError(SkillHubErrorCategory.CHECKSUM_MISMATCH, "缺前置元数据")
        },
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()  # 不得抛出

    assert await _pool(coord, installer) == (b.local_path,)
    await coord.stop()


# ── V15 协调器一侧：越出落盘根的条目拒收 ────────────────────────────────


async def test_v15_entry_outside_local_dir_is_rejected(tmp_path):
    """条目路径越出落盘根即拒收，不进材料池（§2.3.2 字段级约束、§10.4）。

    Provider 是不可信输入的下游——响应里的资产标识与制品名被用来拼本地路径，
    含跨目录片段时会写到落盘根之外。协调器这一道是入池前的最后一关。
    """
    outside = tmp_path.parent / "outside-root"
    outside.mkdir(parents=True, exist_ok=True)
    good = _material(tmp_path, "alpha")
    bad = LocalSkillEntry(skill_id="evil", local_path=outside)
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(good, bad), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (good.local_path,)
    await coord.stop()


async def test_empty_skill_id_entry_is_rejected(tmp_path):
    """空资产标识的条目不进材料池（§2.3.2 字段级约束表首行）。

    材料放在落盘根**正下方**（而非布局的第二层），使它不落在重启复用的扫描面内——
    否则该条会经扫描以目录名为标识入池，判据测到的就不是「拒收空标识」。
    """
    d = tmp_path / "nameless-v1"
    d.mkdir(parents=True)
    provider = FakeProvider(
        reports=[
            SkillDownloadReport(
                entries=(LocalSkillEntry(skill_id="", local_path=d),), complete=True
            )
        ]
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == ()
    await coord.stop()


# ── T-26 复用已有材料 ───────────────────────────────────────────────────


async def test_t26_reuses_existing_material_when_hub_unreachable(tmp_path):
    """本地目录已有合格材料而 Hub 不可达：池非空、服务可用、有降级与重试任务。

    这是重启后不必重新下载的路径，也是 Hub 不可达时仍能起服务的唯一路径
    （§4.1.1 边界条件末行）。
    """
    leftover = _material(tmp_path, "leftover")
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "endpoint 不可达")]
    )
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == (leftover.local_path,)
    assert coord.retry_active is True
    await coord.stop()


# ── T-11～T-13、T-15 后台重试 ───────────────────────────────────────────


async def test_staging_residue_is_never_absorbed_as_material(tmp_path):
    """解压残留的暂存目录**不进材料池**，哪怕它看起来已经像一份完整材料。

    这是 §5.4「解压到临时目录再原子改名」与 §4.1.1「重启后扫描已有材料」两条设计
    相交处的坑：解压中途失败会在资产目录下留一个带暂存前缀的目录，其中可能已经写完
    了 SKILL.md。扫描若照单全收，这份**半成品**会通过结构校验并被移交出去——
    而原子改名本来就是为了防这件事。故扫描必须按同一个前缀跳过它。
    """
    residue = tmp_path / "alpha" / f"{STAGING_PREFIX}deadbeef"
    residue.mkdir(parents=True)
    (residue / "SKILL.md").write_text("---\ndescription: 半成品\n---\n", encoding="utf-8")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)

    await coord.start()

    assert await _pool(coord, installer) == ()
    await coord.stop()


async def test_t11_background_retry_success_fills_pool_and_stops(tmp_path):
    """首次失败、第二次成功：重试后池非空，重试任务已停止（V18 前半）。"""
    a = _plan(tmp_path, "alpha")  # 启动时盘上还没有它——否则测到的是重启复用而非重试
    provider = FakeProvider(
        reports=[
            SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达"),
            SkillDownloadReport(entries=(a,), complete=True),
        ]
    )
    ticks = _Ticks()
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=ticks)

    await coord.start()
    assert await _pool(coord, installer) == ()
    assert coord.retry_active is True

    _realize(a)  # Hub 恢复，这一轮真的把材料落到了盘上
    await ticks.advance()  # 首次延迟走完 → 跑一轮重试

    assert await _pool(coord, installer) == (a.local_path,)
    assert coord.retry_active is False
    await coord.stop()


async def test_t12_retry_flag_resets_so_a_later_failure_can_retry_again(tmp_path):
    """一轮重试成功后标志复位，后续再失败能再次启动重试（V18 后半）。

    不复位的话，第一次重试成功会**永久禁用**后台重试——上游在其协调器的重试成功
    分支里显式复位了同一个标志，并在注释里写明这条后果。
    """
    a = _plan(tmp_path, "alpha")
    provider = FakeProvider(
        reports=[
            SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达"),
            SkillDownloadReport(entries=(a,), complete=True),
        ]
    )
    ticks = _Ticks()
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=ticks)

    await coord.start()
    _realize(a)
    await ticks.advance()
    assert coord.retry_active is False

    # 再制造一次取材失败：新的重试任务应被创建
    provider._reports = [SkillHubError(SkillHubErrorCategory.DOWNLOAD_FAILED, "落盘失败")]
    await coord.refetch()

    assert coord.retry_active is True
    await coord.stop()


async def test_t13_retry_stops_at_max_attempts(tmp_path):
    """恒失败时到达上限即停止重试（V18 后半；上游无上限、永久重试）。"""
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达")]
    )
    ticks = _Ticks()
    coord = _build(_config(tmp_path, max_attempts=3), provider, FakeInstaller(), sleep=ticks)

    await coord.start()
    baseline = provider.download_count
    for _ in range(6):
        await ticks.advance()

    assert provider.download_count - baseline == 3
    assert coord.retry_active is False
    await coord.stop()


async def test_max_attempts_zero_means_unbounded(tmp_path):
    """上限配 0 表示不设上限，即回到上游行为（§6.2 该行末句）。"""
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达")]
    )
    ticks = _Ticks()
    coord = _build(_config(tmp_path, max_attempts=0), provider, FakeInstaller(), sleep=ticks)

    await coord.start()
    baseline = provider.download_count
    for _ in range(5):
        await ticks.advance()

    assert provider.download_count - baseline == 5
    assert coord.retry_active is True
    await coord.stop()


async def test_t15_stop_cancels_retry_before_stopping_provider(tmp_path):
    """关停：先撤销后台任务并等它收束，**之后**才调 Provider 停止（§4.1.2 竞态窗口）。

    不等待会让重试任务在连接资源已释放后继续调用——这是实现约束，不是可接受的残余风险。
    """
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达")]
    )
    ticks = _Ticks()
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=ticks)

    await coord.start()
    assert coord.retry_active is True

    await coord.stop()

    assert coord.retry_active is False
    assert provider.calls[-1] == "stop"
    # 停止之后再放行一次调度：重试任务已收束，不得再有 download
    after = provider.download_count
    await ticks.advance()
    assert provider.download_count == after


async def test_t15_stop_waits_for_an_in_flight_fetch_before_releasing_resources(tmp_path):
    """关停信号落在「一轮重试正在下载中」的窗口里时，**先等它收束、再释放连接资源**。

    只断言「停止之后没有新的 download」验不出这条：任务被撤销后本就不会再发起新的
    下载，无论关停有没有等它收束。真正要区分的是**顺序**——不等待时，连接资源在
    在途下载还没退栈时就被释放了，那一轮重试会在已释放的资源上继续调用。
    故此处让下载卡在飞行中，用它的收尾痕迹与 stop 的先后关系来判。
    """
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达")]
    )
    ticks = _Ticks()
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=ticks)

    await coord.start()          # 首轮失败 → 后台重试任务已建，停在首次延迟上
    assert coord.retry_active is True

    provider.block_download = asyncio.Event()  # 下一轮下载将卡在飞行中
    await ticks.advance()                      # 放行首次延迟 → 重试轮进入下载并卡住
    assert "download-unwound" not in provider.calls

    await coord.stop()

    assert "download-unwound" in provider.calls, "关停没等在途取材收束就返回了"
    assert provider.calls.index("download-unwound") < provider.calls.index("stop")


async def test_stop_is_idempotent(tmp_path):
    """`stop()` 幂等：重复调用不重复撤销、不抛出（§4.1.2 方法表）。"""
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(), complete=True)])
    coord = _build(_config(tmp_path), provider, FakeInstaller(), sleep=_never)

    await coord.start()
    await coord.stop()
    await coord.stop()

    assert provider.calls.count("stop") == 2  # 幂等指不抛出、不重复撤销任务


# ── 移交：V16／V17、T-08、T-10 ──────────────────────────────────────────


async def test_t10_empty_pool_hands_over_nothing(tmp_path):
    """材料池为空时移交是无操作，请求照常处理——这是降级态下的常态，不是错误。"""
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)
    await coord.start()

    await coord.hand_over(Target())

    assert installer.calls == []
    await coord.stop()


async def test_v16_same_target_receives_material_once(tmp_path):
    """同实例同路径只移交一次；三次请求只触发一次移交（T-07）。"""
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer)
    await coord.start()
    target = Target()

    for _ in range(3):
        await coord.hand_over(target)

    assert len(installer.calls) == 1
    assert installer.calls[0][1] == (a.local_path,)
    await coord.stop()


async def test_t08_failed_handover_raises_once_and_keeps_retrying(tmp_path):
    """移交失败：**只抛一次，但下一次请求还要再试**。

    **这条判据 2026-09-10 改过方向**。原来它断言「移交实现只被调过一次」，
    也就是把「失败即永久放弃」锁成了期望——而权威第 128 行要的是
    「Agent 已降级 ready 时保持该 skill 不可用并**继续诊断和重试**」。
    特性审计把这一条记为假绿：能力零落地，判据还在替它背书。

    原来那条顾虑仍然成立、也仍然被守着：每次请求都重抛会把单条材料的失败
    放大成该实例的永久性服务中断（§4.2.3）。守它的是「只在第一次失败时抛」，
    **不是「放弃重试」**——两件事此前被混成了一件。

    怎样才会失败：把失败也记进「已处理」即红（第二次不会再调移交实现）。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller(fail_times=1)
    coord = _build(_config(tmp_path), provider, installer)
    await coord.start()
    target = Target()

    with pytest.raises(SkillHubError) as caught:
        await coord.hand_over(target)
    assert caught.value.category is SkillHubErrorCategory.INSTALL_FAILED

    await coord.hand_over(target)  # 第二次请求不抛，且真的再试了一次

    assert len(installer.calls) == 2, "第二次请求必须再试一次移交"
    await coord.hand_over(target)  # 第二次已成功，第三次不该再调
    assert len(installer.calls) == 2, "成功之后不再重复移交"
    await coord.stop()


async def test_handover_stops_retrying_at_the_configured_limit(tmp_path):
    """连续失败到上限就收口，并留一条「不会自动恢复」的终止诊断。

    没有上限的话，一个永远装不上的材料会让每一次请求都多跑一趟移交。
    上限取重试配置的同一项，与后台重试一个口径。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller(fail_times=99)
    config = _config(tmp_path)
    config = dataclasses.replace(
        config, retry=dataclasses.replace(config.retry, max_attempts=2)
    )
    coord = _build(config, provider, installer)
    await coord.start()
    target = Target()

    with pytest.raises(SkillHubError):
        await coord.hand_over(target)
    await coord.hand_over(target)   # 第二次：到上限，收口
    await coord.hand_over(target)   # 第三次：已收口，不再调移交实现

    assert len(installer.calls) == 2, f"到上限后不该再试：{installer.calls}"
    await coord.stop()


async def test_handover_keeps_retrying_before_reaching_the_limit(tmp_path):
    """连续失败但**还没到上限**：每一次请求都要真的再试，且只有第一次抛。

    **这是本次改动要落地的核心中间态，而三条移交判据原本没有一条走到它。**
    上一条把上限设成 2，第二次失败即收口，走的是「到上限」那一支；`test_t08`
    的第二次请求成功了，同样绕开这里。于是「失败了、还没到上限、下一次请求
    继续重试」——也就是权威要的「继续诊断和重试」本身——在判据里一次都没被执行过。
    准出的「新增产品行有判据执行过」正是从这里报出未覆盖行的。

    怎样才会失败：把失败也记进「已处理」，第二次请求不会再调移交实现，
    下面的调用次数断言当场转红。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller(fail_times=99)
    config = _config(tmp_path)
    config = dataclasses.replace(
        config, retry=dataclasses.replace(config.retry, max_attempts=5)
    )
    coord = _build(config, provider, installer)
    await coord.start()
    target = Target()

    with pytest.raises(SkillHubError):
        await coord.hand_over(target)    # 第一次失败：抛给调用方
    await coord.hand_over(target)        # 第二次失败：不抛，仍在上限内
    await coord.hand_over(target)        # 第三次失败：同上

    assert len(installer.calls) == 3, f"未到上限前每次请求都要再试：{installer.calls}"
    await coord.stop()


async def test_a_material_near_the_limit_does_not_take_a_new_one_down_with_it(tmp_path):
    """旧材料到上限收口时，**同批新入池的材料不跟着出局**（社区评审 2026-09-22 检出）。

    ## 它钉住什么

    失败记账按路径存，但此前返回的是**批内最大值**，于是收口与抛错都成了按批的动作：
    一条旧材料达到上限，同批的新材料被一起写进已收口集合，而 `pending` 正是
    「池内不在已收口集合里的」——新材料因此**第一次失败就永久出局**，
    再也不会被移交，也就永远不可用。

    评审给的复现即本判据：上限 2，甲失败一次后乙入池，下一次批量失败时
    甲计到 2、乙只计到 1，但按批看只见一个 2。

    ## 三处断言各钉一件事

    1. 第三次移交**只含乙**——甲收口、乙仍在重试；
    2. 第二次移交**要抛**——乙的首次失败该向上抛一次。按批内最大值看时这里是 2、
       不等于 1，乙一次都抛不出来，问题被悄悄咽下；
    3. 两条都到上限后不再调移交实现。

    ## 怎样才会失败

    把失败记账的返回值改回批内最大值（或让收口按该值判整批），
    第一处断言当场转红：第三次移交根本不会发生。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller(fail_times=99)
    config = _config(tmp_path)
    config = dataclasses.replace(
        config, retry=dataclasses.replace(config.retry, max_attempts=2)
    )
    coord = _build(config, provider, installer, sleep=_never)
    await coord.start()
    target = Target()

    with pytest.raises(SkillHubError):
        await coord.hand_over(target)        # 甲第 1 次失败：首次，抛

    b = _material(tmp_path, "beta")
    provider._reports = [SkillDownloadReport(entries=(a, b), complete=True)]
    await coord.refetch()                     # 乙入池

    with pytest.raises(SkillHubError):
        # 甲第 2 次（到上限、收口），乙第 1 次——**乙的首次失败应当抛**
        await coord.hand_over(target)
    await coord.hand_over(target)             # 只该对乙再试；乙第 2 次到上限

    assert len(installer.calls) == 3, f"甲收口不该带走乙：{installer.calls}"
    assert installer.calls[1][1] == (a.local_path, b.local_path)
    assert installer.calls[2][1] == (b.local_path,), (
        f"第三次只该移交乙，甲已到上限收口：{installer.calls}")

    await coord.hand_over(target)             # 两条都收口，不再调
    assert len(installer.calls) == 3
    await coord.stop()


async def test_v17_second_instance_receives_all_material(tmp_path):
    """实例甲收过之后，实例乙仍能收到全部材料（T-09）。

    框架的技能注册表是实例私有的：注册进实例甲对实例乙不可见，
    故记账的键必须是「实例身份 + 本地路径」，不能是资产标识。
    """
    a, b = _material(tmp_path, "alpha"), _material(tmp_path, "beta")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a, b), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer)
    await coord.start()
    first, second = Target(), Target()

    await coord.hand_over(first)
    await coord.hand_over(second)

    assert len(installer.calls) == 2
    assert installer.calls[0][1] == installer.calls[1][1] == (a.local_path, b.local_path)
    assert installer.calls[0][0] is first
    assert installer.calls[1][0] is second
    await coord.stop()


async def test_new_material_reaches_target_on_the_next_request(tmp_path):
    """后台重试补进来的材料，从**下一轮新请求**起对该实例可用（V10、`FEAT-005:41`）。

    `FEAT-005:151` 的后半（「成功注册后从下一轮新请求开始首次生效，后续不自动刷新、
    替换或卸载」）判在这里：生效的边界是**下一次请求**而非取材完成的那一刻——
    已在途的请求不会被中途改变能力集，这正是「首次生效」与「热刷新」的分界。
    """
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer, sleep=_never)
    await coord.start()
    target = Target()
    await coord.hand_over(target)

    b = _material(tmp_path, "beta")
    provider._reports = [SkillDownloadReport(entries=(a, b), complete=True)]
    await coord.refetch()
    await coord.hand_over(target)

    assert len(installer.calls) == 2
    assert installer.calls[1][1] == (b.local_path,)  # 只补新的那条，不重复移交旧的
    await coord.stop()


async def test_hand_over_ignores_missing_target(tmp_path):
    """目标为空：记诊断并返回，请求照常处理（§4.2.1 分支条件）。"""
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = FakeInstaller()
    coord = _build(_config(tmp_path), provider, installer)
    await coord.start()

    await coord.hand_over(None)

    assert installer.calls == []
    await coord.stop()


async def test_concurrent_hand_over_on_same_target_installs_once(tmp_path):
    """同一目标的并发移交由该目标的专属锁串行，后到者见待移交为空而返回（§4.2.2）。"""
    a = _material(tmp_path, "alpha")
    provider = FakeProvider(reports=[SkillDownloadReport(entries=(a,), complete=True)])
    installer = _SlowInstaller()
    coord = _build(_config(tmp_path), provider, installer)
    await coord.start()
    target = Target()

    await asyncio.gather(*(coord.hand_over(target) for _ in range(5)))

    assert len(installer.calls) == 1
    await coord.stop()


# ── 判据设施 ────────────────────────────────────────────────────────────


class _SlowInstaller(FakeInstaller):
    """移交期间让出事件循环，制造出「首个在移交、其余在锁上等」的真实窗口。"""

    async def install(self, agent: object, entries: Sequence[LocalSkillEntry]) -> None:
        await asyncio.sleep(0)
        await super().install(agent, entries)


async def _never(_delay: float) -> None:
    """恒不返回的等待：让后台重试任务停在第一次等待上，判据只看它建没建起来。"""
    await asyncio.Event().wait()


class _Ticks:
    """可注入的等待：调用方 `advance()` 一次，被等待方才放行一次。

    **判据不睡真实时间**——按固定间隔重试的实现，用真实时间验证要么慢得不可接受，
    要么靠缩短间隔间接验证（那测的就不是同一件事了）。

    **一次等待一个 future，不用共享的置位标志**：置位标志有一个先后顺序的坑——
    后台任务是 `create_task` 建的，`start()` 返回时它可能一次都还没跑。此时
    `advance()` 先置位、任务后到达等待点并把标志清掉，那一次放行就凭空消失，
    重试永远停在首次延迟上。逐次排队的 future 没有这个先后顺序问题。
    """

    def __init__(self) -> None:
        self._waiters: list[asyncio.Future] = []
        #: 每次等待的时长，判据可断言首次延迟与后续间隔取的是配置值。
        self.delays: list[float] = []

    async def __call__(self, delay: float) -> None:
        self.delays.append(delay)
        future: asyncio.Future = asyncio.get_running_loop().create_future()
        self._waiters.append(future)
        await future

    async def advance(self) -> None:
        """放行一次等待，并把控制权交回后台任务直到它再次等待。"""
        for _ in range(20):  # 先让后台任务真的跑到等待点
            if self._waiters:
                break
            await asyncio.sleep(0)
        if self._waiters:
            self._waiters.pop(0).set_result(None)
        for _ in range(20):
            await asyncio.sleep(0)


async def test_retry_delays_come_from_config(tmp_path):
    """首次延迟与后续间隔取配置值，不是写死的常数（§6.2 两行）。"""
    provider = FakeProvider(
        reports=[SkillHubError(SkillHubErrorCategory.CONNECT_FAILED, "不可达")]
    )
    ticks = _Ticks()
    coord = _build(
        _config(tmp_path, initial_delay_s=1.5, period_s=7.25), provider, FakeInstaller(), sleep=ticks
    )

    await coord.start()
    await ticks.advance()

    assert ticks.delays[0] == 1.5
    assert ticks.delays[1] == 7.25
    await coord.stop()
