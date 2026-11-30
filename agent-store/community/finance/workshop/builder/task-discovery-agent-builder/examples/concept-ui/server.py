"""「找事」场景概念机 —— 本地交互演示服务。

支持：
- FEAT-001 单跳（今天/近期 日程待办 OA 邮件）
- FEAT-008/009 深搜编排（G2 承诺追踪 + 预算收据 + 缓存）
- LLM 承诺提取（可选）：模型调用借用 openJiuwen MaaS 管理
  （openjiuwen Model，DeepSeek/OpenAI 等 provider 均可）。
  端点与凭据只来自本地 model.local.json（不入库，见 model.example.json）
  或 TASK_DISCOVERY_LLM_* 环境变量；未配置时自动退回规则提取器。

启动::

    PYTHONUTF8=1 python examples/concept-ui/server.py [port]

浏览器打开 http://127.0.0.1:{port}
"""

from __future__ import annotations

import json
import logging
import sys
import threading
from datetime import date
from pathlib import Path
from typing import Callable
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

_LOG = logging.getLogger(__name__)

from task_discovery_builder.assembler import REQUIRED_DEPENDENCIES, assemble  # noqa: E402
from task_discovery_builder.deep_search import (  # noqa: E402
    STATUS_DEEP,
    DeepSearchOrchestrator,
    CommitmentExtractor,
)
from task_discovery_builder.intent_router import (  # noqa: E402
    build_intent_router,
)
from news_data import COLUMNS, MockNewsSource  # noqa: E402
from person_directory import MockPersonDirectory  # noqa: E402
from knowledge_demo import TraceError, load_trace, run_probe  # noqa: E402
from story_demo import StoryError, load_story  # noqa: E402
from task_discovery_builder.llm_extract import (  # noqa: E402
    extractor_from_settings,
    load_model_settings,
)
from task_discovery_builder.product import TaskDiscoveryAgent  # noqa: E402
from agent_core import AgentCore  # noqa: E402
from task_discovery_builder.spec_builder import build_spec  # noqa: E402
from task_discovery_builder.spi.personal_schedule import (  # noqa: E402
    EvidenceRef, PersonalItem, RetrievalRequest, RetrievalResult,
)

PORT_DEFAULT = 8799
TODAY_ANCHOR = (2026, 9, 1)
_MODEL_SETTINGS = load_model_settings(Path(__file__).parent / "model.local.json")

# ---------------------------------------------------------------------------
# 数据
# ---------------------------------------------------------------------------

RECORDS = [
    {"entry_id": "CAL-001", "domain": "schedule", "date": "2026-09-01", "time": "09:30",
     "summary": "项目周会（脱敏样例）", "locator": "日历事件#CAL-001"},
    {"entry_id": "TODO-014", "domain": "todo", "date": "2026-09-01", "time": None,
     "summary": "补齐客户回访记录（脱敏样例）", "locator": "待办#TODO-014"},
    {"entry_id": "OA-102", "domain": "oa_message", "date": "2026-09-02", "time": None,
     "summary": "确认季度差旅预算口径", "locator": "OA消息#OA-102"},
    {"entry_id": "EMAIL-007", "domain": "email", "date": "2026-09-04", "time": None,
     "summary": "更新风险台账的提醒", "locator": "邮件#EMAIL-007/正文段2"},
    {"entry_id": "MEET-203", "domain": "meeting", "date": "2026-09-07", "time": "15:00",
     "summary": "与风险部的对齐会", "locator": "会议邀请#MEET-203"},
    {"entry_id": "CAL-881", "domain": "meeting", "date": "2026-08-20", "time": "14:00",
     "summary": "与客户X方案沟通会", "locator": "日历事件#CAL-881",
     "minutes_segments": [
         {"segment_id": "MIN-3", "text": "承诺：补充安全测评报告，09-20 前"},
         {"segment_id": "MIN-5", "text": "承诺：提供方案终版"}]},
    {"entry_id": "TODO-231", "domain": "todo", "date": "2026-08-25", "time": None,
     "summary": "补充安全测评报告", "locator": "待办#TODO-231"},
]

# 数据面扩展样例（owner 2026-08-29 确认纳入演示）：文件库（公文）与知识库
# （萃取条目）。全部合成脱敏；生产行内部署经文件/知识工程消费接口接入。

FILE_DOCS = [
    {"doc_id": "DOC-2026-018", "kind": "任命通知", "date": "2026-08-12",
     "doc_no": "某行分〔2026〕18号",
     "title": "关于员工甲同志任职的通知",
     "facts": {"人名": "员工甲", "部门": "某分行金融科技部", "职务": "总经理"},
     "source": "OA 公文库（合成样例）"},
    {"doc_id": "DOC-2026-022", "kind": "项目发文", "date": "2026-08-20",
     "doc_no": "某行研〔2026〕22号",
     "title": "关于成立智能找事专项工作组的通知",
     "facts": {"项目": "智能找事专项", "组长": "员工丙（示例中心）",
               "成员": "员工甲、员工乙"},
     "source": "OA 公文库（合成样例）"},
    {"doc_id": "DOC-2026-025", "kind": "聘任通知", "date": "2026-08-28",
     "doc_no": "某行人〔2026〕25号",
     "title": "关于聘任员工014同志为大模型领域首席专家的通知",
     "facts": {"人名": "员工014", "职务": "大模型领域首席专家", "部门": "算法工程部"},
     "source": "OA 公文库（合成样例）"},
]

