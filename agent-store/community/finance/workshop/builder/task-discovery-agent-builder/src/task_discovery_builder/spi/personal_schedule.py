"""C2 个人事务 SPI 消费层。

统一检索语义（候选契约，字段随首个实现 PR 定稿于
``docs/architecture/contracts/personal-schedule-spi.md``）：

- 请求：数据域枚举 + 显式日期区间（ISO 日期字符串）+ 范围声明；
- 结果：条目列表，每条携带四要素所需最小元数据与证据定位载荷；
- 失败语义：``degraded`` 是结果的一部分而不是异常旁路 —— 数据源不可用、
  未授权等情况通过 ``status="degraded"`` + 缺口说明返回。

可见性即权限：范围声明本期仅允许 ``personal``；可见性判断委托来源系统，
本层不做越权过滤的兜底补偿。
"""

from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field

DOMAIN_SCHEDULE = "schedule"
DOMAIN_MEETING = "meeting"
DOMAIN_TODO = "todo"
DOMAIN_OA_MESSAGE = "oa_message"
DOMAIN_EMAIL = "email"

ALL_DOMAINS = [DOMAIN_SCHEDULE, DOMAIN_MEETING, DOMAIN_TODO, DOMAIN_OA_MESSAGE, DOMAIN_EMAIL]
SCOPE_PERSONAL = "personal"

STATUS_OK = "ok"
STATUS_DEGRADED = "degraded"


@dataclass(frozen=True)
class EvidenceRef:
    """证据定位载荷：四要素中"来源定位"的最小形状。"""

    entry_id: str
    domain: str
    locator: str


@dataclass(frozen=True)
class PersonalItem:
    """一条可呈现的个人事务条目。

    ``time_text`` 为空表示来源未给明确时刻，调用方应按规格默认值登记
    标注"未定时"，不得虚构精确时间。
    """

    time_text: str
    summary: str
    domain: str
    evidence: EvidenceRef
    date: str = ""
    untimed: bool = False


@dataclass(frozen=True)
class RetrievalRequest:
    domains: list[str]
    date_from: str
    date_to: str
    scope: str = SCOPE_PERSONAL


@dataclass(frozen=True)
class RetrievalResult:
    status: str
    items: list[PersonalItem] = field(default_factory=list)
    gaps: list[str] = field(default_factory=list)


class PersonalScheduleAdapter(ABC):
    """可替换后端的检索协议：真实行内接口对齐后新增实现即可替换样例源。"""

    @abstractmethod
    def query(self, request: RetrievalRequest) -> RetrievalResult:
        raise NotImplementedError


def _in_range(record_date: str, request: RetrievalRequest) -> bool:
    return bool(record_date) and request.date_from <= record_date <= request.date_to


class SamplePersonalScheduleSource(PersonalScheduleAdapter):
    """脱敏样例数据源：用传入的合成记录驱动全链路验证与演示。

    记录字段：entry_id / domain / date / time(可为 None) / summary / locator。
    ``available=False`` 用于模拟数据源不可达，验证 degraded 语义。
    """

    def __init__(self, records: list[dict[str, object]], available: bool = True) -> None:
        self._records = list(records)
        self._available = bool(available)

    def query(self, request: RetrievalRequest) -> RetrievalResult:
        if request.scope != SCOPE_PERSONAL:
            return RetrievalResult(
                status=STATUS_DEGRADED,
                gaps=[f"不支持的范围声明：{request.scope}；本期仅 personal"],
            )
        if not self._available:
            return RetrievalResult(
                status=STATUS_DEGRADED,
                gaps=["个人事务 SPI 数据源不可达；结果可能不完整"],
            )

        unknown_domains = sorted(set(request.domains) - set(ALL_DOMAINS))
        if unknown_domains:
            return RetrievalResult(
                status=STATUS_DEGRADED,
                gaps=[f"未知数据域：{', '.join(unknown_domains)}"],
            )

        items: list[PersonalItem] = []
        for record in self._records:
            if record.get("domain") not in request.domains:
                continue
            if not _in_range(str(record.get("date", "")), request):
                continue
            raw_time = record.get("time")
            untimed = raw_time in (None, "")
            items.append(
                PersonalItem(
                    time_text="" if untimed else str(raw_time),
                    summary=str(record.get("summary", "")),
                    domain=str(record.get("domain")),
                    evidence=EvidenceRef(
                        entry_id=str(record.get("entry_id", "")),
                        domain=str(record.get("domain")),
                        locator=str(record.get("locator", "")),
                    ),
                    date=str(record.get("date", "")),
                    untimed=untimed,
                )
            )
        items.sort(key=lambda i: (i.date, i.time_text or "99:99"))
        return RetrievalResult(status=STATUS_OK, items=items)


def render_four_elements(item: PersonalItem) -> dict[str, str]:
    """按回答构成四要素渲染单条建议；未定时不虚构时间。"""

    return {
        "时间": item.time_text if item.time_text else "未定时",
        "事项摘要": item.summary,
        "来源类型": item.domain,
        "来源定位": item.evidence.locator,
    }
