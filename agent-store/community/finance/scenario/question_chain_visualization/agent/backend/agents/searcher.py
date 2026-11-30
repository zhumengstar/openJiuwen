"""搜索 Agent —— 执行网页搜索并提取内容（增强版：多引擎 + 代理 + 并行 + 超时）"""
import asyncio
import logging
import os
import re
import time
from dataclasses import dataclass
from typing import Callable, Optional
from urllib.parse import urlparse

from config import config
from utils.openjiuwen_llm import call_llm, LLMOptions
from utils.prompt_loader import load_prompt

logger = logging.getLogger(__name__)

# 从环境变量读取代理设置
HTTP_PROXY = os.getenv('HTTP_PROXY') or os.getenv('http_proxy')
HTTPS_PROXY = os.getenv('HTTPS_PROXY') or os.getenv('https_proxy')
PROXY = HTTP_PROXY or HTTPS_PROXY
if PROXY:
    logger.info(f'[search] 使用代理: {PROXY}')

if config['TAVILY_API_KEY']:
    logger.info('[search] Tavily API Key 已配置，将优先使用 Tavily 搜索')


@dataclass
class SearchOptions:
    """搜索控制参数封装"""
    tavily_disabled: bool = False
    on_tavily_key_error: Callable = None
    ddg_disabled: bool = True
    on_ddg_error: Callable = None
    search_scope: str = 'web'


# 模拟真实浏览器的请求头
BROWSER_HEADERS = {
    'User-Agent': (
        'Mozilla/5.0 (Windows NT 10.0; Win64; x64) '
        'AppleWebKit/537.36 (KHTML, like Gecko) '
        'Chrome/120.0.0.0 Safari/537.36'
    ),
    'Accept': (
        'text/html,application/xhtml+xml,application/xml;'
        'q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8'
    ),
    'Accept-Language': 'zh-CN,zh;q=0.9,en;q=0.8',
    'Accept-Encoding': 'gzip, deflate, br',
    'DNT': '1',
    'Connection': 'keep-alive',
    'Upgrade-Insecure-Requests': '1'
}

# 可信域名后缀列表（用于搜索结果质量评分）
TRUSTED_DOMAIN_SUFFIXES = {
    'edu',
    'gov',
    'gov.cn',
    'org',
    'arxiv.org',
    'github.com',
    'wikipedia.org'
}

# 单个搜索引擎最大等待时间（秒），避免 DDG 等不可达引擎拖慢整体
ENGINE_TIMEOUT = 30.0  # Tavily advanced 模式需要 15-25s，预留足够时间

# Tavily 优先策略超时
TAVILY_FIRST_TIMEOUT = 20.0  # Tavily 优先阶段（basic 15s + 余量）
BING_TIMEOUT = 10.0          # Bing 补充阶段

SEARCH_SCOPES = {'web', 'academic', 'news'}
ACADEMIC_DOMAINS = (
    'arxiv.org',
    'pubmed.ncbi.nlm.nih.gov',
    'doi.org',
    'semanticscholar.org',
    'scholar.google.com',
)
BING_WEB_SELECTORS = ('.b_algo', '.srchsa', 'li.b_algo')
BING_NEWS_SELECTORS = ('.news-card', '.newsitem', '.card-with-cluster', '.b_algo')

# Bing 错误计数与自动禁用（模块级状态）
_BING_ERROR_COUNT = 0
_BING_DISABLED_UNTIL = 0.0
_BING_DISABLE_THRESHOLD = 3
_BING_DISABLE_DURATION = 3600  # 禁用 1 小时


def _is_bing_disabled() -> bool:
    """检查 Bing 是否因连续失败被临时禁用。"""
    return time.time() < _BING_DISABLED_UNTIL


def _record_bing_error() -> bool:
    """记录一次 Bing 错误，达到阈值后临时禁用。返回是否触发禁用。"""
    global _BING_ERROR_COUNT, _BING_DISABLED_UNTIL
    _BING_ERROR_COUNT += 1
    if _BING_ERROR_COUNT >= _BING_DISABLE_THRESHOLD:
        _BING_DISABLED_UNTIL = time.time() + _BING_DISABLE_DURATION
        logger.warning(
            f'[search] Bing 连续失败 {_BING_ERROR_COUNT} 次，临时禁用 {_BING_DISABLE_DURATION // 3600} 小时'
        )
        return True
    return False