KB_ENTRIES = [
    {"kb_id": "KB-ORG-001", "kind": "组织架构", "title": "某分行组织架构（萃取）",
     "content": "某分行分管金融科技的行领导为员工乙副行长；金融科技部总经理为员工甲。",
     "extracted_from": ["DOC-2026-018"], "updated": "2026-08-28"},
    {"kb_id": "KB-EXP-001", "kind": "专家名录", "title": "大模型领域专家名录（萃取）",
     "content": "大模型领域首席专家：员工014（算法工程部），2026-08 经某行人〔2026〕25号文聘任。",
     "extracted_from": ["DOC-2026-025"], "updated": "2026-08-28"},
]

DATA_PLANE = {
    "personal": RECORDS,
    "files": FILE_DOCS,
    "knowledge": KB_ENTRIES,
    "boundary_note": "合成脱敏样例；生产经个人事务/文件/知识工程消费接口接入（内部 SPI）",
}

MATERIAL = {
    "answerable": [
        "我今天的工作安排", "近期要跟进的事项", "我近期有什么安排",
        "我近期的工作事项", "近期的工作安排", "我最近有什么事",
    ],
    "excluded_questions": ["帮我订会议室", "帮我写周报"],
    "acceptance_ref": "concept-ui@demo",
}

PRESETS: dict[str, dict] = {
    "normal": {"title": "① 正常日（含未定时条目）", "hint": "混合定时与未定时条目", "available": True},
    "outage": {"title": "② 数据源断连（降级可见）", "hint": "来源不可达 → degraded + 缺口", "available": False},
    "deep": {"title": "③ 复合深搜·承诺追踪", "hint": "G2 多跳：会议检索→承诺提取→逐条核对（含预算收据）", "available": True},
}


# ---------------------------------------------------------------------------
# 适配器
# ---------------------------------------------------------------------------

class SampleAdapter:
    """样例数据源适配器：按 RetrievalRequest 过滤。"""

    def __init__(self, records: list[dict], available: bool = True) -> None:
        self._records = records
        self._available = available

    def query(self, request) -> RetrievalResult:
        if not self._available:
            return RetrievalResult(status="degraded", gaps=["数据源不可达"])
        items = []
        for r in self._records:
            if r.get("domain") not in request.domains:
                continue
            if not (request.date_from <= str(r.get("date", "")) <= request.date_to):
                continue
            raw_time = r.get("time")
            items.append(PersonalItem(
                time_text=str(raw_time) if raw_time else "",
                summary=str(r.get("summary", "")),
                domain=str(r.get("domain", "")),
                evidence=EvidenceRef(
                    entry_id=str(r.get("entry_id", "")),
                    domain=str(r.get("domain", "")),
                    locator=str(r.get("locator", "")),
                ),
                date=str(r.get("date", "")),
                untimed=raw_time is None,
            ))
        return RetrievalResult(status="ok", items=items)


class DictEntrySource:
    """条目字典数据源（深搜编排器用，实现 query_entries 协议）。

    断连时返回 None 显式声明不可达（编排器降级协议），与单跳侧
    SampleAdapter 的 degraded 语义对齐，保证 outage 预设全链一致。
    """

    def __init__(self, records: list[dict], available: bool = True) -> None:
        self._records = records
        self._available = available

    def query_entries(self, request: RetrievalRequest) -> list[dict] | None:
        if not self._available:
            return None
        entries = []
        for record in self._records:
            if record.get("domain") not in request.domains:
                continue
            if request.date_from <= str(record.get("date", "")) <= request.date_to:
                entries.append(dict(record))
        return entries


class _TracedSource:
    """检索事件采集：包一层 query_entries，把每次真实检索记入事件流。"""

    def __init__(self, inner: DictEntrySource, events: RequestEvents) -> None:
        self._inner = inner
        self._events = events

    def query_entries(self, request: RetrievalRequest) -> list[dict] | None:
        entries = self._inner.query_entries(request)
        self._events.append({
            "kind": "query",
            "domains": ",".join(request.domains),
            "count": 0 if entries is None else len(entries),
            "degraded": entries is None,
        })
        return entries


class _TracedExtractor:
    """提取事件采集：包一层 extract，记录后端形态/调用数/产出。"""

    def __init__(self, inner: CommitmentExtractor, events: RequestEvents) -> None:
        self._inner = inner
        self._events = events

    def extract(self, segments: list[dict[str, str]]) -> list[str]:
        result = self._inner.extract(segments)
        usage = getattr(result, "usage", None)
        self._events.append({
            "kind": "extract",
            "segments": len(segments),
            "count": len(result),
            "backend": str(getattr(usage, "backend", "rule")),
            "llm_calls": int(getattr(usage, "llm_calls", 1)),
            "fallback_used": bool(getattr(usage, "fallback_used", False)),
        })
        return result


# ---------------------------------------------------------------------------
# 构建 spec / assembly / agents（一次性）
# ---------------------------------------------------------------------------

built = build_spec(MATERIAL)
if built.status != "ok":
    raise RuntimeError(f"内置材料非法：{built.open_questions}")

ASSEMBLY = assemble(built.spec, {"adapter_id": "sample"}, set(REQUIRED_DEPENDENCIES))
FIXED = date(*TODAY_ANCHOR)

_BASE_EXTRACTOR: CommitmentExtractor = extractor_from_settings(_MODEL_SETTINGS)
_PERSON_DIR = MockPersonDirectory(Path(__file__).resolve().parent / "person_directory.json")


