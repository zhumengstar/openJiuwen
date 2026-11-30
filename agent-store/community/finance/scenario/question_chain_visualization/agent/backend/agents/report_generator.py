"""报告生成 Agent —— 综合所有研究节点的结论，生成结构化深度研究报告"""
import asyncio
import logging
import re
from collections import defaultdict
from pydantic import BaseModel, Field
from utils.openjiuwen_llm import call_llm, LLMOptions
from utils.prompt_loader import load_prompt
from config import config

logger = logging.getLogger(__name__)


class KeyFinding(BaseModel):
    """核心发现"""
    finding: str = Field(description="关键结论，简洁明了")
    confidence: str = Field(description="置信度：高/中/低")


class ReportSection(BaseModel):
    """报告章节"""
    title: str = Field(description="章节标题")
    content: str = Field(description="章节正文内容，使用 Markdown 格式")


class GeneratedReport(BaseModel):
    """生成的研究报告"""
    title: str = Field(
        description=(
            "原创、简洁、语义化的研究报告主标题。"
            "要求：①概括研究对象、核心议题和主要分析方向，建议12～24个汉字；"
            "②不得直接复制完整提问或参考文献标题；③不使用“关于……的研究”"
            "“深度分析报告”等空泛前后缀；④不含URL、网站名后缀、书名号《》"
        )
    )
    summary: str = Field(description="研究摘要，200字以内")
    key_findings: list[KeyFinding] = Field(description="3-5条核心发现")
    sections: list[ReportSection] = Field(description="按主题分类的详细分析章节，每个章节综合多个相关节点的结论")
    gaps: str = Field(description="知识缺口总结")
    recommendations: str = Field(description="建议与展望")
    full_markdown: str = Field(
        description=(
            "完整的 Markdown 格式研究报告，必须包含以下章节结构："
            "1. 研究摘要 2. 核心发现 3. 专题分析（按分类综合，不要逐条复述问答）"
            "4. 知识缺口 5. 建议与展望 6. 附录：问答详情 7. 参考文献。"
            "专题分析章节要综合多个节点结论写成连贯的分析段落，而非逐条罗列问答对。"
            "问答详情附录保留原始问答对供读者查阅。"
        )
    )


def _build_node_summary(nodes: list[dict]) -> str:
    """将节点数据按分类分组，压缩为供 LLM 处理的摘要文本"""
    # 按分类分组节点
    category_nodes = defaultdict(list)
    for n in nodes:
        if n.get('is_root') or n.get('is_end'):
            continue
        status = n.get('status', '')
        if status == 'ended':
            continue
        category = n.get('edge_label', '') or '综合分析'
        category_nodes[category].append(n)

    if not category_nodes:
        return ''

    lines = []
    for category, group in category_nodes.items():
        lines.append(f'\n=== 分类：{category} ===')
        for n in group:
            question = n.get('question', '')
            conclusion = n.get('conclusion', '')
            status = n.get('status', '')
            gap = n.get('gap_description', '')
            label = '结论明确' if status == 'completed' else '结论待完善'
            lines.append(f'- [{label}] {question}')
            if conclusion:
                lines.append(f'  结论：{conclusion}')
            if gap:
                lines.append(f'  知识缺口：{gap}')

    return '\n'.join(lines)


def _build_references(nodes: list[dict]) -> list[dict]:
    """汇总所有 sources，按 URL 去重并统计引用次数"""
    ref_map = defaultdict(lambda: {'title': '', 'url': '', 'count': 0})

    for n in nodes:
        if n.get('is_root') or n.get('is_end'):
            continue
        for s in n.get('sources', []):
            url = s.get('url', '')
            if not url:
                continue
            ref_map[url]['url'] = url
            ref_map[url]['title'] = s.get('title', ref_map[url]['title'])
            ref_map[url]['count'] += 1

    # 按引用次数降序排序
    sorted_refs = sorted(ref_map.values(), key=lambda x: x['count'], reverse=True)
    return [{'title': r['title'], 'url': r['url'], 'count': r['count']} for r in sorted_refs]


