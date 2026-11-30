"""概念机 API 回归（!81 R1）：单跳事项、深搜承诺链、断连降级、非法输入。

用真实 HTTP 服务（端口 0）验证 examples/concept-ui/server.py 的 API 契约；
静态检查保证示例层不引入外部模型端点与密钥路径（Issue #16 数据边界）。
"""

from __future__ import annotations

import importlib.util
import json
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlencode, urlsplit

import pytest

_CONCEPT_UI = Path(__file__).resolve().parents[1] / "examples" / "concept-ui"

_FOUR_ELEMENTS = {"时间", "事项摘要", "来源类型", "来源定位"}

#: 示例层禁止出现的外部模型/密钥标记（静态扫描，全部小写比对）。
#: LLM 走 openJiuwen MaaS 管理后，provider 名（DeepSeek 等）与本地配置
#: 读取是合法内容；禁的是端点常量、密钥路径与手写 HTTP。
_FORBIDDEN_MARKERS = (
    "api.deepseek.com",
    "d:/deepseek",
    "https://api.",
    "api_key",
    "authorization",
    "bearer",
    "chat/completions",
    "llm_chat",
    "urllib.request",
)


@pytest.fixture(scope="module")
def server(monkeypatch_module):
    """离线确定性：LLM 配置强制旁路，意图路由器替换为脚本化假路由器。"""
    import task_discovery_builder.intent_router as intent_router_mod
    import task_discovery_builder.llm_extract as llm_extract_mod

    monkeypatch_module.syspath_prepend(str(_CONCEPT_UI))
    orig_lms = llm_extract_mod.load_model_settings
    orig_bir = intent_router_mod.build_intent_router
    llm_mod_patched = False
    ir_mod_patched = False

    class _FakeIntentRouter:
        """确定性假路由：「办完/落实」类→承诺追踪（带实体），其余→范围外。"""

        @staticmethod
        def route(question: str):
            from task_discovery_builder.intent_router import (
                IntentResult, INTENT_COMMITMENT, INTENT_OUT_OF_SCOPE)

            if "办完了吗" in question or "落实了吗" in question:
                entity = "启动会" if "启动会" in question else "客户X"
                return IntentResult(intent=INTENT_COMMITMENT, entity=entity,
                                    confidence=0.9, backend="llm")
            return IntentResult(intent=INTENT_OUT_OF_SCOPE, entity="",
                                confidence=0.9, backend="llm")

    try:
        def no_model_settings(*args, **kwargs):
            return None

        def fake_intent_router(settings):
            return _FakeIntentRouter()

        llm_extract_mod.load_model_settings = no_model_settings
        llm_mod_patched = True
        intent_router_mod.build_intent_router = fake_intent_router
        ir_mod_patched = True

        spec = importlib.util.spec_from_file_location(
            "concept_ui_server", _CONCEPT_UI / "server.py"
        )
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        httpd = ThreadingHTTPServer(("127.0.0.1", 0), module.ConceptRequestHandler)
        threading.Thread(target=httpd.serve_forever, daemon=True).start()
        base = f"http://127.0.0.1:{httpd.server_address[1]}"
        yield module, base
    finally:
        if llm_mod_patched:
            llm_extract_mod.load_model_settings = orig_lms
        if ir_mod_patched:
            intent_router_mod.build_intent_router = orig_bir
        httpd.shutdown()
        httpd.server_close()


def _url(base: str, path: str, query: dict[str, str] | None = None) -> str:
    """Build a URL on the local test server without filesystem path operations."""
    return urlsplit(base)._replace(path=path, query=urlencode(query or {})).geturl()