def _sanitize_history(raw) -> list[dict[str, str]]:
    """多轮会话历史清洗（FEAT-013）：仅 user/assistant 角色。

    最多保留最近 8 条、单条 ≤500 字、非法条目静默丢弃；缺省=单轮。
    """
    if not isinstance(raw, list):
        return []
    out: list[dict[str, str]] = []
    for item in raw[-8:]:
        if not isinstance(item, dict):
            continue
        role = item.get("role")
        content = item.get("content")
        if role in ("user", "assistant") and isinstance(content, str) and content.strip():
            out.append({"role": role, "content": content.strip()[:500]})
    return out


def _relevant(blob: str, keywords: set[str], min_score: int = 5) -> bool:
    """来源相关性门槛：命中词按长度累计计分，低于阈值不触发补全。

    滑窗切出的二字词单看极易误命中（"领域""负责"这类通用词恰好同时
    出现在无关问句与无关文章里），两个二字词巧合累计 4 分不触发；
    真实主题重叠会跨多个词累计到阈值以上。
    """
    score = sum(len(kw) for kw in keywords if kw and kw in blob)
    return score >= min_score


def person_lookup(question: str, entity: str) -> dict:
    """统一找人检索：人物目录 + 知识库 + 公文 + 网讯，多源合并且去重。

    目录零命中=数据面未收录，不虚构；目录外的补全（知识库/公文/网讯）
    必须先过 _relevant 相关性门槛，避免无关问法拖出既有人物。
    """
    result = _PERSON_DIR.search(question, entity)
    persons = list(result.get("persons", []))
    # 目录唯一精确点名：问句含唯一在册人名原词时直接返回该人，
    # 多源补全不得把他人混入（目录唯一命中不被污染的守卫口径）。
    exact_hits = [name for name in _PERSON_DIR.people_by_name if name and name in question]
    if (len(exact_hits) == 1 and len(persons) == 1
            and persons[0].get("人名") == exact_hits[0]):
        return {"persons": persons, "source_note": result.get("source_note", "")}
    seen = {p["人名"] for p in persons if p.get("人名")}

    keywords = set(_kw_terms(question)) | set(_kw_terms(entity))
    # 问句点名的人名是强检索键：目录或公文在册人名原词入关键词
    # （三字人名的二字滑窗只有 4 分，不足以单独过公文相关性门槛）
    keywords |= {name for name in _PERSON_DIR.people_by_name if name in question}
    keywords |= {doc.get("facts", {}).get("人名", "") for doc in FILE_DOCS
                 if doc.get("facts", {}).get("人名", "") in question}

    # 知识库检索
    for kb in KB_ENTRIES:
        content = kb.get("content", "")
        if not _relevant(content + kb.get("title", ""), keywords):
            continue
        for name, person in _PERSON_DIR.people_by_name.items():
            if name in content and name not in seen:
                seen.add(name)
                persons.append({
                    "人名": name, "职务": person.get("职务", ""),
                    "部门": person.get("dept", ""), "小组": person.get("group", "—"),
                    "分管领导": person.get("leader", "—"),
                    "来源": f"知识库 {kb['kb_id']}",
                })

    # 公文检索
    for doc in FILE_DOCS:
        facts = doc.get("facts", {})
        pname = facts.get("人名", "")
        if not pname or pname in seen:
            continue
        blob = doc.get("title", "") + doc.get("doc_no", "") + \
            json.dumps(facts, ensure_ascii=False)
        # 问句原词点名公文在册人名 = 强检索键，直接命中；
        # （二字脱敏称谓如"员工甲"无法仅靠滑窗凑足门槛分，故单列）。
        if pname in question or _relevant(blob, keywords):
            seen.add(pname)
            persons.append({
                "人名": pname, "职务": facts.get("职务", ""),
                "部门": facts.get("部门", ""), "小组": "—",
                "分管领导": "—", "来源": f"公文 {doc['doc_id']}",
            })

    # 网讯检索：文章命中问题关键词且正文出现目录人名
    for article in _NEWS_SOURCE.list_all():
        blob = article.get("title", "") + article.get("content", "")
        if not _relevant(blob, keywords):
            continue
        for name, person in _PERSON_DIR.people_by_name.items():
            if name in blob and name not in seen:
                seen.add(name)
                persons.append({
                    "人名": name, "职务": person.get("职务", ""),
                    "部门": person.get("dept", ""), "小组": person.get("group", "—"),
                    "分管领导": person.get("leader", "—"),
                    "来源": f"网讯 {article.get('news_id', '')}",
                })

    return {"persons": persons, "source_note": result.get("source_note", "")}


# 预留 SPI 位（FEAT-003 统一资讯 SPI）：落地时以真实检索实现替换 MockNewsSource
_NEWS_SOURCE = MockNewsSource()
_INTENT_ROUTER = build_intent_router(_MODEL_SETTINGS)


class _TracedIntentRouter:
    """意图路由事件采集：包一层 route，把每次判别记入事件流供 trace 展示。"""

    def __init__(self, inner, events: list[dict]) -> None:
        self._inner = inner
        self._events = events

    def route(self, question: str):
        result = self._inner.route(question)
        if result is None:
            self._events.append({"kind": "route", "backend": "fallback",
                                 "intent": "unrouted", "entity": "",
                                 "time_range": ""})
        else:
            self._events.append({"kind": "route", "backend": result.backend,
                                 "intent": result.intent,
                                 "entity": result.entity,
                                 "time_range": result.time_range})
        return result