def _generate_report_title(topic: str) -> str:
    """从用户输入的研究话题自动生成专业报告标题。

    处理逻辑：
    1. 去除常见指令前缀（"请研究一下"、"请分析"等）
    2. 去除句末标点
    3. 截断过长主题 + 拼接"深度分析报告"后缀
    """
    cleaned = re.sub(
        r'^(请|帮我|帮忙)?(研究一下|研究|分析一下|分析|搜索一下|查一下|查询|探索|了解)\s*',
        '', topic,
    )
    cleaned = re.sub(r'[。！？?！\s]+$', '', cleaned)
    cleaned = cleaned.strip()

    if not cleaned:
        cleaned = topic.strip()

    # 截断过长的主题词，保留核心关键词
    if len(cleaned) > 15:
        cleaned = cleaned[:15] + '...'

    return f'{cleaned} 深度分析报告'


def _normalize_report_title(full_md: str, title: str) -> str:
    """强制将 full_markdown 的 H1 替换为后端生成的标准标题。

    兼容两种 Markdown H1 语法：
      1. ATX:   # 标题
      2. Setext: 标题\n===
    若原本没有 H1，则在开头注入。
    """
    # 1. 去掉 ATX H1（整行，包括其后的换行）
    full_md = re.sub(r'^#\s+.+$\n?', '', full_md, count=1, flags=re.MULTILINE)

    # 2. 去掉 Setext H1（一行文字 + 下一行 === 或 ---）
    #    仅清除一次，避免误伤正文里的分隔线
    full_md = re.sub(r'^(?!#)(.+?)\n[=-]+\n', '', full_md, count=1, flags=re.MULTILINE)

    # 3. 清理开头空行
    full_md = full_md.lstrip('\n')

    # 4. 注入标准 H1
    return f'# {title}\n\n{full_md}'


def _looks_like_source_title(text: str) -> bool:
    """判断一个标题是否像参考文献/来源标题。

    匹配规则：
      1. 包含 URL
      2. 以 " - 网站名" 或 "--网站名" 结尾（通用正则覆盖所有新闻/媒体站点）
      3. 书名号 / PDF 标记 / 引号包裹的长句
    """
    if not text or len(text.strip()) == 0:
        return False

    text = text.strip()

    # 1. 包含 URL
    if re.search(r'https?://', text):
        return True

    # 2. 通用匹配：" - 网站名" 后缀格式（覆盖各类媒体网站）
    #    匹配：标题文字 + (可选空格) + 短横线 + (可选空格) + 2~12个字符的网站名
    if re.search(r'\s*-\s*.{2,12}$', text):
        return True

    # 3. 双短横线格式（新闻网站常见）：--经济·科技--某媒体 等
    if re.search(r'--.{2,20}--', text):
        return True

    # 4. 竖线分隔格式：| 平台名 | 网站名
    if re.search(r' \| .{2,12}$', text):
        return True

    # 5. 书名号、PDF 标记、引号包裹的长句
    if text.startswith('[PDF]') or text.startswith('《'):
        return True
    starts_with_quote = (
        text.startswith('"') or text.startswith('"') or text.startswith('「')
    )
    if starts_with_quote and len(text) > 20:
        return True

    return False


def _sanitize_section_titles(full_md: str, references: list[dict], nodes: list[dict]) -> str:
    """清洗专题分析章节中的来源标题。

    如果 LLM 把某个参考文献的标题用作 ### 或 ## 小节标题，
    则替换为该来源所在节点的 edge_label（分类）或通用名称。
    """
    if not references:
        return full_md

    # source title -> edge_label 映射：通过节点来源反查分类
    source_category_map = {}
    for n in nodes:
        category = n.get('edge_label', '') or '综合分析'
        for s in n.get('sources', []):
            t = (s.get('title') or '').strip()
            if t and t not in source_category_map:
                source_category_map[t] = category

    source_titles = {r['title'].strip() for r in references if r.get('title')}

    def _replace_heading(match: re.Match) -> str:
        prefix = match.group(1)
        heading = match.group(2).strip()

        # 与参考文献标题完全相等，或明显像来源标题
        if heading in source_titles or _looks_like_source_title(heading):
            replacement = source_category_map.get(heading, '相关研究分析')
            # 避免替换后还是空或异常
            if not replacement or replacement == heading:
                replacement = '相关研究分析'
            return f'{prefix}{replacement}'

        return match.group(0)

    # 只处理二级、三级标题（不碰 H1）
    return re.sub(r'^(#{2,3}\s+)(.+)$', _replace_heading, full_md, flags=re.MULTILINE)