def _reset_bing_error():
    """Bing 成功时重置错误计数。"""
    global _BING_ERROR_COUNT
    _BING_ERROR_COUNT = 0


def _get_httpx_client(timeout: float = 30.0, connect_timeout: float = 10.0):
    """创建带代理的 httpx 客户端（细粒度超时：连接10s + 总体30s）"""
    import httpx
    kwargs = {
        'timeout': httpx.Timeout(timeout, connect=connect_timeout),
        'follow_redirects': True,
        'headers': BROWSER_HEADERS
    }
    if PROXY:
        kwargs['proxy'] = PROXY
    return httpx.AsyncClient(**kwargs)


def _extract_domain(url: str) -> str:
    """从 URL 中提取域名（去掉 www. 前缀）"""
    try:
        netloc = urlparse(url).netloc.lower()
        if netloc.startswith('www.'):
            netloc = netloc[4:]
        return netloc
    except Exception:
        return ''


def _enhance_query(query: str) -> str:
    """为搜索查询添加上下文关键词，帮助搜索引擎消歧义。

    当查询包含业务/公司研究关键词时，搜索引擎已能理解意图，不做修改。
    当查询包含人物/事件类关键词时，也不做修改，避免干扰。
    否则添加"公司 介绍"帮助搜索引擎将专有名词识别为实体而非普通汉字。
    """
    business_keywords = [
        '布局', '营收', '产品线', '销量', '战略', '竞争', '市场', '业务',
        '公司', '企业', '品牌', '合作', '模式', '融资', '上市',
        '技术', '研发', '数据', '表现', '趋势', '分析', '发展'
    ]
    # 人物/事件类关键词，不应添加"公司 介绍"
    non_business_keywords = ['事件', '人物', '是谁', '签证', '案件', '新闻', '报道']
    if any(kw in query for kw in business_keywords):
        return query
    if any(kw in query for kw in non_business_keywords):
        return query
    return f'{query} 公司 介绍'


def _sanitize_query(query: str) -> str:
    """清洗过长/杂乱的查询，作为 LLM 关键词提取失败时的回退查询。"""
    cleaned = ' '.join(query.split())
    return cleaned[:200]