class RequestEvents:
    """收集当前请求线程的事件，避免并发请求的推理轨迹互串。"""

    def __init__(self) -> None:
        self._tls = threading.local()

    def _list(self) -> list[dict]:
        items = getattr(self._tls, "items", None)
        if items is None:
            items = []
            self._tls.items = items
        return items

    def append(self, event: dict) -> None:
        self._list().append(event)

    def clear(self) -> None:
        self._tls.items = []

    def snapshot(self) -> list[dict]:
        return list(self._list())


_EVENTS = RequestEvents()


def _make_agent(records: list[dict], available: bool = True) -> tuple[DeepSearchOrchestrator, RequestEvents]:
    """构建一个 preset 的编排器与它自己的推理事件收集器（线程本地隔离）。"""
    events = _EVENTS
    adapter = SampleAdapter(records, available=available)
    base = TaskDiscoveryAgent(
        config=ASSEMBLY.config, adapter=adapter, now_provider=lambda: FIXED,
    )
    intent_router = (
        _TracedIntentRouter(_INTENT_ROUTER, events) if _INTENT_ROUTER else None
    )
    orchestrator = DeepSearchOrchestrator(
        config=ASSEMBLY.config,
        base_agent=base,
        entry_source=_TracedSource(DictEntrySource(records, available=available), events),
        extractor=_TracedExtractor(_BASE_EXTRACTOR, events),
        now_provider=lambda: FIXED,
        intent_router=intent_router,
        person_lookup=person_lookup,
    )
    return orchestrator, events


# ---------------------------------------------------------------------------
# 构建 Agent 实例
# ---------------------------------------------------------------------------

_NORMAL, _EV_NORMAL = _make_agent(RECORDS, available=True)
_OUTAGE, _EV_OUTAGE = _make_agent(RECORDS, available=False)
_DEEP, _EV_DEEP = _make_agent(RECORDS, available=True)

AGENTS: dict[str, dict] = {
    "normal": {"agent": _NORMAL, "events": _EV_NORMAL},
    "outage": {"agent": _OUTAGE, "events": _EV_OUTAGE},
    "deep": {"agent": _DEEP, "events": _EV_DEEP},
}

META = {
    "service": "task-discovery-concept-ui",
    "today_anchor": "-".join(f"{x:02d}" for x in TODAY_ANCHOR),
    "extractor": "llm+rule-fallback" if _MODEL_SETTINGS else "rule",
    "intent_router": "llm" if _INTENT_ROUTER else "rule-fast-path",
    "agent": "llm" if _MODEL_SETTINGS else "rule-fast-path",
    "presets": [
        {"id": pid, "title": p["title"], "hint": p["hint"]}
        for pid, p in PRESETS.items()
    ],
    "sample_questions": [
        "我今天的工作安排",
        "近期要跟进的事项",
        "上次和客户X开会答应的事现在进展如何？",
        "帮我订一间会议室",
    ],
}


# ---------------------------------------------------------------------------
# Agent 模式（FEAT-012）：LLM 配置后启用，Agent 自主调用工具
# ---------------------------------------------------------------------------

AGENT_SOP = (
    "你是「找事」助手，负责帮用户发现遗漏的事项和找到关键人物。\n"
    "当前日期：2026-09-01（冻结时钟，所有日期计算以此为基准）。\n\n"
    "标准操作流程（SOP）：\n"
    "1. 理解用户问句的时间范围和关注对象\n"
    "2. 立即调用合适的工具检索相关数据源"
    "（日程/待办/会议/网讯/人物目录），不要追问用户\n"
    "3. 对会议纪要提取承诺并核对跟进状态\n"
    "4. 综合多轮工具结果给出证据化回答\n"
    "5. 每条结论必须附带来源定位；无证据支撑不回答\n"
    "6. 数据不足时明确告知缺口，不虚构信息\n\n"
    "找人契约：找人类问题只能基于 search_people 等检索工具返回的人物证据"
    "回答（人名/职务/部门/来源）；检索不到时明确说明「数据面未收录」，"
    "不得虚构人名或职务，不得把无关人物绑定到问句。\n\n"
    "注意：不要向用户追问补充信息，直接用工具检索并回答。\n"
    "工具参数 start 和 end 的格式为 YYYY-MM-DD。\n"
)

# 断连演练（outage）固定降级说明：不经 LLM 生成，代码强制后置条件——
# 该模式下响应 answer 恒等于本常量，不存在虚构结论的可能（R4 评审修复）。
OUTAGE_AGENT_ANSWER = (
    "数据源断连演练：当前所有数据源不可达，暂时无法给出基于证据的回答，"
    "请稍后重试。"
)


def _tool_get_by_domain(domain: str, start: str, end: str) -> list[dict]:
    matches = []
    for record in RECORDS:
        if record.get("domain") != domain:
            continue
        if start <= record.get("date", "") <= end:
            matches.append(dict(record, domain=record.get("domain", "")))
    return matches


def _kw_terms(text: str) -> list[str]:
    """检索词切分：空格分词；≥4 字的长词补 2 字滑窗，供宽容匹配。

    中文问句通常无分词边界（如"大模型首席专家是谁"），滑窗保证复合词
    仍能命中"大模型领域首席专家"这类变体文本；单字词丢弃防噪声。
    """
    text = (text or "").replace("？", "").replace("?", "").replace("谁", " ")
    terms: list[str] = []
    for part in text.split():
        if len(part) >= 2:
            terms.append(part)
        if len(part) >= 4:
            terms.extend(part[i:i + 2] for i in range(len(part) - 1))
    seen: set[str] = set()
    return [t for t in terms if not (t in seen or seen.add(t))]