def _normalize_references_section(markdown: str) -> str:
    """后处理参考文献章节：把拼接在同一行的多条文献拆分为独立行。

    某些模型（如百炼 qwen3.6-plus）会把参考文献输出为：
        [1] title1](url1) [2] title2](url2)
    本函数将其修复为：
        [1] title1 (url1)
        [2] title2 (url2)

    三层防御策略：
      策略1 - 标题匹配：精确替换"参考文献"标题后的内容区域
      策略2 - 内容扫描：扫描全文找包含多个 [N] 或格式错误的行
      策略3 - 单行清理：修复单条文献中的 Markdown 链接残留
    """

    # === 策略 1：标题匹配（精确替换参考文献章节） ===
    match = re.search(
        r'(?:^|\n)(?:#{1,3}\s*)?(?:\d+[\.\、]\s*)?[*_]*参考文献[*_]*[:：]?\s*\n'
        r'(.+?)(?=(?:\n#{1,3}\s)|(?:\n\*[^*\n]+\*)|(?:^|\n)(?!\[\d+\])\S|\Z)',
        markdown,
        re.DOTALL,
    )

    if match:
        body = match.group(1).strip()
        if body:
            result = _split_and_renumber(body)
            new_section = f'\n## 参考文献\n' + result + '\n'
            return markdown[:match.start()] + new_section + markdown[match.end():]

    # === 策略 2：内容扫描兜底（不依赖标题，扫描全文找拼接行） ===
    lines = markdown.split('\n')
    modified = False
    for i, line in enumerate(lines):
        # 情况A：一行中包含 >= 2 个 [N] 编号 → 判定为拼接行
        if len(re.findall(r'\[\d+\]', line)) >= 2:
            lines[i] = _split_and_renumber(line)
            modified = True
        # 情况B：单行有 Markdown 链接残留 ](http → 清理该行
        elif re.search(r'\[\d+\].*?\]\(https?://', line):
            lines[i] = _clean_single_reference_line(line)
            modified = True

    if modified:
        logger.info('[report_gen] 参考文献：通过内容扫描模式修复了异常行')
        return '\n'.join(lines)

    return markdown


def _clean_single_reference_line(line: str) -> str:
    """清理单行参考文献中的格式问题。

    核心原则：保留已有的 [text](url) Markdown 链接不被破坏。
    只处理非链接格式（中文括号、残留语法等）。
    末尾加两个空格确保 Markdown 换行。
    """
    # 去掉原有编号前缀，统一重新格式化
    cleaned = re.sub(r'^(\[\d+\])\s*', r'\1 ', line)

    # ★ 关键：检测是否已是 Markdown 链接，如果是则跳过括号替换
    if not re.search(r'\[.+?\]\(https?://', cleaned):
        # 不是标准 Markdown 链接时才做清理
        # 将 ](url) 残留语法修复为 (url)
        cleaned = re.sub(r'\]\((https?://[^)]+)\)', r'(\1)', cleaned)
    # 中文括号统一为英文（无论是否是链接都处理，因为中文括号不影响链接）
    cleaned = re.sub(r'（(https?://[^）]+)）', r' (\1)', cleaned)
    # 末尾加两个空格确保 Markdown 换行
    return cleaned.rstrip() + '  '


def _split_and_renumber(text: str) -> str:
    """将拼接在一起的参考文献条目拆分为独立行，统一重新编号。

    核心原则：保留/生成 Markdown 链接语法 [text](url)，确保 ReactMarkdown 渲染为可点击的 <a> 标签。

    兼容格式：
      - 已有 Markdown 链接: [text](url)          → 保留不破坏
      - 纯文本英文括号:   text (url)              → 转为 [text](url)
      - 中文括号:         text（url）              → 转为 [text](url)
      - 残留语法:          text](url)              → 修复为 [text](url)
      - 无空白拼接:        text（url）[2]text2（url2）→ 每条独立拆分

    每行末尾加两个空格，确保 Markdown 渲染器正确换行。
    """
    # 按 [数字] 标记查找所有条目（不依赖空白符）
    entries = re.findall(r'\[\d+\]\s*.*?(?=\[\d+\]|\Z)', text, re.DOTALL)
    cleaned = []
    idx = 1
    for entry in entries:
        entry = entry.strip()
        if not entry:
            continue
        # 去掉原有编号
        entry = re.sub(r'^\[\d+\]\s*', '', entry)

        # ★ 关键：判断是否已是完整的 Markdown 链接 [text](url)
        is_md_link = bool(re.search(r'\[.+?\]\(https?://', entry))

        if is_md_link:
            # 已是标准链接 → 直接使用，只清理尾部
            pass
        else:
            # 非链接格式 → 清理并重组为 [title](url)
            # 先清理残留的 ]( 语法
            entry = re.sub(r'\]\((https?://[^)]+)\)', r'(\1)', entry)
            # 中文括号转英文
            entry = re.sub(r'（(https?://[^）]+)）', r'(\1)', entry)

            # 提取 URL 和标题，重组为 Markdown 链接
            url_match = re.search(r'\((https?://[^)]+)\)', entry)
            if url_match:
                url = url_match.group(1)
                title = entry[:url_match.start()].strip().rstrip('（(').rstrip()
                if title and len(title) >= 2:
                    entry = f'[{title}]({url})'
                else:
                    entry = f'[链接]({url})'

        if len(entry) < 4:
            continue
        # 编号 + 内容 + 尾部双空格（Markdown 换行）
        cleaned.append(f'{idx}. {entry}  ')
        idx += 1

    return '\n'.join(cleaned)


