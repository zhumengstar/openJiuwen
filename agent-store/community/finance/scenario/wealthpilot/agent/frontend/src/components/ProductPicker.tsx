/** 产品选择弹框：产品分析（单选）/ 产品对比（多选 ≥2），数据来自 /api/products。 */
import { useEffect, useState } from 'react'
import { getProducts } from '../api'
import type { Product } from '../types'

interface Props {
  mode: 'analysis' | 'compare'
  onClose: () => void
  onConfirm: (products: Product[]) => void
}

const RISK_LABEL: Record<string, string> = { '1': 'R1', '2': 'R2', '3': 'R3', '4': 'R4', '5': 'R5' }

export default function ProductPicker({ mode, onClose, onConfirm }: Props) {
  const [items, setItems] = useState<Product[]>([])
  const [keyword, setKeyword] = useState('')
  const [selected, setSelected] = useState<Product[]>([])
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')

  // 关键词 300ms 防抖后拉取产品目录
  useEffect(() => {
    const t = setTimeout(() => {
      setLoading(true)
      setError('')
      getProducts({ keyword: keyword.trim() || undefined, pageSize: 100 })
        .then((d) => setItems(d.products || []))
        .catch((e) => setError(String(e)))
        .finally(() => setLoading(false))
    }, 300)
    return () => clearTimeout(t)
  }, [keyword])

  const multi = mode === 'compare'
  const ready = multi ? selected.length >= 2 : selected.length === 1
  // 远端 keyword 过滤不稳定，前端按名称/代码兜底过滤
  const kw = keyword.trim().toLowerCase()
  const visible = kw ? items.filter((p) => p.name.toLowerCase().includes(kw) || p.code.toLowerCase().includes(kw)) : items

  function toggle(p: Product) {
    if (!multi) {
      setSelected([p])
      return
    }
    setSelected((prev) => (prev.some((x) => x.code === p.code) ? prev.filter((x) => x.code !== p.code) : [...prev, p]))
  }

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/40 p-4" onClick={onClose}>
      <div className="flex max-h-[70vh] w-full max-w-lg flex-col rounded-lg bg-white shadow-xl" onClick={(e) => e.stopPropagation()}>
        <div className="border-b border-slate-200 px-4 py-3">
          <div className="text-sm font-medium text-slate-800">
            {multi ? '⚖️ 选择要对比的产品（2 个以上）' : '📈 选择要分析的产品'}
          </div>
          <input
            autoFocus
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            placeholder="按名称 / 代码搜索产品…"
            className="mt-2 w-full rounded border border-slate-300 px-3 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
          />
        </div>
        <div className="flex-1 overflow-y-auto px-2 py-2">
          {error && <div className="px-2 py-4 text-center text-xs text-red-500">加载失败：{error}</div>}
          {loading && <div className="px-2 py-4 text-center text-xs text-slate-400">加载中…</div>}
          {!loading && !error && !visible.length && <div className="px-2 py-4 text-center text-xs text-slate-400">无匹配产品</div>}
          {visible.map((p) => {
            const on = selected.some((x) => x.code === p.code)
            return (
              <button
                key={p.code}
                onClick={() => toggle(p)}
                className={`mb-1 flex w-full items-center justify-between rounded px-3 py-2 text-left text-sm ${
                  on ? 'bg-blue-50 ring-1 ring-blue-300' : 'hover:bg-slate-50'
                }`}
              >
                <span>
                  <span className="font-medium text-slate-800">{p.name}</span>
                  <span className="ml-2 text-xs text-slate-400">{p.code}</span>
                </span>
                <span className="flex items-center gap-2 text-xs text-slate-500">
                  {p.type && <span className="rounded bg-slate-100 px-1.5 py-0.5">{p.type}</span>}
                  {p.risk_rating && <span className="rounded bg-amber-50 px-1.5 py-0.5 text-amber-700">{RISK_LABEL[p.risk_rating] || p.risk_rating}</span>}
                </span>
              </button>
            )
          })}
        </div>
        <div className="flex items-center justify-between border-t border-slate-200 px-4 py-3">
          <span className="text-xs text-slate-400">已选 {selected.length} 个{multi ? `（至少 2 个）` : ''}</span>
          <div className="flex gap-2">
            <button onClick={onClose} className="rounded border border-slate-300 px-3 py-1.5 text-sm text-slate-600 hover:bg-slate-50">取消</button>
            <button
              onClick={() => onConfirm(selected)}
              disabled={!ready}
              className="rounded bg-blue-600 px-3 py-1.5 text-sm text-white hover:bg-blue-700 disabled:opacity-50"
            >
              确定
            </button>
          </div>
        </div>
      </div>
    </div>
  )
}