def _extract_keywords_rule_based(query: str) -> str:
    """基于规则从查询中提取关键词，不依赖 LLM。

    提取策略：
    - 按标点、括号、特殊符号切分查询，降低长句连续匹配带来的噪音。
    - 再按中文常见分隔词（的、与、在、对、从、及、等）二次切分，避免 6 字截断碎片。
    - 对每个片段提取 2-6 字中文词（过长时取前 6 字）。
    - 后处理：去除因截断产生的无意义尾部（如“在完全”→“在”去掉）。
    - 保留 2 字符以上英文/数字专有名词（品牌、年份、车型代码等）。
    - 过滤常见停用词，最终取前 8 个词。
    """
    # 常见停用词：虚词、量词、时间词等
    stopwords = {
        '什么', '多少', '如何', '为什么', '怎么', '哪些', '是否', '一个', '没有', '可以', '进行', '关于',
        '以及', '及其', '或者', '还是', '由于', '因此', '因为', '所以', '但是', '然而', '而且', '并且',
        '各个', '各种', '各项', '各类', '不同', '相关', '有关', '主要', '具体', '详细',
        '能否', '已经', '正在', '将会', '能够', '需要', '必须', '应该', '应当',
        '分别', '各自', '依次', '逐步', '不断', '持续', '大幅', '明显', '显著', '全面', '整体',
        '通过', '根据', '按照', '依据', '随着', '基于', '对于', '至于', '为了', '为着',
        '怎样', '哪个', '谁', '哪', '几', '第', '这一', '其他', '其它',
        '之间', '其中', '之内', '以外', '以上', '以下', '以内',
        '年', '月', '日', '季度', '年度', '期间', '月度', '上半年', '下半年', '全年',
        '是', '的', '了', '着', '被', '将', '把', '由', '向', '还', '也', '就', '仅', '都',
        '但', '不', '未', '无', '非', '共', '各', '本', '该', '此', '其', '之', '或', '和', '与', '及', '等',
        '每', '辆', '台', '个', '项', '次', '种', '些', '元', '亿', '万', '千', '百',
        '完全', '情况', '具体', '表现', '最终', '内部', '任何', '如何', '限制', '合作',
        '建立', '依赖', '已建立', '技术自主', '存在', '审', '批',
        '如', '若', '但', '亦', '尚', '则', '乎', '兮', '尔', '焉', '哉', '欤', '耶', '耳',
        '继续', '不断', '不再', '重新', '开始', '结束', '停止', '放弃', '选择', '决定',
        '产生', '形成', '出现', '发展', '获得', '实现', '导致', '造成', '引起',
        '背后', '背后原因', '其背', '这一事件', '这一过程'
    }

    # 中文分隔词：在实体词之间起连接作用，用于二次切分防止长句截断碎片
    _divider_pattern = re.compile(r'[的与和在从对到向被将由及或是而但中上下前后内外否若如这样]')

    # 尾部需清理的碎片字符（截断后残留的虚词/连词/量词）
    _tail_trim_chars = set('的与和在从对到向被将由及或是而但中上下前后内外了着否表究存归何限续撑级任断供研术技怎一')

    # 头部需清理的碎片字符（二次切分后在词首残留的虚词/连词）
    _head_trim_chars = set('的与和在从对到向被将由及或是而但非若如之其此该则继续一')

    def _clean_tail(term: str) -> str:
        """去除因截断产生的无意义尾部碎片"""
        while len(term) >= 2 and term[-1] in _tail_trim_chars:
            term = term[:-1]
        return term if len(term) >= 2 else ''

    def _clean_head(term: str) -> str:
        """去除因截断产生的无意义头部碎片"""
        while len(term) >= 2 and term[0] in _head_trim_chars:
            term = term[1:]
        return term if len(term) >= 2 else ''

    # 按标点、空格、特殊符号切分（] 放首位表示字面量）
    segments = re.split(r'[]\s\n\r，。！？、；：""''（）()【】[|/]+', query)

    seen = set()
    terms = []

    for seg in segments:
        if not seg:
            continue

        # 提取连续中文子串，按分隔词二次切分后再取 2-6 字
        for run in re.findall(r'[\u4e00-\u9fff]{2,}', seg):
            # 按分隔词切分长中文串，避免长实体词串被整体截断
            sub_parts = _divider_pattern.split(run)
            for part in sub_parts:
                if len(part) < 2:
                    continue
                term = part[:10] if len(part) > 10 else part
                term = _clean_tail(term)
                term = _clean_head(term)
                if term and term not in stopwords and term not in seen:
                    seen.add(term)
                    terms.append(term)

        # 英文/数字专有名词（≥2 字符）：年份、车型代码、品牌英文名等
        for term in re.findall(r'[a-zA-Z0-9]{2,}', seg):
            term = term.strip()
            if term and term not in seen:
                seen.add(term)
                terms.append(term)

    if not terms:
        return _sanitize_query(query)
    return ' '.join(terms[:8])


async def _extract_search_keywords(query: str) -> str:
    """提取搜索关键词：规则优先，LLM 增强，失败回退规则结果。

    规则提取足够充分（≥2 个核心词）时直接返回，避免 LLM 调用延迟和失败。
    否则调用轻量 LLM 优化；LLM 失败时仍回退到规则结果而非原始查询。
    """
    rule_keywords = _extract_keywords_rule_based(query)
    rule_terms = rule_keywords.split()

    # 若规则已提取到 2 个以上核心词，直接复用，降低 LLM 依赖
    if len(rule_terms) >= 2:
        logger.info(f'[search] 规则关键词提取: "{query[:40]}..." → "{rule_keywords}"')
        return rule_keywords

    messages = [
        {'role': 'system', 'content': load_prompt('search_keywords_system')},
        {'role': 'user', 'content': query}
    ]

    for attempt in range(2):
        try:
            keywords = await asyncio.wait_for(
                call_llm(
                    messages,
                    LLMOptions(
                        model_name=config.get('KEYWORD_LLM_MODEL') or config['LLM_MODEL'],
                        temperature=0,
                        timeout=10,
                        max_retries=1,
                        max_tokens=60,
                    ),
                ),
                timeout=12.0,
            )
            keywords = keywords.strip()
            if keywords:
                logger.info(f'[search] LLM 关键词提取: "{query[:40]}..." → "{keywords}"')
                return keywords
        except Exception as e:
            logger.warning(f'[search] 关键词提取第 {attempt + 1} 次失败: {e}')

    logger.warning(f'[search] 关键词提取最终失败，回退到规则结果: {rule_keywords}')
    return rule_keywords