def _ensure_references_complete(full_md: str, references: list[dict]) -> str:
    """检测 full_markdown 中参考文献是否被截断，若被截断则用后端数据重建。

    检测逻辑：
    1. 查找"## 参考文献"章节
    2. 若找不到该章节 → LLM 未输出参考文献，追加后端数据
    3. 若找到但内容不完整（少于 2 条有效文献）→ 参考文献被截断，替换为后端数据
    4. 若找到且内容完整（>= 2 条）→ 不处理
    """
    if not references:
        return full_md

    # 查找参考文献章节
    ref_pattern = re.search(
        r'(?:^|\n)(#{1,3}\s*)?(?:\d+[\.\、]\s*)?[*_]*参考文献[*_]*[:：]?\s*\n',
        full_md,
    )

    if ref_pattern:
        # 提取参考文献章节内容
        ref_start = ref_pattern.start()
        ref_body = full_md[ref_start:]

        # 统计有效文献条目数（兼容 [N] 和 N. 两种编号格式）
        ref_entries = re.findall(r'^(?:\[\d+\]|\d+\.)\s*\S', ref_body, re.MULTILINE)

        if len(ref_entries) >= 2:
            # 参考文献完整，不处理
            return full_md

        # 参考文献被截断，移除残缺部分
        full_md = full_md[:ref_start].rstrip()
        logger.warning(
            f'[report_gen] 参考文献被截断（仅 {len(ref_entries)} 条），'
            f'使用后端数据重建（{len(references)} 条）'
        )
    else:
        logger.info('[report_gen] LLM 未输出参考文献章节，追加后端数据')

    # 用后端 references 数据重建参考文献章节
    ref_lines = ['\n## 参考文献\n']
    for i, r in enumerate(references[:25], 1):
        title = r.get('title', '') or r.get('url', '')
        url = r.get('url', '')
        if title and url:
            ref_lines.append(f'{i}. [{title}]({url})  ')
        elif url:
            ref_lines.append(f'{i}. [链接]({url})  ')

    return full_md + '\n' + '\n'.join(ref_lines) + '\n'