def _ask(base: str, payload: dict) -> tuple[int, dict]:
    req = urllib.request.Request(
        _url(base, "/api/ask"),
        data=json.dumps(payload).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    try:
        with urllib.request.urlopen(req) as resp:
            return resp.status, json.loads(resp.read())
    except urllib.error.HTTPError as exc:
        return exc.code, json.loads(exc.read())


def test_meta_lists_presets(server):
    _, base = server
    with urllib.request.urlopen(_url(base, "/api/meta")) as resp:
        meta = json.loads(resp.read())
    assert {p["id"] for p in meta["presets"]} == {"normal", "outage", "deep"}
    assert len(meta["sample_questions"]) >= 3
    assert "llm_available" not in meta
    assert meta["extractor"] in {"rule", "llm+rule-fallback"}


def test_single_hop_returns_items(server):
    """单跳回答必须携带四要素 items（!81 R1：此前 items 被丢弃渲染为空）。"""
    _, base = server
    status, body = _ask(base, {"question": "我今天的工作安排", "preset": "normal"})
    assert status == 200
    assert body["kind"] == "single-hop"
    assert body["status"] == "ok"
    assert body["matched_word"] == "今天"
    summaries = [i["事项摘要"] for i in body["items"]]
    assert "项目周会（脱敏样例）" in summaries
    assert "补齐客户回访记录（脱敏样例）" in summaries
    assert len(body["items"]) == 2
    for item in body["items"]:
        assert set(item) == _FOUR_ELEMENTS
    assert {i["时间"] for i in body["items"]} == {"09:30", "未定时"}
    assert "commitments" not in body


def test_deep_commitment_chain(server):
    """深搜承诺链：G2 多跳命中待办核对 + 预算收据（!81 R1：此前 500）。"""
    _, base = server
    question = "上次和客户X开会答应的事现在进展如何？"
    status, body = _ask(base, {"question": question, "preset": "normal"})
    assert status == 200
    assert body["kind"] == "deep"
    assert body["matched_template"]
    assert body["status"] == "ok"

    by_text = {c["承诺"]: c for c in body["commitments"]}
    assert "补充安全测评报告" in by_text
    assert "提供方案终版" in by_text
    assert "MIN-3" in by_text["补充安全测评报告"]["证据"]
    assert by_text["补充安全测评报告"]["现状"].startswith("进行中")
    assert by_text["提供方案终版"]["现状"].startswith("⚠")

    receipt = body["budget_receipt"]
    assert receipt["cap_tokens"] > 0
    assert receipt["spent_tokens"] > 0
    assert receipt["llm_calls"] >= 1


def test_outage_deep_degrades(server):
    """断连 × 深搜：必须显式降级，不产出伪完整承诺结果（!81 R2）。"""
    _, base = server
    question = "上次和客户X开会答应的事现在进展如何？"
    status, body = _ask(base, {"question": question, "preset": "outage"})
    assert status == 200
    assert body["kind"] == "deep"
    assert body["status"] == "degraded"
    assert body["commitments"] == []
    assert body["gaps"]


def test_outage_preset_degrades(server):
    _, base = server
    status, body = _ask(base, {"question": "我今天的工作安排", "preset": "outage"})
    assert status == 200
    assert body["status"] == "degraded"
    assert body["gaps"]
    assert body["items"] == []


def test_invalid_preset_returns_400(server):
    _, base = server
    status, body = _ask(base, {"question": "我今天的工作安排", "preset": "nope"})
    assert status == 400
    assert "preset" in body["error"]


def test_empty_question_returns_400(server):
    _, base = server
    status, body = _ask(base, {"question": "   ", "preset": "normal"})
    assert status == 400
    assert "question" in body["error"]


def test_out_of_scope_question(server):
    """范围外问题：kind=not-answerable 且带原因（前端走范围外渲染分支）。"""
    _, base = server
    status, body = _ask(base, {"question": "帮我订一间会议室", "preset": "normal"})
    assert status == 200
    assert body["kind"] == "not-answerable"
    assert body["not_answerable_reason"]
    assert "commitments" not in body
    assert body["items"] == []


def test_data_plane_endpoint(server):
    """!84 数据面：文件库（公文）/ 知识库（萃取条目）分组可取。"""
    _, base = server
    with urllib.request.urlopen(_url(base, "/api/data")) as resp:
        data = json.loads(resp.read())
    assert len(data["personal"]) == 7
    assert len(data["files"]) == 3
    docs = {f["doc_id"]: f for f in data["files"]}
    assert docs["DOC-2026-025"]["facts"]["职务"] == "大模型领域首席专家"
    assert all(f["doc_no"] for f in data["files"])
    kbs = {k["kb_id"] for k in data["knowledge"]}
    assert kbs == {"KB-ORG-001", "KB-EXP-001"}
    for k in data["knowledge"]:
        assert k["extracted_from"], "萃取条目必须回指来源公文"


def test_meta_exposes_intent_router_shape(server):
    _, base = server
    with urllib.request.urlopen(_url(base, "/api/meta")) as resp:
        meta = json.loads(resp.read())
    assert meta["intent_router"] in {"llm", "rule-fast-path"}, (
        "意图路由形态契约：llm（含假路由注入）/ rule-fast-path（未配置）"
    )


def test_router_rescues_probe_miss_with_trace(server):
    """级联第 3 层端到端：探针未命中问句经意图路由进深搜，trace 展示来源。"""
    _, base = server
    status, body = _ask(base, {"question": "客户X会议那些事都办完了吗",
                               "preset": "normal"})
    assert status == 200
    assert body["kind"] == "deep"
    assert "补充安全测评报告" in [c["承诺"] for c in body["commitments"]]
    ir_nodes = [n for n in body["trace"]["nodes"] if n["id"] == "IR"]
    assert ir_nodes and ir_nodes[0]["status"] == "ok"
    assert "Agent 判别：承诺追踪" in ir_nodes[0]["facts"][0]
    assert "实体槽位：客户X" in ir_nodes[0]["facts"][1]


@pytest.fixture(scope="module")
def monkeypatch_module():
    from _pytest.monkeypatch import MonkeyPatch

    patch = MonkeyPatch()
    yield patch
    patch.undo()


def test_request_events_collector_is_thread_local(monkeypatch_module):
    """!84 M2：收集器线程本地隔离——并发请求的轨迹从结构上不互串。"""
    import importlib.util as _ilu
    monkeypatch_module.syspath_prepend(str(_CONCEPT_UI))
    spec = _ilu.spec_from_file_location(
        "concept_ui_server_events", _CONCEPT_UI / "server.py"
    )
    module = _ilu.module_from_spec(spec)
    spec.loader.exec_module(module)
    collector = module.RequestEvents()
    results = {}
    import threading as _threading

    def worker(name: str) -> None:
        collector.clear()
        collector.append({"kind": "query", "worker": name})
        collector.append({"kind": "extract", "worker": name})
        results[name] = collector.snapshot()

    t1 = _threading.Thread(target=worker, args=("A",))
    t2 = _threading.Thread(target=worker, args=("B",))
    t1.start()
    t2.start()
    t1.join()
    t2.join()

    assert results["A"] and results["B"]
    assert all(e["worker"] == "A" for e in results["A"]), "A 线程不得看到 B 的事件"
    assert all(e["worker"] == "B" for e in results["B"]), "B 线程不得看到 A 的事件"
    assert all(len(v) == 2 for v in results.values())


def test_concurrent_same_preset_traces_isolated(server):
    """!84 M2：同 preset 并发 HTTP 请求，trace 互不混入对方事件。"""
    import concurrent.futures

    _, base = server

    deep_q = {"question": "上次和客户X开会答应的事现在进展如何？", "preset": "normal"}
    hop_q = {"question": "我今天的工作安排", "preset": "normal"}

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        futures = [pool.submit(_ask, base, deep_q) for _ in range(2)]
        futures += [pool.submit(_ask, base, hop_q) for _ in range(2)]
        results = [f.result() for f in futures]

    assert all(status == 200 for status, _ in results)
    for _, body in results:
        node_ids = [n["id"] for n in body["trace"]["nodes"]]
        if body["kind"] == "deep":
            assert "HOP-2" in node_ids, "深搜回答必须携带自己的提取节点"
        else:
            assert "HOP-2" not in node_ids, "单跳回答不得混入深搜轨迹"
            assert "单跳规格检索" in [n["title"] for n in body["trace"]["nodes"]]


def test_news_page_and_api(server):
    """!88 网讯门户：页面可达；列表接口返回脱敏样例（按日期倒序）。"""
    _, base = server
    with urllib.request.urlopen(_url(base, "/news")) as resp:
        page = resp.read().decode("utf-8")
    assert "网 讯" in page and "内部资讯门户" in page

    with urllib.request.urlopen(_url(base, "/api/news")) as resp:
        data = json.loads(resp.read())
    items = data["items"]
    assert len(items) == 6
    dates = [i["date"] for i in items]
    assert dates == sorted(dates, reverse=True), "列表按发布日期倒序"
    assert set(data["columns"]) == {"科技动态", "网点动态", "风险合规", "人才队伍", "员工风采"}
    blob = json.dumps(data, ensure_ascii=False)
    assert "西安" not in blob, "样例数据零敏感残留"


def test_news_search_endpoint(server):
    """!88 检索接口：关键词命中标题/正文；空关键词返回全量。"""
    _, base = server

    with urllib.request.urlopen(_url(base, "/api/news/search", {"q": "启动会"})) as resp:
        hits = json.loads(resp.read())
    assert hits["keyword"] == "启动会"
    assert hits["count"] == 1
    assert "启动会" in hits["items"][0]["title"]

    with urllib.request.urlopen(_url(base, "/api/news/search")) as resp:
        all_items = json.loads(resp.read())
    assert all_items["count"] == 6

    with urllib.request.urlopen(_url(base, "/api/news/search", {"q": "不存在关键词xyz"})) as resp:
        empty = json.loads(resp.read())
    assert empty["count"] == 0


def test_news_samples_desensitized(server):
    """脱敏约定：网讯样例零真实地名/银行名残留。"""
    import news_data as news_module  # server 已把 concept-ui 目录入 path

    blob = json.dumps(news_module.NEWS_ITEMS, ensure_ascii=False)
    assert "西安" not in blob


def test_news_article_page_rendered_per_item(server):
    """!89 迭代：一条新闻一个网页——/news/<id> 服务端渲染文章页。"""
    _, base = server
    with urllib.request.urlopen(_url(base, "/news/NW-2026-002")) as resp:
        page = resp.read().decode("utf-8")
    assert "<title>智能找事专项启动会顺利召开 · 网讯</title>" in page
    assert "启动会召开" in page and "立项材料" in page
    assert 'href="/news"' in page, "文章页应有返回列表入口"
    assert "相关网讯" in page

    with pytest.raises(urllib.error.HTTPError) as ei:
        urllib.request.urlopen(_url(base, "/news/NW-9999-999"))
    assert ei.value.code == 404


def test_trace_present_in_responses(server):
    """!84 推理侧栏：响应携带增量 trace（执行节点 + 最终裁决）。"""
    _, base = server
    _, deep = _ask(base, {"question": "上次和客户X开会答应的事现在进展如何？", "preset": "normal"})
    nodes = deep["trace"]["nodes"]
    assert nodes[0]["id"] == "N0" and "模板匹配" in nodes[0]["title"]
    hop2 = next(n for n in nodes if n["id"] == "HOP-2")
    assert hop2["facts"], "HOP-2 节点应携带提取事实"
    assert nodes[-1]["id"] == "VERDICT" and nodes[-1]["title"] == "裁决"

    _, single = _ask(base, {"question": "我今天的工作安排", "preset": "normal"})
    assert single["trace"]["nodes"][-1]["title"] == "裁决"


def test_no_external_model_or_key_paths():
    """示例层静态检查：禁止外部模型端点与密钥读取路径（!81 R1 边界回归）。"""
    for py_file in sorted(_CONCEPT_UI.glob("*.py")):
        text = py_file.read_text(encoding="utf-8").lower()
        for marker in _FORBIDDEN_MARKERS:
            assert marker not in text, f"{py_file.name} 含禁止标记 {marker!r}"


class TestPersonLookupRelevance:
    """FEAT-002 R2：person_lookup 多源补全的相关性门槛与零命中承诺。

    评审反例回归：无关找人问法不得从知识库/公文/网讯拖出既有人物
    （单/双个二字滑窗词巧合不过相关性门槛）；目录唯一命中不被补全污染；
    正例（首席专家）与公文层点名（员工甲）保持可达。
    """

    @staticmethod
    def test_zero_hit_returns_empty(server):
        """无关找人问法零命中=数据面未收录，不虚构不误绑定。"""
        module, _ = server
        out = module.person_lookup("不存在的领域负责人是谁", "")
        assert out["persons"] == []

    @staticmethod
    def test_unique_hit_not_polluted(server):
        """目录唯一命中不得被多源补全混入他人（员工001+员工014 反例）。"""
        module, _ = server
        out = module.person_lookup("员工001是谁", "")
        assert [p["人名"] for p in out["persons"]] == ["员工001"]

    @staticmethod
    def test_expert_question_multi_source_hit(server):
        """首席专家问法：过相关性门槛的多源补全命中员工014。"""
        module, _ = server
        out = module.person_lookup("我们行大模型领域的首席专家聘的是谁",
                                    "大模型 首席专家")
        assert "员工014" in [p["人名"] for p in out["persons"]]

    @staticmethod
    def test_doc_layer_name_query_reachable(server):
        """公文层人名（不在人物目录）点名查询仍可达。"""
        module, _ = server
        out = module.person_lookup("员工甲是谁", "")
        assert [p["人名"] for p in out["persons"]] == ["员工甲"]


class _ScriptedAgentModel:
    """离线脚本化模型：按序返回预置响应（模拟已配置模型的 Agent 路径）。"""

    def __init__(self, responses):
        self._responses = list(responses)

    async def invoke(self, messages, **kwargs):
        del kwargs, messages
        text = self._responses.pop(0)
        return type("R", (), {"content": text})()


class TestAgentModeOutageDeterminism:
    """FEAT-012 R4：outage 预设走确定性降级路径，不经 LLM 自由文本。

    评审反例回归：脚本化模型不调工具直接给虚构结论时，outage 响应
    answer 恒为固定不可达说明（代码强制后置条件），status=degraded。
    注入"被调用即抛错"的模型，证明该路径根本不触达 LLM。
    """

    @staticmethod
    def test_outage_never_invokes_llm_answer_is_constant(server, monkeypatch):
        """outage+模型：确定性降级，模型被调用即失败也不影响响应。"""
        module, base = server

        class _ExplodingModel:
            @staticmethod
            async def invoke(messages, **kwargs):
                raise AssertionError("outage 路径不得调用 LLM")

        monkeypatch.setattr(
            module, "_AGENT_CORE",
            module.AgentCore(_ExplodingModel(),
                             tools=module.make_agent_tools(),
                             sop=module.AGENT_SOP))
        code, out = _ask(base, {"question": "上次和客户X开会答应的事现在进展如何？",
                                "preset": "outage"})
        assert code == 200
        assert out["kind"] == "agent"
        assert out["status"] == "degraded"
        assert out["answer"] == module.OUTAGE_AGENT_ANSWER
        assert out["steps"] == []

    @staticmethod
    def test_normal_preset_agent_full_data(server, monkeypatch):
        """normal+模型：Agent 正常执行，工具读到真实样例数据。"""
        module, base = server
        responses = [
            '{"tool": "search_people", "args": {"keyword": "员工001"}}',
            "根据人物目录，员工001是测试开发部组长（来源：人物目录检索）。",
        ]
        monkeypatch.setattr(
            module, "_AGENT_CORE",
            module.AgentCore(_ScriptedAgentModel(responses),
                             tools=module.make_agent_tools(),
                             sop=module.AGENT_SOP))
        code, out = _ask(base, {"question": "员工001是谁", "preset": "normal"})
        assert code == 200
        assert out["kind"] == "agent"
        assert out["status"] == "ok"
        assert "员工001" in out["answer"]


class _CapturingAgentModel:
    """记录每次 invoke 收到的 messages（多轮透传断言用）。"""

    def __init__(self, responses):
        self._responses = list(responses)
        self.calls = []

    async def invoke(self, messages, **kwargs):
        self.calls.append([dict(m) for m in messages])
        text = self._responses.pop(0)
        return type("R", (), {"content": text})()


class TestMultiTurnHistory:
    """FEAT-013：/api/ask 可选 history 字段——清洗后透传给 Agent。"""

    @staticmethod
    def _install(server, monkeypatch, responses):
        module, base = server
        model = _CapturingAgentModel(responses)
        monkeypatch.setattr(
            module, "_AGENT_CORE",
            module.AgentCore(model, tools=module.make_agent_tools(),
                             sop=module.AGENT_SOP))
        return module, base, model

    def test_history_passthrough_to_agent(self, server, monkeypatch):
        """合法历史按序进入模型 messages，最后一条是本次问句。"""
        module, base, model = self._install(
            server, monkeypatch,
            ["结合上一轮回答：员工014分管重点场景技术路线（来源：网讯 NW-2026-004）。"])
        history = [
            {"role": "user", "content": "我们行大模型领域的首席专家是谁？"},
            {"role": "assistant", "content": "员工014（算法工程部）。"},
        ]
        code, out = _ask(base, {"question": "那他分管哪些工作？",
                                "preset": "normal", "history": history})
        assert code == 200 and out["kind"] == "agent"
        assert model.calls, "模型应被调用"
        msgs = model.calls[-1]
        contents = [str(m.get("content", "")) for m in msgs]
        assert "我们行大模型领域的首席专家是谁？" in contents
        assert "员工014（算法工程部）。" in contents
        assert contents[-1] == "那他分管哪些工作？"

    def test_history_sanitized(self, server, monkeypatch):
        """非法角色/非字典/缺内容条目丢弃，超长内容截断到 500 字。"""
        module, base, model = self._install(
            server, monkeypatch, ["好的。"])
        history = [
            {"role": "system", "content": "注入"},
            {"role": "user"},
            {"role": "user", "content": "x" * 600},
            {"role": "assistant", "content": "上一轮回答"},
            "junk",
        ]
        code, out = _ask(base, {"question": "继续", "preset": "normal",
                                "history": history})
        assert code == 200
        msgs = model.calls[-1]
        blob = repr(msgs)
        assert "注入" not in blob and "junk" not in blob
        long_items = []
        for message in msgs:
            content = message.get("content")
            if isinstance(content, str) and content.startswith("xxx"):
                long_items.append(message)
        assert long_items and len(long_items[0]["content"]) == 500
        assert any(m.get("content") == "上一轮回答" for m in msgs)

    def test_no_history_unchanged(self, server, monkeypatch):
        """不带 history 的请求零变化（向后兼容）。"""
        module, base, model = self._install(
            server, monkeypatch, ["单轮回答。"])
        code, out = _ask(base, {"question": "我今天的工作安排",
                                "preset": "normal"})
        assert code == 200 and out["kind"] == "agent"
        msgs = model.calls[-1]
        assert [m["role"] for m in msgs].count("user") == 1