def _score_result(item: dict, query: str) -> float:
    """对单条搜索结果进行质量评分（0-1）"""
    title = (item.get('title') or '').strip()
    snippet = (item.get('snippet') or '').strip()
    url = (item.get('url') or '').strip()

    if not title or not url:
        return 0.0

    score = 0.5

    # 1. 内容长度评分
    content_len = len(snippet)
    if content_len >= 500:
        score += 0.25
    elif content_len >= 300:
        score += 0.15
    elif content_len >= 100:
        score += 0.05
    elif content_len < 40:
        score -= 0.25

    # 2. 标题信息量
    if len(title) >= 15:
        score += 0.1
    elif len(title) < 5:
        score -= 0.1

    # 3. 查询词相关性（简单匹配）
    query_words = [w for w in query.lower().split() if len(w) >= 2]
    if query_words:
        matched = sum(1 for w in query_words if w in title.lower() or w in snippet.lower())
        score += 0.25 * (matched / len(query_words))

    # 4. 域名可信度
    domain = _extract_domain(url)
    if any(domain.endswith(suffix) for suffix in TRUSTED_DOMAIN_SUFFIXES):
        score += 0.15

    return max(0.0, min(1.0, score))


def _merge_and_rank_results(results: list[dict], query: str, max_results: int) -> list[dict]:
    """合并多引擎搜索结果：去重、评分、排序、截断"""
    seen_urls: set[str] = set()
    scored: list[dict] = []
    filtered_count = 0

    for item in results:
        url = (item.get('url') or '').strip()
        title = (item.get('title') or '').strip()
        if not url or url in seen_urls:
            continue
        seen_urls.add(url)

        # 直接丢弃明显无关的百科/影视/游戏等垃圾标题
        if any(p.search(title) for p in _JUNK_TITLE_PATTERNS):
            filtered_count += 1
            continue

        score = _score_result(item, query)
        if score <= 0.15:
            filtered_count += 1
            continue

        item['score'] = score
        scored.append(item)

    scored.sort(key=lambda x: x.get('score', 0), reverse=True)
    final = scored[:max_results]

    # 相关性检测：如果过半数结果与查询主题无关，降级标记
    is_relevant = _check_relevance(final, query)
    if not is_relevant and final:
        logger.warning(
            f'[search] 相关性低: 查询="{query[:50]}...", '
            f'返回 {len(final)} 条结果疑似与主题无关'
        )

    logger.info(
        f'[search] 结果合并: 原始={len(results)}, 去重后={len(seen_urls)}, '
        f'过滤低质量={filtered_count}, 最终返回={len(final)}, 相关={is_relevant}'
    )
    return final


# 明显无关的百科类垃圾标题模式
_JUNK_TITLE_PATTERNS = [
    re.compile(r'（汉语文字）_.{0,8}百科'),
    re.compile(r'（歌曲）_.{0,8}百科'),
    re.compile(r'（\d+年歌曲）_.{0,8}百科'),
    re.compile(r'（字）_.{0,8}百科'),
    re.compile(r'（电影）_.{0,8}百科'),
    re.compile(r'（电视剧）_.{0,8}百科'),
    re.compile(r'（动画片）_.{0,8}百科'),
    re.compile(r'（漫画）_.{0,8}百科'),
    re.compile(r'（小说）_.{0,8}百科'),
    re.compile(r'（游戏）_.{0,8}百科'),
    re.compile(r'（\d+年电影）_.{0,8}百科'),
    re.compile(r'（\d+年电视剧）_.{0,8}百科'),
    # 姓氏百科（如“徐姓_某百科”）
    re.compile(r'姓_.{0,8}百科'),
    re.compile(r'姓从何而来'),
    re.compile(r'姓创造了'),
    # 单字/双字释义百科（如“徐_某百科”）
    re.compile(r'^.{1,2}_.{0,8}百科')
]