async def _call_generate_report(topic: str, nodes: list[dict], max_nodes: int = 20) -> dict:
    """调用 LLM 生成报告（直接输出 Markdown，减少结构化解析开销）。"""

    # 限制上下文规模，降低 LLM 超时风险
    max_conclusion_len = 300
    max_references = 25

    # 优先保留 COMPLETED 且来源多的节点
    sorted_nodes = sorted(
        [n for n in nodes if not n.get('is_root') and not n.get('is_end') and n.get('status') != 'ended'],
        key=lambda n: (n.get('status') == 'completed', len(n.get('sources', []))),
        reverse=True,
    )[:max_nodes]

    # 截断结论，避免单节点过长；使用副本避免影响外部状态
    truncated_nodes = []
    for n in sorted_nodes:
        node_copy = dict(n)
        conclusion = (node_copy.get('conclusion') or '')
        if len(conclusion) > max_conclusion_len:
            node_copy['conclusion'] = conclusion[:max_conclusion_len] + '...'
        truncated_nodes.append(node_copy)

    node_summary = _build_node_summary(truncated_nodes)
    references = _build_references(truncated_nodes)[:max_references]

    if not node_summary.strip():
        logger.warning('[report_gen] 没有可用节点数据，返回兜底报告')
        return _fallback_report(topic, truncated_nodes, references)

    # 构建参考文献文本（供 LLM 参考，使用 Markdown 链接格式）
    ref_text = '\n'.join(
        f'[{i + 1}] [{r["title"]}]({r["url"]})'
        for i, r in enumerate(references[:20])
    ) if references else '无'

    system_prompt = load_prompt('report_generator_system')

    user_prompt = (
        f'研究话题：{topic}\n\n'
        f'研究节点结论汇总：\n{node_summary}\n\n'
        f'参考文献（按引用频次排序）：\n{ref_text}\n\n'
        f'请基于以上信息生成完整的深度研究报告（Markdown 格式）。'
    )

    messages = [
        {'role': 'system', 'content': system_prompt},
        {'role': 'user', 'content': user_prompt}
    ]

    try:
        full_md = await call_llm(
            messages,
            LLMOptions(
                model_name=config.get('REPORT_LLM_MODEL') or config['LLM_MODEL'],
                temperature=0.4,
                timeout=150,
                max_retries=1,
                max_tokens=64000,
            ),
        )
        full_md = full_md.strip()
        if not full_md:
            raise ValueError('LLM 返回空内容')

        # 章节完整性校验：正文缺少核心章节时记告警（可能因 max_tokens 不足或思考挤占导致截断）
        _required_sections = ('研究摘要', '核心发现', '专题分析')
        if not all(sec in full_md for sec in _required_sections):
            logger.warning(
                '[report_gen] 警告：报告正文可能不完整，缺少核心章节（实际输出 %d 字符）',
                len(full_md),
            )

        # ★ 智能标题策略：信任 LLM 的专业标题，只在它输出来源/参考文献标题时才替换
        # 1. 提取 LLM 输出的 H1（兼容 ATX # / Setext === / 纯文本首行 三种写法）
        llm_h1 = ''
        atx_match = re.match(r'^#\s+(.+)$', full_md, re.MULTILINE)
        if atx_match:
            llm_h1 = atx_match.group(1).strip()
        else:
            setext_match = re.match(r'^(.+?)\n[=-]+\n', full_md, re.MULTILINE)
            if setext_match:
                llm_h1 = setext_match.group(1).strip()
            elif full_md:
                # 兼容：首行无#但像标题（非空、非##、非代码块）
                first_line = full_md.split('\n')[0].strip()
                if first_line and not first_line.startswith('#') and not first_line.startswith('```'):
                    llm_h1 = first_line

        # [调试日志] 记录 LLM 原始 H1
        logger.info(
            '[TITLE-TRACE] LLM原始H1: "%s" (looks_like_source=%s)',
            llm_h1,
            _looks_like_source_title(llm_h1) if llm_h1 else 'N/A',
        )

        # 2. 判断：LLM 标题是否像来源/参考文献标题？
        if llm_h1 and _looks_like_source_title(llm_h1):
            # 来源标题 → 强制替换为后端标准标题
            title = _generate_report_title(topic)
            logger.warning(
                f'[TITLE-TRACE] 来源标题被拦截: "{llm_h1[:60]}" → 替换为 "{title}"'
            )
            full_md = _normalize_report_title(full_md, title)
        else:
            # LLM 标题正常（或没有H1）→ 直接使用，不做强制替换
            title = llm_h1 or _generate_report_title(topic)
            logger.info(f'[TITLE-TRACE] 使用LLM标题/后端生成: "{title}"')

        # 清洗专题分析中可能出现的来源标题小节（### / ## 级别）
        full_md = _sanitize_section_titles(full_md, references, truncated_nodes)

        # 提取研究摘要
        summary = f'本研究围绕"{topic}"展开深度探索。'
        summary_match = re.search(r'##\s*研究摘要\s*\n(.*?)(?=\n##|\Z)', full_md, re.DOTALL)
        if summary_match:
            summary = summary_match.group(1).strip()[:200]

        # 提取核心发现
        key_findings = []
        findings_match = re.search(r'##\s*核心发现\s*\n(.*?)(?=\n##|\Z)', full_md, re.DOTALL)
        if findings_match:
            for line in findings_match.group(1).strip().split('\n'):
                line = line.strip()
                is_list_item = (
                    line.startswith('-') or line.startswith('*')
                    or re.match(r'^\d+\.', line)
                )
                if line and is_list_item:
                    finding = re.sub(r'^[-*\d.\s]+', '', line).strip()
                    if finding:
                        key_findings.append({'finding': finding[:200], 'confidence': '中'})

        # 提取专题分析章节
        sections = []
        sections_match = re.search(
            r'##\s*专题分析\s*\n(.*?)\n##\s*(?:知识缺口|建议与展望|附录|参考文献)',
            full_md,
            re.DOTALL,
        )
        if sections_match:
            section_text = sections_match.group(1).strip()
            for part in re.split(r'\n###\s*', section_text):
                part = part.strip()
                if not part:
                    continue
                lines = part.split('\n', 1)
                sec_title = lines[0].strip()
                sec_content = lines[1].strip() if len(lines) > 1 else ''
                if sec_title and sec_content:
                    sections.append({'title': sec_title, 'content': sec_content})

        # 后处理参考文献：修复模型把多条文献拼接在同一行的问题
        full_md = _normalize_references_section(full_md)

        # ★ 检测参考文献是否被 max_tokens 截断，若截断则用后端数据重建
        full_md = _ensure_references_complete(full_md, references)

        # 提取知识缺口和建议
        gaps = ''
        gaps_match = re.search(r'##\s*知识缺口\s*\n(.*?)(?=\n##|\Z)', full_md, re.DOTALL)
        if gaps_match:
            gaps = gaps_match.group(1).strip()[:500]

        recommendations = ''
        rec_match = re.search(r'##\s*建议与展望\s*\n(.*?)(?=\n##|\Z)', full_md, re.DOTALL)
        if rec_match:
            recommendations = rec_match.group(1).strip()[:500]

        # 清理 references 数组中的格式残留（防止 title 混入 URL）
        normalized_refs = []
        for r in references:
            url = r.get('url', '')
            title = r.get('title', '')
            title = re.sub(r'\]\(https?://.*?\)$', '', title).strip()
            if title:
                normalized_refs.append({'title': title, 'url': url})
        references = normalized_refs

        # ★ 最终安全检查：确保返回的 title 不是来源/垃圾标题
        if _looks_like_source_title(title):
            logger.warning(f'[report_gen] 返回值title仍为来源标题，强制替换: "{title[:40]}"')
            title = _generate_report_title(topic)

        return {
            'title': title,
            'summary': summary,
            'key_findings': key_findings or [{'finding': summary, 'confidence': '中'}],
            'sections': sections or [{'title': '综合分析', 'content': summary}],
            'gaps': gaps,
            'recommendations': recommendations,
            'full_markdown': full_md,
            'references': references
        }
    except Exception as e:
        logger.error(f'[report_gen] LLM 调用失败: {e}')
        return _fallback_report(topic, nodes, references)