def make_agent_tools():
    """工具定义（闭包包装 RECORDS 和 _NEWS_SOURCE）。"""
    def get_schedule(start: str = "2026-06-01", end: str = "2026-12-31") -> list:
        matches = []
        for record in RECORDS:
            if record.get("domain") != "schedule":
                continue
            if start <= record.get("date", "") <= end:
                matches.append(dict(record, source=record.get("locator", "")))
        return matches

    def get_todos(start: str = "2026-06-01", end: str = "2026-12-31") -> list:
        matches = []
        for record in RECORDS:
            if record.get("domain") != "todo":
                continue
            if start <= record.get("date", "") <= end:
                matches.append(dict(record, source=record.get("locator", "")))
        return matches

    def get_meetings(start: str = "2026-06-01", end: str = "2026-12-31") -> list:
        matches = []
        for record in RECORDS:
            if record.get("domain") != "meeting":
                continue
            if start <= record.get("date", "") <= end:
                matches.append(dict(record, source=record.get("locator", "")))
        return matches

    def search_people(keyword: str = "") -> list:
        terms = _kw_terms(keyword)
        hits = []
        for person in _PERSON_DIR.people:
            blob = " ".join(str(v) for v in person.values())
            if any(t in blob for t in terms):
                hits.append({"人名": person["姓名"], "职务": person["职务"],
                             "部门": person["部门"], "小组": person.get("小组", "—"),
                             "分管领导": person.get("分管领导", "—")})
        return hits

    def search_news(query: str = "") -> list:
        seen: dict[str, dict] = {}
        for term in _kw_terms(query):
            for n in _NEWS_SOURCE.search(term):
                seen.setdefault(n["news_id"], {"news_id": n["news_id"],
                                               "date": n["date"], "column": n["column"],
                                               "title": n["title"], "content": n["content"]})
        return sorted(seen.values(), key=lambda n: n["date"], reverse=True)

    def search_docs(keyword: str = "") -> list:
        hits = []
        terms = _kw_terms(keyword)
        for doc in FILE_DOCS:
            blob = doc.get("title", "") + doc.get("doc_no", "") + \
                json.dumps(doc.get("facts", {}), ensure_ascii=False)
            if any(t in blob for t in terms):
                hits.append({"doc_id": doc["doc_id"], "kind": doc.get("kind", ""),
                             "date": doc.get("date", ""), "title": doc.get("title", ""),
                             "facts": doc.get("facts", {})})
        return hits

    def search_kb(keyword: str = "") -> list:
        terms = _kw_terms(keyword)
        return [{"kb_id": kb["kb_id"], "kind": kb.get("kind", ""),
                 "title": kb.get("title", ""), "content": kb.get("content", "")}
                for kb in KB_ENTRIES
                if any(t in kb.get("title", "") + kb.get("content", "") for t in terms)]

    return {
        "get_schedule": ("查日程", "参数: start(YYYY-MM-DD), end(YYYY-MM-DD)。按时间范围查日程条目", get_schedule),
        "get_todos": ("查待办", "参数: start(YYYY-MM-DD), end(YYYY-MM-DD)。按时间范围查待办条目", get_todos),
        "get_meetings": ("查会议", "参数: start(YYYY-MM-DD), end(YYYY-MM-DD)。按时间范围查会议及纪要（含分钟段）", get_meetings),
        "search_people": ("查人物", "参数: keyword(str)。按关键词检索人物目录（姓名/职务/部门）", search_people),
        "search_news": ("检索网讯", "参数: query(str)。按关键词检索网讯资讯（标题+正文）", search_news),
        "search_docs": ("检索公文", "参数: keyword(str)。按关键词检索公文库（标题/文号/事实字段）", search_docs),
        "search_kb": ("检索知识库", "参数: keyword(str)。按关键词检索知识库萃取条目", search_kb),
    }


AGENT_TOOLS: dict[str, tuple[str, str, Callable]] = {}
# 配置模型后的主请求路径（FEAT-012），仅服务 normal/deep——outage 走
# 确定性降级路径（见 do_POST），不经 LLM 自由文本（R4 评审修复）。
_AGENT_CORE: AgentCore | None = None

if _MODEL_SETTINGS:
    from task_discovery_builder.llm_extract import build_model  # noqa: E402

    _agent_model = build_model(_MODEL_SETTINGS)
    _AGENT_CORE = AgentCore(
        _agent_model,
        tools=make_agent_tools(),
        sop=AGENT_SOP,
    )


# ---------------------------------------------------------------------------
# HTTP Handler
# ---------------------------------------------------------------------------

def _clip(text: str, limit: int = 20) -> str:
    text = str(text)
    return text if len(text) <= limit else text[: limit - 1] + "…"