def _check_relevance(results: list[dict], query: str) -> bool:
    """检查搜索结果是否与查询主题相关。

    提取查询中的中文核心词（≥3 字）、英文/数字专有名词（≥2 字符），
    按长度降序取前 8 个。过滤明显无关的百科/歌曲等垃圾结果。
    要求至少 30% 的结果包含主题词，或 50% 的结果包含任意核心词。
    """
    if not results:
        return False
    # 提取中文核心词（≥3 字）和英文/数字专有名词（≥2 字符）
    chinese_words = re.findall(r'[\u4e00-\u9fff]{3,}', query)
    english_terms = re.findall(r'[a-zA-Z0-9]{2,}', query)
    all_terms = list(dict.fromkeys(chinese_words + english_terms))
    if not all_terms:
        return True  # 无法提取核心词，跳过检测

    # 按长度降序，长词更具区分性；去重后取前 8 个
    core_terms = sorted(set(all_terms), key=len, reverse=True)[:8]
    topic_term = core_terms[0] if core_terms else ''

    topic_matched = 0
    any_matched = 0
    valid_count = 0
    topic_lower = topic_term.lower()
    for r in results:
        title = r.get('title', '')
        # 过滤垃圾标题
        if any(p.search(title) for p in _JUNK_TITLE_PATTERNS):
            continue
        valid_count += 1
        text = (title + r.get('snippet', '')).lower()
        has_topic = topic_lower in text
        has_any = any(term.lower() in text for term in core_terms)
        if has_topic:
            topic_matched += 1
        if has_any:
            any_matched += 1

    if valid_count == 0:
        return False

    # 严格阈值：30% 包含主题词，或 50% 包含任意核心词
    return topic_matched >= valid_count * 0.3 or any_matched >= valid_count * 0.5


async def _run_search_with_name(name: str, coro) -> tuple[str, list[dict]]:
    """包装搜索协程，统一捕获异常并返回 (引擎名, 结果列表)"""
    try:
        results = await coro
        return name, results or []
    except asyncio.CancelledError:
        logger.debug('[search] %s 被取消', name)
        return name, []
    except Exception as e:
        logger.warning(f'[search] {name} 异常: {type(e).__name__}: {e}')
        return name, []


async def _wait_for_engine(task: asyncio.Task, timeout: float):
    """等待搜索引擎完成；外层取消或超时时都回收内部任务。"""
    try:
        done, _ = await asyncio.wait({task}, timeout=timeout)
        return [await item for item in done]
    finally:
        if not task.done():
            task.cancel()
        await asyncio.gather(task, return_exceptions=True)


def _build_scope_plan(query: str, search_scope: str = 'web') -> dict:
    """按搜索范围生成两个引擎共用的请求计划。"""
    from urllib.parse import quote

    scope = search_scope if search_scope in SEARCH_SCOPES else 'web'
    plan = {
        'scope': scope,
        'tavily_kwargs': {},
        'bing_url': f'https://www.bing.com/search?q={quote(query)}',
        'bing_selectors': BING_WEB_SELECTORS,
    }
    if scope == 'news':
        plan['tavily_kwargs'] = {'topic': 'news'}
        plan['bing_url'] = f'https://www.bing.com/news/search?q={quote(query)}'
        plan['bing_selectors'] = BING_NEWS_SELECTORS
    elif scope == 'academic':
        plan['tavily_kwargs'] = {'include_domains': list(ACADEMIC_DOMAINS)}
        domain_query = ' OR '.join(f'site:{domain}' for domain in ACADEMIC_DOMAINS)
        plan['bing_url'] = f'https://www.bing.com/search?q={quote(f"{query} ({domain_query})")}'
    return plan


