import { marked } from 'marked'
import DOMPurify from 'dompurify'
import { bizRaw } from '@/composables'

// Agent 答复、完整分析与审查报告均为 Markdown；统一在此转换为
// 已净化的 HTML，避免页面直接显示 ###、| 表格等原始标记。
marked.setOptions({ gfm: true, breaks: true })

const LANG_LABEL = {
  json: 'JSON', javascript: 'JS', js: 'JS', python: 'Python', sql: 'SQL',
  yaml: 'YAML', yml: 'YAML', xml: 'XML', html: 'HTML', bash: 'Shell', shell: 'Shell',
}

function escapeHtml(text) {
  return String(text ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
}

function technicalBlock(block) {
  const label = LANG_LABEL[String(block.lang || '').toLowerCase()]
    || (block.lang ? String(block.lang) : '')
  return `<details class="md-tech"><summary>技术原文${label ? `（${label}）` : ''}`
    + '（审计核对用，默认折叠）</summary>'
    + `<pre class="md-tech-pre">${escapeHtml(block.code)}</pre></details>`
}

/** 末尾未加围栏的合法 JSON 块（模型偶尔直接输出）→ 技术原文起点。
 *
 * R57/A1：合法 JSON 无论位于正文开头还是尾部、长度多少，都按技术载荷
 * 处理；位置 0 的全篇 JSON 与短对象/数组也不例外。
 */
function trailingJsonStart(text) {
  const starts = []
  const lead = text.length - text.trimStart().length
  const head = text.trimStart()
  if (head.startsWith('{') || head.startsWith('[')) starts.push(lead)
  for (const mark of ['\n{', '\n[']) {
    let i = text.indexOf(mark)
    while (i >= 0) {
      starts.push(i + 1)
      i = text.indexOf(mark, i + 1)
    }
  }
  let best = -1
  starts.sort((a, b) => a - b).forEach((s) => {
    try {
      JSON.parse(text.slice(s).trim())
      best = s
    } catch { /* 非合法 JSON，保留为业务正文 */ }
  })
  return best
}

/** R56-UI-READABILITY/A1：业务正文与协议载荷分离。
 *
 * 围栏代码块（JSON/脚本等）默认折叠为「技术原文」，可按需追溯；
 * 流式输出中尚未闭合的围栏按技术原文处理，避免原始结构直接占用
 * 业务阅读区。业务正文先做工具码/因子键/枚举到中文的转换。
 */
export function splitTechnical(source) {
  let text = String(source ?? '')
  const technical = []
  if (!text.trim()) return { text: '', technical }
  text = text.replace(/^[ \t]*```([^\n`]*)\n([\s\S]*?)^[ \t]*```[ \t]*$/gm, (m, lang, code) => {
    technical.push({ lang: String(lang || '').trim(), code })
    return `\nMDTECHPLACEHOLDER${technical.length - 1}END\n`
  })
  // 未闭合围栏（流式中途）：其后全部视为技术原文
  const openIdx = text.indexOf('```')
  if (openIdx >= 0) {
    const lineEnd = text.indexOf('\n', openIdx)
    const lang = lineEnd < 0 ? '' : text.slice(openIdx + 3, lineEnd).trim()
    const code = lineEnd < 0 ? '' : text.slice(lineEnd + 1)
    technical.push({ lang, code })
    text = `${text.slice(0, openIdx)}\nMDTECHPLACEHOLDER${technical.length - 1}END\n`
  } else {
    // 末尾裸 JSON（无围栏）：仍按技术原文折叠，避免直接占据业务阅读区
    const jsonStart = trailingJsonStart(text)
    if (jsonStart >= 0) {
      const business = text.slice(0, jsonStart).trim()
      technical.push({ lang: 'json', code: text.slice(jsonStart).trim() })
      // 全篇只有技术载荷时给中性提示，不伪造业务结论
      text = `${business || '（本次返回未包含业务说明，仅返回结构化技术载荷，详见下方技术原文。）'}`
        + `\nMDTECHPLACEHOLDER${technical.length - 1}END\n`
    }
  }
  return { text, technical }
}

export function renderMarkdown(source, options = {}) {
  const { collapseCode = true } = options
  const { text, technical } = splitTechnical(source)
  if (!text.trim() && !technical.length) return ''
  let html = marked.parse(bizRaw(text))
  technical.forEach((block, i) => {
    const token = `MDTECHPLACEHOLDER${i}END`
    const blockHtml = technicalBlock(block)
    // 用函数替换，避免技术原文中的 $& / $1 被当作替换指令
    html = html
      .replace(new RegExp(`<p>\\s*${token}\\s*</p>`, 'g'), () => blockHtml)
      .replace(new RegExp(token, 'g'), () => blockHtml)
  })
  return DOMPurify.sanitize(html, { USE_PROFILES: { html: true } })
}