def _render_article_page(item: dict, source: MockNewsSource) -> str:
    """一条新闻一个网页：服务端渲染文章页（标题/正文/相关网讯）。"""
    others = [n for n in source.list_all() if n["news_id"] != item["news_id"]]
    related = "".join(
        f'<a class="rel" href="/news/{n["news_id"]}">{n["title"]}'
        f'<small>{n["date"]}</small></a>'
        for n in others[:3]
    )
    return f'''<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{item["title"]} · 网讯</title>
<style>
  :root{{--navy:#0d2030;--ink:#17252c;--muted:#6f7b7f;--paper:#f4f2eb;
        --card:#fffef9;--line:#dcded8;--green:#2f806a;--green-soft:#dcece4;
        --shadow:0 3px 14px rgba(22,45,54,.035)}}
  *{{box-sizing:border-box;margin:0;padding:0}}
  body{{background:var(--paper);color:var(--ink);
       font-family:Inter,"PingFang SC","Microsoft YaHei",sans-serif;min-height:100vh}}
  .masthead{{background:var(--navy);color:#f7f6ef;padding:18px 32px;position:relative;overflow:hidden}}
  .masthead::before{{content:"";position:absolute;width:220px;height:220px;left:-100px;top:-100px;
                     border:1px solid rgba(106,191,161,.15);border-radius:50%;
                     box-shadow:0 0 0 40px rgba(106,191,161,.025)}}
  .mast-row{{display:flex;align-items:center;gap:14px;max-width:900px;margin:0 auto;position:relative}}
  .mark{{width:40px;height:40px;border-radius:10px;background:#76c4a6;color:var(--navy);
        display:grid;place-items:center;font:800 19px/1 Georgia,serif}}
  .mast-row b{{font:600 20px/1.2 Georgia,"Songti SC",serif;letter-spacing:.3em}}
  .mast-row a{{margin-left:auto;color:#9db3ae;font-size:11.5px;text-decoration:none;
              border:1px solid #35506b;border-radius:99px;padding:6px 12px}}
  .mast-row a:hover{{color:#cfe3d8;border-color:#76c4a6}}
  article{{max-width:820px;margin:26px auto 40px;padding:30px 36px;background:var(--card);
           border:1px solid var(--line);border-radius:13px;box-shadow:0 12px 34px rgba(20,40,48,.08)}}
  .col{{font-size:9.5px;font-weight:700;color:var(--green);background:var(--green-soft);
        border-radius:5px;padding:3px 9px;font-family:monospace}}
  h1{{margin:14px 0 10px;font:600 25px/1.35 Georgia,"Songti SC",serif}}
  .meta{{color:var(--muted);font-size:11.5px;padding-bottom:14px;margin-bottom:16px;
        border-bottom:1px solid var(--line)}}
  .meta code{{color:var(--green);font-size:11px}}
  .body{{font-size:14px;line-height:2;color:#2b3a42;white-space:pre-wrap}}
  .rel-title{{margin:30px 0 10px;padding-top:16px;border-top:1px solid var(--line);
             color:var(--muted);font-size:11px;font-weight:700;letter-spacing:.12em}}
  .rel{{display:block;padding:9px 12px;margin-bottom:7px;border:1px solid var(--line);
       border-radius:9px;color:var(--ink);text-decoration:none;font-size:12.5px;
       transition:.15s}}
  .rel:hover{{border-color:#5c9c87;background:#f0f6f2}}
  .rel small{{display:block;color:var(--muted);margin-top:3px}}
</style>
</head>
<body>
  <div class="masthead"><div class="mast-row">
    <div class="mark">网</div><b>网 讯 · 内部资讯门户</b>
    <a href="/news">← 返回资讯列表</a>
  </div></div>
  <article>
    <span class="col">{item["column"]}</span>
    <h1>{item["title"]}</h1>
    <div class="meta">{item["date"]} · <code>{item["news_id"]}</code> · 合成脱敏样例</div>
    <div class="body">{item["content"]}</div>
    <p class="rel-title">相关网讯</p>
    {related}
  </article>
</body>
</html>'''


