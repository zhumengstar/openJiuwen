"""C4 找事 Agent 产物运行单元。

加载装配配置后回答自然语言问题：解析时间口径 → 经个人事务 SPI 检索 →
按四要素渲染建议（"未定时"条目不虚构时间）→ 任一通道缺失时整体 degraded
呈现并说明缺口。行内 LLM 端点为部署声明的模型依赖，本模块自测与演示均使用
fixture 推理源，不发起网络请求。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import date, timedelta
from typing import Callable

from .assembler import AssemblyResult
from .spi.personal_schedule import (
    STATUS_DEGRADED,
    STATUS_OK,
    PersonalScheduleAdapter,
    RetrievalRequest,
    RetrievalResult,
    render_four_elements,
)

#: 未命中任何别名时兜底的缺省口径 key。
FALLBACK_WORD_KEY = "recent"

#: 内建中文表面词（与规格 aliases 取并集）：canonical 词的重命名覆盖
#: 不应丢失既有问法匹配能力——这是评审发现 #2 的关键语义桥。
BUILTIN_SURFACE_ALIASES: dict[str, list[str]] = {
    "today": ["今天", "今日"],
    "recent": ["近期"],
}


@dataclass(frozen=True)
class Answer:
    question: str
    status: str
    items: list[dict[str, str]] = field(default_factory=list)
    gaps: list[str] = field(default_factory=list)
    date_from: str = ""
    date_to: str = ""
    matched_word: str = ""
    not_answerable_reason: str = ""


def _build_surface_matcher(
    glossary: dict[str, dict],
) -> list[tuple[str, str]]:
    """从规格 glossary 动态派生 surface→word_key 映射。

    优先级：显式 aliases > 词 key 本身；同一 surface 长者优先，
    保证"今天上午"这类复合词不会被过短别名抢先命中。
    """

    surfaces: list[tuple[str, str]] = []
    for word_key, entry in glossary.items():
        keys: list[str] = []
        raw_aliases = entry.get("aliases") if isinstance(entry, dict) else None
        if isinstance(raw_aliases, list):
            keys.extend(str(a) for a in raw_aliases if str(a).strip())
        # 内建中文别名恒并入（并集语义）：重命名 alias 不丢旧问法
        for builtin in BUILTIN_SURFACE_ALIASES.get(word_key, []):
            if builtin not in keys:
                keys.append(builtin)
        keys.append(word_key)
        for surface in keys:
            if surface.strip():
                surfaces.append((surface, word_key))
    # 长 surface 优先，避免子串抢占
    surfaces.sort(key=lambda pair: (-len(pair[0]), pair[0]))
    return surfaces


def resolve_range(glossary: dict[str, dict], word_key: str, today: date) -> tuple[date, date]:
    """按结构化时间口径计算区间；滚动窗口语义为"含今日共 N 天"。"""

    entry = glossary.get(word_key) or {}
    mode = entry.get("mode")
    offset = int(entry.get("start_offset_days") or 0)
    if mode == "fixed_day":
        return today + timedelta(days=offset), today + timedelta(days=offset)
    if mode == "rolling_days":
        days = int(entry.get("days") or 1)
        if days < 1:
            days = 1
        start = today + timedelta(days=offset)
        return start, start + timedelta(days=days - 1)
    # 防御分支：装配层已保证结构化入口，不应到达；按当日收敛避免越权猜测
    return today, today


class TaskDiscoveryAgent:
    """可部署的「找事」Agent 运行单元。"""

    def __init__(
        self,
        config: dict,
        adapter: PersonalScheduleAdapter,
        now_provider: Callable[[], date],
    ) -> None:
        self._config = config
        self._adapter = adapter
        self._now = now_provider
        # 运行时表面词匹配完全由规格 glossary 驱动（显式值优先，缺省保底）
        self._surfaces = _build_surface_matcher(config["time_glossary"])

    @property
    def untimed_note(self) -> str:
        note = self._config["untimed_rendering"]
        value = note["value"] if isinstance(note, dict) else str(note)
        return "未定时" if "未定时" in value else ""

    def answer(self, question: str, time_word: str | None = None) -> Answer:
        matched_word, word_key = self._match_word(question)
        if time_word:
            # 意图路由的时间槽位委托（FEAT-011）：槽位映射到已登记词 key 时
            # 覆盖问面匹配，让词表外口语（如「这周」）也能落到已登记口径。
            glossary = self._config.get("time_glossary", {})
            if time_word in glossary:
                matched_word, word_key = time_word, time_word
        if matched_word is None:
            return Answer(
                question=question,
                status="not-answerable",
                not_answerable_reason=(
                    f"问题不在本期可答范围；可答问法见规格："
                    f"{self._config['question_forms'].get('answerable', [])}"
                ),
            )

        today = self._now()
        start, end = resolve_range(self._config["time_glossary"], word_key, today)
        domains = self._config["bindings"]["personal_schedule"]["domains"]
        scope = self._config["bindings"]["personal_schedule"].get("scope", "personal")

        result: RetrievalResult = self._adapter.query(
            RetrievalRequest(
                domains=domains,
                date_from=start.isoformat(),
                date_to=end.isoformat(),
                scope=scope,
            )
        )

        if result.status == STATUS_DEGRADED:
            return Answer(
                question=question,
                status=STATUS_DEGRADED,
                gaps=list(result.gaps),
                date_from=start.isoformat(),
                date_to=end.isoformat(),
                matched_word=matched_word,
            )

        rendered = [render_four_elements(item) for item in result.items]
        return Answer(
            question=question,
            status=STATUS_OK,
            items=rendered,
            date_from=start.isoformat(),
            date_to=end.isoformat(),
            matched_word=matched_word,
        )

    def _match_word(self, question: str) -> tuple[str | None, str | None]:
        for surface, word_key in self._surfaces:
            if surface in question:
                return surface, word_key
        return None, None


def build_product(
    assembly: AssemblyResult,
    adapter: PersonalScheduleAdapter,
    now_provider: Callable[[], date] | None = None,
) -> TaskDiscoveryAgent:
    """从装配结果构建产物实例；报缺状态禁止产出。

    ``now_provider`` 可注入冻结时钟以便确定性测试与离线复现。
    """

    if not assembly.ok:
        raise ValueError(f"装配未完成，禁止构建产物；缺项：{assembly.missing}")
    provider = now_provider or date.today
    return TaskDiscoveryAgent(config=assembly.config, adapter=adapter, now_provider=provider)


def answer_with_trustworthy_query(runtime: "object", request: "object") -> "object":
    """Run the FEAT-018 profile only when a caller explicitly supplies it."""

    execute = getattr(runtime, "execute", None)
    if not callable(execute):
        raise TypeError("runtime must provide execute(request)")
    return execute(request)