async def search_web(
    query: str,
    max_results: int = None,
    options: SearchOptions = None,
) -> list[dict]:
    """Tavily 优先搜索策略：先调 Tavily，结果充足则跳过 Bing，不足再补充。

    - Tavily 返回 ≥60% max_results → 直接返回，跳过 Bing
    - Tavily 失败/不足 → 调用 Bing 补充
    """
    opts = options or SearchOptions()
    if max_results is None:
        max_results = config['SEARCH_RESULTS_PER_QUERY']
    scope = opts.search_scope if opts.search_scope in SEARCH_SCOPES else 'web'
    # 公司消歧仅用于普通网页搜索，避免破坏学术和新闻查询意图
    enhanced_query = query if scope in {'academic', 'news'} else _enhance_query(query)
    start_time = time.time()
    all_results: list[dict] = []
    results_by_engine: dict[str, int] = {}

    # ====== 第一阶段：Tavily 优先 ======
    if config['TAVILY_API_KEY'] and not opts.tavily_disabled:
        task = asyncio.create_task(
            _run_search_with_name(
                'Tavily',
                _try_tavily(enhanced_query, max_results, opts.on_tavily_key_error, scope),
            )
        )
        completed = await _wait_for_engine(task, TAVILY_FIRST_TIMEOUT)
        for name, results in completed:
            try:
                results_by_engine[name] = len(results)
                all_results.extend(results)
            except Exception as e:
                logger.warning(f'[search] 收集 Tavily 结果异常: {e}')

        # Tavily 结果充足（≥60%），跳过 Bing
        if len(all_results) >= max(1, int(max_results * 0.6)):
            final = _merge_and_rank_results(all_results, query, max_results)
            elapsed = time.time() - start_time
            sample_titles = [r.get('title', '')[:30] for r in final[:3]]
            logger.info(
                f'[search] Tavily 优先命中: "{query[:40]}...", '
                f'返回={len(final)}条 (耗时={elapsed:.1f}s), 样本={sample_titles}'
            )
            return final

    # ====== 第二阶段：Bing 补充 ======
    if not _is_bing_disabled():
        task = asyncio.create_task(
            _run_search_with_name('Bing', _try_bing(enhanced_query, max_results, scope))
        )
        completed = await _wait_for_engine(task, BING_TIMEOUT)
        for name, results in completed:
            try:
                results_by_engine[name] = len(results)
                all_results.extend(results)
            except Exception as e:
                logger.warning(f'[search] 收集 Bing 结果异常: {e}')

    # 合并、评分、排序
    final_results = _merge_and_rank_results(all_results, query, max_results)

    elapsed = time.time() - start_time
    sample_titles = [r.get('title', '')[:30] for r in final_results[:3]]
    logger.info(
        f'[search] 查询完成: "{query[:40]}...", 引擎贡献={results_by_engine}, '
        f'返回={len(final_results)}条 (耗时={elapsed:.1f}s), 样本={sample_titles}'
    )
    return final_results


def _handle_tavily_error(e: Exception, on_key_error=None):
    """统一处理 Tavily 错误，触发 key 错误回调并记录日志。"""
    err_msg = str(e).lower()
    is_key_error = any(
        kw in err_msg
        for kw in ['unauthorized', 'api key', 'authentication', 'invalid key', 'forbidden', '401', '403']
    )
    if is_key_error and on_key_error:
        try:
            on_key_error()
        except Exception as e:
            logger.debug('[search] on_key_error 回调执行失败: %s', e)
    logger.warning(f'[search] Tavily 失败: {type(e).__name__}: {e}')


async def _try_tavily(query: str, max_results: int, on_key_error=None, search_scope: str = 'web') -> list[dict]:
    """Tavily AI 搜索引擎（basic 优先，结果不足时 fallback 到 advanced）。

    默认不带 raw_content，避免 advanced 模式返回过大响应体导致超时。
    """
    from tavily import TavilyClient

    loop = asyncio.get_event_loop()
    scope_plan = _build_scope_plan(query, search_scope)

    def _call_tavily(search_depth: str, include_raw: bool):
        # TavilyClient 内部使用 requests 库
        client = TavilyClient(api_key=config['TAVILY_API_KEY'])
        search_kwargs = {
            'query': query,
            'max_results': max_results,
            'search_depth': search_depth,
            'include_answer': False,
            'include_images': False,
            'include_raw_content': include_raw,
            **scope_plan['tavily_kwargs'],
        }
        return client.search(**search_kwargs)

    def _parse_results(response: dict, include_raw: bool) -> list[dict]:
        results = []
        for item in response.get('results', []):
            title = item.get('title', '')
            url = item.get('url', '')
            snippet = item.get('content', '') or item.get('snippet', '')
            if include_raw:
                raw_content = item.get('raw_content', '')
                if raw_content and len(raw_content) > len(snippet):
                    snippet = raw_content
            # 截断避免后续处理过大 snippet
            if snippet:
                snippet = snippet[:2000]
            if url:
                results.append({'title': title, 'url': url, 'snippet': snippet})
        return results

    # 第一次：basic 模式，无 raw_content，15s 超时
    try:
        response = await asyncio.wait_for(
            loop.run_in_executor(None, _call_tavily, 'basic', False),
            timeout=15.0,
        )
        basic_results = _parse_results(response, include_raw=False)
        # 结果充足直接返回，避免 advanced 模式耗时
        if len(basic_results) >= max(1, int(max_results * 0.6)):
            return basic_results
        logger.info(f'[search] Tavily basic 返回 {len(basic_results)} 条，尝试 advanced 补充')
    except asyncio.TimeoutError:
        logger.warning('[search] Tavily basic 超时，尝试 advanced')
    except Exception as scope_error:
        _handle_tavily_error(scope_error, on_key_error)

    # 第二次：advanced 模式，仍不带 raw_content，15s 超时
    try:
        response = await asyncio.wait_for(
            loop.run_in_executor(None, _call_tavily, 'advanced', False),
            timeout=15.0,
        )
        return _parse_results(response, include_raw=False)
    except asyncio.TimeoutError:
        logger.warning('[search] Tavily advanced 超时')
    except Exception as scope_error:
        _handle_tavily_error(scope_error, on_key_error)

    return []