def _build_trace(answer, events) -> dict:
    events = events.snapshot() if hasattr(events, "snapshot") else list(events)
    """把一次回答的真实执行事件整理成推理轨迹：节点 + 事实 + 裁决。"""
    receipt = getattr(answer, "budget_receipt", None) or {}
    receipts = receipt.get("receipts", [])
    cache_hits = receipt.get("cache_hits", 0)
    spent, cap = receipt.get("spent_tokens", 0), receipt.get("cap_tokens", 0)
    queries = [e for e in events if e["kind"] == "query"]
    extracts = [e for e in events if e["kind"] == "extract"]
    route_events = [e for e in events if e["kind"] == "route"]
    nodes: list[dict] = []

    # 意图路由节点（VER-011-04）：展示本问句的判别来源（快路径 / Agent）
    intent_names = {"commitment-tracking": "承诺追踪", "personal-schedule": "日程查询",
                    "out-of-scope": "范围外", "unrouted": "未决断"}
    if route_events:
        e = route_events[0]
        if e["backend"] == "fallback":
            ir_node = {"id": "IR", "title": "意图路由", "status": "warn",
                       "facts": ["LLM 不可用，已回退规则快路径"]}
        else:
            ir_facts = [f"Agent 判别：{intent_names.get(e['intent'], e['intent'])}",
                        f"实体槽位：{e['entity'] or '—'}"]
            if e.get("time_range"):
                ir_facts.append(f"时间口径：{e['time_range']}")
            ir_node = {"id": "IR", "title": "意图路由", "status": "ok",
                       "facts": ir_facts}
    elif answer.kind == STATUS_DEEP:
        ir_node = {"id": "IR", "title": "意图路由", "status": "ok",
                   "facts": ["规则快路径命中（探针）"]}
    elif answer.matched_word:
        ir_node = {"id": "IR", "title": "意图路由", "status": "ok",
                   "facts": ["规则快路径命中（单跳词表）"]}
    else:
        ir_node = {"id": "IR", "title": "意图路由", "status": "na",
                   "facts": ["未配置意图路由；按规格范围外处理"]}

    if answer.kind == STATUS_DEEP:
        nodes.append({"id": "N0", "title": "模板匹配", "status": "ok",
                      "facts": [f"命中深搜模板 {answer.matched_template}"]})
        nodes.append(ir_node)

        facts1: list[str] = []
        if queries:
            h1 = queries[0]
            facts1.append(f"检索 [{h1['domains']}] → "
                          + ("不可达" if h1["degraded"] else f"{h1['count']} 条"))
        r1 = next((r for r in receipts if r["hop_id"] == "HOP-1"), None)
        if r1:
            facts1.append(f"预算 {r1['tokens']} tokens")
        if cache_hits:
            facts1.append(f"查询缓存命中 {cache_hits} 次")
        hop1_degraded = answer.status == "degraded" and any("不可达" in g for g in answer.gaps)
        nodes.append({"id": "HOP-1", "title": "HOP-1 会议/邮件检索",
                      "status": "degraded" if hop1_degraded else "ok", "facts": facts1})

        facts2: list[str] = []
        backend_names = {"llm": "LLM 提取", "rule-fallback": "规则兜底",
                         "rule": "规则触发词", "none": "空输入"}
        for e in extracts:
            name = backend_names.get(e["backend"], e["backend"])
            facts2.append(f"{name}：{e['segments']} 段 → {e['count']} 条承诺")
        r2 = next((r for r in receipts if r["hop_id"] == "HOP-2"), None)
        if r2:
            facts2.append(f"预算 {r2['tokens']} tokens · {receipt.get('llm_calls', 0)} 次真实调用")
        hop2_warn = any(e.get("fallback_used") for e in extracts)
        nodes.append({"id": "HOP-2", "title": "HOP-2 承诺提取",
                      "status": "warn" if hop2_warn else "ok", "facts": facts2})

        commitments = list(answer.commitments)
        if commitments:
            facts3: list[str] = []
            misses = 0
            for c in commitments:
                status_text = str(c.get("现状", ""))
                if status_text.startswith("⚠"):
                    misses += 1
                    facts3.append(f"{_clip(c.get('承诺', ''))} → 未找到对应待办/消息")
                else:
                    facts3.append(f"{_clip(c.get('承诺', ''))} → {status_text}")
            facts3.append(f"小结：{len(commitments) - misses} 命中 / {misses} 缺失")
            nodes.append({"id": "HOP-3", "title": "HOP-3 待办/消息核对",
                          "status": "warn" if misses else "ok", "facts": facts3})
        else:
            nodes.append({"id": "HOP-3", "title": "HOP-3 待办/消息核对",
                          "status": "ok", "facts": ["无承诺表达，无需核对"]})
    else:
        if answer.matched_word:
            nodes.append({"id": "N0", "title": "模板匹配", "status": "ok",
                          "facts": ["未命中深搜模板 → 单跳委托"]})
            facts1 = [f"命中口径「{answer.matched_word}」→ {len(answer.items)} 条事项"]
            if answer.status == "degraded":
                facts1.append("；".join(answer.gaps) or "数据源不可达")
            nodes.append(ir_node)
            nodes.append({"id": "H1", "title": "单跳规格检索",
                          "status": "ok" if answer.status == "ok" else "degraded",
                          "facts": facts1})
        else:
            nodes.append({"id": "N0", "title": "模板匹配", "status": "ok",
                          "facts": ["未命中深搜模板，也无可答口径"]})
            nodes.append(ir_node)
            nodes.append({"id": "H1", "title": "单跳委托", "status": "na",
                          "facts": ["问题不在规格可答范围"]})

    status = answer.status
    if answer.kind == STATUS_DEEP:
        headline = "深搜完成" if status == "ok" else ("降级可见" if status == "degraded" else "范围外")
        detail = f"预算 {spent}/{cap} tokens"
    elif status == "ok":
        headline, detail = "完整回答", f"返回 {len(answer.items)} 条事项"
    elif status == "degraded":
        headline = "降级可见"
        detail = "；".join(answer.gaps) or "数据源不可达"
    else:
        headline, detail = "范围外", "问题不在本期可答范围（口径由规格登记）"
    for gap in answer.gaps:
        detail = f"{detail}｜缺口：{gap}" if detail else f"缺口：{gap}"
    nodes.append({"id": "VERDICT", "title": "裁决",
                  "status": "ok" if status == "ok" else ("degraded" if status == "degraded" else "na"),
                  "facts": [f"{headline}：{detail}" if detail else headline]})
    return {"nodes": nodes}


def _serialize(preset: str, answer, events: list[dict]) -> dict:
    """DeepSearchAnswer → API 响应。

    commitments 仅在 deep 类回答携带（前端按其是否出现分支渲染），
    单跳/范围外回答不带该键，走事项渲染分支；trace 为增量字段
    （真实执行事件整理出的推理轨迹），供右侧栏分步展示。
    """
    out = {
        "preset_used": preset,
        "question": answer.question,
        "status": answer.status,
        "kind": answer.kind,
        "matched_word": answer.matched_word or "",
        "items": [dict(i) for i in answer.items],
        "gaps": list(answer.gaps),
        "not_answerable_reason": answer.not_answerable_reason,
        "trace": _build_trace(answer, events),
    }
    if answer.kind == STATUS_DEEP:
        out["matched_template"] = answer.matched_template or ""
        out["commitments"] = list(answer.commitments)
        out["budget_receipt"] = answer.budget_receipt
    elif answer.budget_receipt:
        # 非深搜回答携带意图路由成本收据（评审 M5：范围外/委托路径成本可见）
        out["budget_receipt"] = answer.budget_receipt
    return out


