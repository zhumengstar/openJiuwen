// FEAT-20261017-10 R02/UX：统一格式化（万元、百分比、中文月份、日期时间）
// 说明：系统内金额口径为 CNY 万元（unit: wan_yuan），此处只做分组与小数修剪，不做单位换算。

/** 千分位分组，保留至多 digits 位小数并修剪尾零：1234.5 -> '1,234.5'
 *  null/undefined/NaN -> '—'（未知值不显示 0，避免冒充已测量） */
export function fmtWan(n, digits = 2) {
  if (n === null || n === undefined || Number.isNaN(Number(n))) return '—'
  const v = Number(n)
  const s = Math.abs(v) >= 1e6 ? v.toFixed(0) : v.toFixed(digits).replace(/\.?0+$/, '')
  const [int, dec] = s.split('.')
  const grouped = int.replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  return dec ? `${grouped}.${dec}` : grouped
}

/** 百分比：0.4543 -> '45.4%'；null -> '—' */
export function fmtPct(x, digits = 1) {
  if (x === null || x === undefined || Number.isNaN(Number(x))) return '—'
  return `${(Number(x) * 100).toFixed(digits)}%`
}

/** '2026-11' -> '2026年11月'；空值 -> '—' */
export function fmtMonth(ym) {
  if (!ym) return '—'
  const m = String(ym).match(/^(\d{4})-?(\d{2})/)
  return m ? `${m[1]}年${Number(m[2])}月` : String(ym)
}

/** ISO 时间 -> '2026-10-17 14:30'（本地时区）；空 -> '—' */
export function fmtDateTime(iso) {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return String(iso)
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`
}

/** 业务日期（本地时区）：今天 -> '2026-10-20'。
 * FEAT-20261020-11（R03/F03）：页面取"当天"必须走本函数，
 * 禁止 new Date().toISOString().slice(0,10)（UTC 日期，中国时区 8 点前差一天）。 */
export function todayLocal() {
  const d = new Date()
  const p = (n) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}

/** 负数样式类：n < 0 -> 'neg'，否则 '' */
export function negCls(n) {
  return typeof n === 'number' && n < 0 ? 'neg' : ''
}

/** 带符号显示：-40 -> '-40'，40 -> '+40'，null -> '—' */
export function fmtSignedWan(n) {
  if (n === null || n === undefined || Number.isNaN(Number(n))) return '—'
  const v = Number(n)
  const s = fmtWan(Math.abs(v) === 0 ? 0 : v)
  return v > 0 ? `+${s}` : s
}

/** 安全 Markdown 渲染（R05 §5）：先全量 HTML 转义，再仅用自有标签重写有限语法。
 *  支持： fenced 代码块、行内代码、**粗体**、### 标题、- 列表、GFM 表格
 *  （R16 §6.2：`| a | b |` + 分隔行 `|---|---|`，管道文本不再原样输出）；
 *  不渲染链接/图片/原始 HTML。
 *  数值紧凑化：附带把 8+ 位小数截到 4 位（估值参数 288.2197521865889 → 288.2198）。 */
export function renderMarkdownSafe(text) {
  if (!text) return ''
  const esc = (s) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
  const trimNum = (s) => s.replace(/(\d+\.\d{4})\d+/g, '$1')
  const inline = (s) =>
    esc(trimNum(s))
      .replace(/`([^`]+)`/g, '<code>$1</code>')
      .replace(/\*\*([^*]+)\*\*/g, '<b>$1</b>')
  // R16 §6.2：GFM 表格行 → 单元格数组；null 表示不是表格行
  const tableCells = (line) => {
    const t = line.trim()
    if (!t.startsWith('|') || !t.endsWith('|') || t.length < 3) return null
    return t.slice(1, -1).split('|').map((c) => c.trim())
  }
  const isSeparatorRow = (cells) =>
    Array.isArray(cells) && cells.length > 0 && cells.every((c) => /^:?-{2,}:?$/.test(c))
  const lines = String(text).split(/\r?\n/)
  let html = ''
  let inCode = false
  let listOpen = false
  const closeList = () => { if (listOpen) { html += '</ul>'; listOpen = false } }
  for (let i = 0; i < lines.length; i++) {
    const raw = lines[i]
    if (raw.trim().startsWith('```')) {
      closeList()
      html += inCode ? '</code></pre>' : '<pre class="md-code"><code>'
      inCode = !inCode
      continue
    }
    if (inCode) { html += `${esc(raw)}\n`; continue }
    const t = raw.trim()
    if (!t) { closeList(); continue }
    // 表格：当前行 + 下一行（分隔行）成对出现才渲染（单行管道文本保持段落）
    const cells = tableCells(raw)
    if (cells && !isSeparatorRow(cells) && i + 1 < lines.length) {
      const next = tableCells(lines[i + 1])
      if (isSeparatorRow(next) && next.length === cells.length) {
        closeList()
        html += '<table class="md-table"><thead><tr>'
        for (const c of cells) html += `<th>${inline(c)}</th>`
        html += '</tr></thead><tbody>'
        i += 1 // 跳过分隔行
        while (i + 1 < lines.length) {
          const body = tableCells(lines[i + 1])
          if (!body || isSeparatorRow(body)) break
          html += '<tr>'
          for (let j = 0; j < cells.length; j++) html += `<td>${inline(body[j] ?? '')}</td>`
          html += '</tr>'
          i += 1
        }
        html += '</tbody></table>'
        continue
      }
    }
    const h = t.match(/^(#{1,4})\s+(.*)$/)
    if (h) { closeList(); html += `<div class="md-h">${inline(h[2])}</div>`; continue }
    const li = t.match(/^[-*•]\s+(.*)$/)
    if (li) {
      if (!listOpen) { html += '<ul class="md-ul">'; listOpen = true }
      html += `<li>${inline(li[1])}</li>`
      continue
    }
    closeList()
    html += `<p>${inline(t)}</p>`
  }
  closeList()
  if (inCode) html += '</code></pre>'
  return html
}