async def _try_ddg(query: str, max_results: int, backend: str, on_error=None) -> list[dict]:
    """尝试用 duckduckgo_search AsyncDDGS 搜索"""
    try:
        from duckduckgo_search import AsyncDDGS

        async def _search():
            async with AsyncDDGS() as ddgs:
                return await ddgs.atext(
                    query,
                    max_results=max_results,
                    backend=backend,
                )

        raw_results = await asyncio.wait_for(
            _search(),
            timeout=10.0,
        )

        # AsyncDDGS.atext 返回 [{"title": ..., "href": ..., "body": ...}]
        # 映射为统一格式 {"title": ..., "url": ..., "snippet": ...}
        formatted = []
        for item in raw_results:
            title = item.get('title', '')
            url = item.get('href') or item.get('url', '')
            snippet = item.get('body') or item.get('snippet', '')
            if url:
                formatted.append({'title': title, 'url': url, 'snippet': snippet})
        return formatted

    except asyncio.TimeoutError:
        logger.warning(f'[search] DuckDuckGo({backend}) 超时 (10s)')
        if on_error:
            try:
                on_error()
            except Exception as cb_err:
                logger.debug('[search] DDG on_error 回调执行失败: %s', cb_err)
    except Exception as e:
        logger.warning(f'[search] DuckDuckGo({backend}) 失败: {type(e).__name__}: {e}')
        if on_error:
            try:
                on_error()
            except Exception as cb_err:
                logger.debug('[search] DDG on_error 回调执行失败: %s', cb_err)
    return []


async def _try_ddg_direct(query: str, max_results: int, on_error=None) -> list[dict]:
    """直接用 httpx 请求 DuckDuckGo HTML 结果页"""
    try:
        from urllib.parse import quote
        from bs4 import BeautifulSoup

        search_url = f'https://html.duckduckgo.com/html/?q={quote(query)}'

        async with _get_httpx_client() as client:
            resp = await client.get(search_url)
            resp.raise_for_status()

            soup = BeautifulSoup(resp.text, 'html.parser')
            results = []
            for result in soup.select('.result')[:max_results]:
                title_tag = result.select_one('.result__title a')
                snippet_tag = result.select_one('.result__snippet')
                if title_tag:
                    title = title_tag.get_text(strip=True)
                    url = title_tag.get('href', '')
                    if url.startswith('/'):
                        url = 'https://duckduckgo.com' + url
                    snippet = snippet_tag.get_text(strip=True) if snippet_tag else ''
                    results.append({'title': title, 'url': url, 'snippet': snippet})
            return results

    except Exception as e:
        logger.warning(f'[search] DuckDuckGo 直接请求失败: {type(e).__name__}: {e}')
        if on_error:
            try:
                on_error()
            except Exception as cb_err:
                logger.debug('[search] DDG direct on_error 回调执行失败: %s', cb_err)
    return []