class ConceptRequestHandler(BaseHTTPRequestHandler):
    def log_message(self, fmt: str, *args) -> None:
        pass

    def _send(self, payload: dict | bytes, content_type: str = "application/json") -> None:
        body = payload if isinstance(payload, bytes) else json.dumps(
            payload, ensure_ascii=False, sort_keys=True
        ).encode("utf-8")
        code = 200 if not isinstance(payload, dict) else payload.get("_code", 200)
        self.send_response(code)
        self.send_header("Content-Type", f"{content_type}; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def handle_get(self) -> None:
        request_path = urlsplit(self.path).path
        if request_path in ("/", "/index.html"):
            self._send((Path(__file__).parent / "index.html").read_bytes(), "text/html")
        elif request_path in ("/joint-review", "/joint-review.html"):
            self._send(
                (Path(__file__).parent / "joint-review.html").read_bytes(),
                "text/html",
            )
        elif request_path == "/joint-review-story.js":
            self._send(
                (Path(__file__).parent / "joint-review-story.js").read_bytes(),
                "text/javascript",
            )
        elif request_path == "/favicon.ico":
            self._send(b"", "image/x-icon")
        elif request_path == "/news":
            self._send((Path(__file__).parent / "news.html").read_bytes(), "text/html")
        elif request_path.startswith("/news/"):
            news_id = request_path[len("/news/"):].strip("/")
            item = _NEWS_SOURCE.get(news_id) if news_id else None
            if item is None:
                self.send_error(404)
                return
            self._send(_render_article_page(item, _NEWS_SOURCE).encode("utf-8"),
                       "text/html")
        elif request_path == "/api/meta":
            self._send(META)
        elif request_path == "/api/data":
            self._send(DATA_PLANE)
        elif request_path == "/api/news":
            self._send({"items": _NEWS_SOURCE.list_all(),
                        "columns": list(COLUMNS)})
        elif request_path == "/api/knowledge-build":
            try:
                self._send(load_trace())
            except TraceError:
                self._send({"_code": 503, "error": "知识构建演示数据暂时不可用"})
        elif request_path == "/api/joint-review-story":
            try:
                self._send(load_story())
            except StoryError:
                self._send({"_code": 503, "error": "联创故事演示数据暂时不可用"})
        elif request_path.startswith("/api/news/search"):
            from urllib.parse import parse_qs, urlparse

            query = parse_qs(urlparse(self.path).query).get("q", [""])[0]
            hits = _NEWS_SOURCE.search(query)
            self._send({"keyword": query, "count": len(hits), "items": hits})
        else:
            self.send_error(404)

    def handle_post(self) -> None:
        request_path = urlsplit(self.path).path
        if request_path not in ("/api/ask", "/api/knowledge-probe"):
            self.send_error(404)
            return
        length = int(self.headers.get("Content-Length", 0) or 0)
        raw = self.rfile.read(length) if length > 0 else b""
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            try:
                text = raw.decode("gbk")
            except UnicodeDecodeError:
                text = ""
        try:
            body = json.loads(text or "{}")
            question = str(body.get("question", "")).strip()
            preset = str(body.get("preset") or "normal")
            history = _sanitize_history(body.get("history"))
        except json.JSONDecodeError as exc:
            error = (
                "请求体不是合法 JSON"
                if request_path == "/api/knowledge-probe"
                else f"请求体不是合法 JSON：{exc}"
            )
            self._send({"_code": 400, "error": error})
            return
        if not question:
            self._send({"_code": 400, "error": "question 不能为空"})
            return

        if request_path == "/api/knowledge-probe":
            try:
                self._send(run_probe(question))
            except TraceError:
                self._send({"_code": 503, "error": "知识检索演示暂时不可用"})
            return

        entry = AGENTS.get(preset)
        if entry is None:
            self._send({"_code": 400, "error": f"未知 preset：{preset}"})
            return
        events = entry["events"]
        events.clear()  # 事件流只反映本次请求的真实执行

        try:
            if _AGENT_CORE is not None:
                if preset == "outage":
                    # 断连演练（R4 可验证后置条件）：不经 LLM 自由文本，
                    # answer 恒为固定不可达说明，零虚构可能
                    out = {
                        "preset_used": preset,
                        "question": question,
                        "kind": "agent",
                        "status": "degraded",
                        "answer": OUTAGE_AGENT_ANSWER,
                        "steps": [],
                    }
                else:
                    # Agent 模式（FEAT-012）：ReAct 循环自主调用工具；
                    # FEAT-013：携带清洗后的多轮历史支持连续追问
                    agent_response = _AGENT_CORE.run(question, history=history)
                    out = {
                        "preset_used": preset,
                        "question": question,
                        "kind": "agent",
                        "status": "ok",
                        "answer": agent_response.answer,
                        "steps": [{"tool": s.tool, "args": s.args_json,
                                   "result": s.result_snippet}
                                  for s in agent_response.steps],
                    }
            else:
                out = _serialize(preset, entry["agent"].answer(question), events)
        except Exception as exc:
            self._send({"_code": 500, "error": f"内部错误：{exc}"})
            return
        self._send(out)


# BaseHTTPRequestHandler dispatches HTTP verbs through these standard names.
ConceptRequestHandler.do_GET = ConceptRequestHandler.handle_get
ConceptRequestHandler.do_POST = ConceptRequestHandler.handle_post


def main() -> int:
    port = PORT_DEFAULT
    if len(sys.argv) > 1:
        port = int(sys.argv[1])
    server = ThreadingHTTPServer(("127.0.0.1", port), ConceptRequestHandler)
    _LOG.info("概念机已启动：http://127.0.0.1:%d （Ctrl+C 停止）", port)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        _LOG.info("已停止。")
    return 0


if __name__ == "__main__":
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    raise SystemExit(main())