def _fallback_report(topic: str, nodes: list[dict], references: list[dict]) -> dict:
    """LLM 调用失败时的兜底报告 — 按分类组织专题章节 + 问答附录"""
    # 过滤掉根节点和结束节点
    completed = [
        n for n in nodes
        if n.get('status') == 'completed' and not n.get('is_root') and not n.get('is_end')
    ]
    inconclusive = [
        n for n in nodes
        if n.get('status') == 'inconclusive' and not n.get('is_root') and not n.get('is_end')
    ]

    # 按分类分组 completed 节点，用于专题分析
    category_completed = defaultdict(list)
    for n in completed:
        cat = n.get('edge_label', '') or '综合分析'
        category_completed[cat].append(n)

    # 按分类分组 inconclusive 节点，用于知识缺口
    category_inconclusive = defaultdict(list)
    for n in inconclusive:
        cat = n.get('edge_label', '') or '综合分析'
        category_inconclusive[cat].append(n)

    # 生成专业兜底标题
    fallback_title = _generate_report_title(topic)

    md_lines = [
        f'# {fallback_title}\n',
        '## 研究摘要\n',
        f'本研究围绕"{topic}"展开深度探索，共分析 {len(completed) + len(inconclusive)} 个子问题，'
        f'其中 {len(completed)} 个结论明确，{len(inconclusive)} 个有待进一步完善。\n'
    ]

    # 核心发现（提取前5条 completed 节点的结论）
    if completed:
        md_lines.append('## 核心发现\n')
        top_findings = completed[:5]
        for i, n in enumerate(top_findings, 1):
            question = n.get('question', '')
            conclusion = n.get('conclusion', '')
            # 截取结论的前100字作为核心发现
            brief = conclusion[:100] + '...' if len(conclusion) > 100 else conclusion
            md_lines.append(f'{i}. **{brief}** （置信度：中）\n')
        md_lines.append('\n')

    # 专题分析（按分类综合）
    if category_completed:
        md_lines.append('## 专题分析\n')
        for cat, group in category_completed.items():
            md_lines.append(f'### {cat}\n')
            # 综合该分类下所有节点的结论
            for n in group:
                conclusion = n.get('conclusion', '')
                if conclusion:
                    md_lines.append(f'{conclusion}\n')
            md_lines.append('\n')

    # 知识缺口
    if inconclusive:
        md_lines.append('## 知识缺口与待完善方向\n')
        for cat, group in category_inconclusive.items():
            md_lines.append(f'**{cat}**：\n')
            for n in group:
                question = n.get('question', '')
                gap = n.get('gap_description', '')
                md_lines.append(f'- {question}')
                if gap:
                    md_lines.append(f'  （缺口：{gap}）')
            md_lines.append('\n')

    # 建议与展望
    md_lines.append('## 建议与展望\n')
    md_lines.append('基于以上研究结论，建议进一步深入探索上述知识缺口领域，'
                    '并关注相关领域的最新动态与数据更新。\n')

    # 附录：问答详情
    md_lines.append('## 附录：问答详情\n')
    if completed:
        md_lines.append('### 已确认结论\n')
        for i, n in enumerate(completed, 1):
            md_lines.append(f'**{i}. {n.get("question", "")}**\n')
            md_lines.append(f'{n.get("conclusion", "")}\n')
    if inconclusive:
        md_lines.append('### 待进一步研究\n')
        for i, n in enumerate(inconclusive, 1):
            md_lines.append(f'**{i}. {n.get("question", "")}**\n')
            md_lines.append(f'{n.get("conclusion", "暂无结论")}\n')

    # 参考文献（统一使用 [N] title (url) 格式，与正常路径一致）
    if references:
        md_lines.append('## 参考文献\n')
        for i, r in enumerate(references[:30], 1):
            title = r.get('title', '') or r.get('url', '')
            url = r.get('url', '')
            md_lines.append(f'[{i}] {title} ({url})')

    full_md = '\n'.join(md_lines)

    # 后处理参考文献：确保 Fallback 路径也生成可点击的 Markdown 链接
    full_md = _normalize_references_section(full_md)

    # 提取核心发现用于 key_findings 字段
    key_findings_list = []
    for n in completed[:5]:
        conclusion = n.get('conclusion', '')
        brief = conclusion[:100] + '...' if len(conclusion) > 100 else conclusion
        key_findings_list.append({'finding': brief, 'confidence': '中'})

    return {
        'title': fallback_title,
        'summary': f'本研究围绕"{topic}"展开，分析了 {len(completed) + len(inconclusive)} 个子问题。',
        'key_findings': key_findings_list,
        'sections': [
            {'title': cat, 'content': '\n'.join(n.get('conclusion', '') for n in group)}
            for cat, group in category_completed.items()
        ],
        'gaps': '; '.join(
            f'{cat}方向有{len(group)}个待完善问题'
            for cat, group in category_inconclusive.items()
        ) if category_inconclusive else '',
        'recommendations': '建议进一步深入探索上述知识缺口领域，并关注相关领域的最新动态与数据更新。',
        'full_markdown': full_md,
        'references': references
    }


async def generate_report(topic: str, nodes: list[dict]) -> dict:
    """异步接口：生成研究报告"""
    try:
        return await asyncio.wait_for(
            _call_generate_report(topic, nodes),
            timeout=180,
        )
    except asyncio.TimeoutError:
        logger.warning('[report_gen] 首次超时，尝试减半上下文重试')
        try:
            return await asyncio.wait_for(
                _call_generate_report(topic, nodes, 10),
                timeout=120,
            )
        except Exception as e:
            logger.error(f'[report_gen] 减半上下文后仍失败: {e}')
            return _fallback_report(topic, nodes, _build_references(nodes))
    except Exception as e:
        logger.error(f'[report_gen] 报告生成超时或异常: {e}')
        return _fallback_report(topic, nodes, _build_references(nodes))