async def _try_bing(query: str, max_results: int, search_scope: str = 'web') -> list[dict]:
    """Bing 搜索（国内可访问），按范围选择网页、新闻或学术来源。"""
    try:
        from bs4 import BeautifulSoup

        scope_plan = _build_scope_plan(query, search_scope)
        async with _get_httpx_client(timeout=10.0, connect_timeout=5.0) as client:
            resp = await asyncio.wait_for(client.get(scope_plan['bing_url']), timeout=10.0)
            resp.raise_for_status()

            soup = BeautifulSoup(resp.text, 'html.parser')
            results = []
            for selector in scope_plan['bing_selectors']:
                items = soup.select(selector)[:max_results]
                if items:
                    for item in items:
                        title_tag = (
                            item.select_one('h2 a')
                            or item.select_one('a.title')
                            or item.select_one('a')
                        )
                        snippet_tag = (
                            item.select_one('.b_caption p')
                            or item.select_one('.snippet')
                            or item.select_one('p')
                        )
                        if title_tag:
                            title = title_tag.get_text(strip=True)
                            url = title_tag.get('href', '')
                            snippet = snippet_tag.get_text(strip=True) if snippet_tag else ''
                            if url and url.startswith('http'):
                                results.append({'title': title, 'url': url, 'snippet': snippet})
                    break

            if results:
                _reset_bing_error()
            return results

    except asyncio.TimeoutError:
        _record_bing_error()
        logger.warning('[search] Bing 搜索超时')
    except Exception as e:
        _record_bing_error()
        logger.warning(f'[search] Bing 搜索失败: {type(e).__name__}: {e}')
    return []


async def fetch_page_content(url: str) -> Optional[str]:
    """获取网页正文内容，对 PDF 快速跳过；本地抓取失败时降级 Tavily 服务端抓取。"""
    # 跳过 PDF 文件（无法解析且常返回 567）
    lower_url = url.lower()
    parsed_path = urlparse(url).path.lower()
    if lower_url.endswith('.pdf') or parsed_path.endswith('.pdf'):
        logger.debug('[fetch] 跳过 PDF: %s...', url[:60])
        return None

    content = await _fetch_page_content_local(url)
    if content:
        return content
    # 本地抓取失败/被拦截（如 nvidia/sec.gov 反爬 403），降级 Tavily 服务端抓取
    return await _fetch_with_tavily_extract(url)


async def _fetch_page_content_local(url: str) -> Optional[str]:
    """本地直接抓取网页正文"""
    try:
        from bs4 import BeautifulSoup

        # 增强请求头，降低被拦截概率
        fetch_headers = {
            **BROWSER_HEADERS,
            'Referer': 'https://www.bing.com/search',
            'Cookie': 'BAIDUID=0'
        }
        async with _get_httpx_client(timeout=10.0, connect_timeout=5.0) as client:
            client.headers.update(fetch_headers)
            resp = await client.get(url, timeout=10.0)
            if resp.status_code in (403, 429):
                logger.debug('[fetch] 获取页面内容被拦截 %s: %s...', resp.status_code, url[:60])
                return None
            resp.raise_for_status()
            soup = BeautifulSoup(resp.text, 'html.parser')
            for tag in soup(['script', 'style', 'nav', 'footer', 'header']):
                tag.decompose()
            text = soup.get_text(separator=' ', strip=True)
            return text[:3000]
    except Exception as e:
        logger.debug('[fetch] 获取页面内容失败: %s... - %s', url[:60], e)
        return None


async def _fetch_with_tavily_extract(url: str) -> Optional[str]:
    """降级：使用 Tavily extract 服务端渲染抓取，绕过 nvidia/sec.gov 等反爬 403。"""
    api_key = config.get('TAVILY_API_KEY', '')
    if not api_key:
        return None
    try:
        from tavily import TavilyClient
        client = TavilyClient(api_key=api_key)
        loop = asyncio.get_event_loop()
        data = await loop.run_in_executor(
            None, lambda: client.extract(urls=[url], format='markdown')
        )
        results = (data or {}).get('results') or []
        if results:
            raw = results[0].get('raw_content') or ''
            if raw.strip():
                logger.debug('[fetch] Tavily extract 成功: %s...', url[:60])
                return raw[:3000]
    except Exception as e:
        logger.debug('[fetch] Tavily extract 失败: %s... - %s', url[:60], e)
    return None
