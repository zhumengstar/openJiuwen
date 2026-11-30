import { useEffect, useState } from 'react'
import { getCustomerSummary, getCustomers } from '../api'
import type { Customer } from '../types'

interface Props {
  selectedId: number | null
  onSelect: (c: Customer) => void
}

export default function CustomerList({ selectedId, onSelect }: Props) {
  const [customers, setCustomers] = useState<Customer[]>([])
  const [search, setSearch] = useState('')
  const [loading, setLoading] = useState(false)
  const [error, setError] = useState('')

  const load = (s?: string) => {
    setLoading(true)
    setError('')
    getCustomers(s)
      .then((r) => {
        setCustomers(r.customers || [])
        // 后台预热客户摘要（远端 /full ~2s，后端缓存 300s），让点选客户时即时出数据。
        // 必须串行：远端并发能力差，20 个齐发会把每个请求拖到 8s+，
        // 点选客户的 summary 也会被卷进排队，侧栏「加载摘要…」挂很久
        if (!s) {
          void (async () => {
            for (const c of (r.customers || []).slice(0, 20)) {
              try {
                await getCustomerSummary(c.id)
              } catch {
                /* 404 等忽略，预热尽力而为 */
              }
              await new Promise((res) => setTimeout(res, 150))
            }
          })()
        }
      })
      .catch((e) => setError(String(e)))
      .finally(() => setLoading(false))
  }

  useEffect(() => { load() }, [])

  return (
    <div className="flex h-full flex-col">
      <div className="border-b border-slate-200 p-3">
        <h2 className="mb-2 text-sm font-semibold text-slate-700">客户列表</h2>
        <form
          onSubmit={(e) => { e.preventDefault(); load(search) }}
          className="flex gap-2"
        >
          <input
            value={search}
            onChange={(e) => setSearch(e.target.value)}
            placeholder="搜索姓名/手机号"
            className="w-full rounded border border-slate-300 px-2 py-1 text-sm focus:border-blue-500 focus:outline-none"
          />
          <button className="rounded bg-blue-600 px-3 py-1 text-sm text-white hover:bg-blue-700">搜索</button>
        </form>
      </div>
      <div className="flex-1 overflow-y-auto">
        {error && <p className="p-3 text-sm text-red-600">{error}</p>}
        {loading && <p className="p-3 text-sm text-slate-400">加载中…</p>}
        {customers.map((c) => (
          <button
            key={c.id}
            onClick={() => onSelect(c)}
            className={`block w-full border-b border-slate-100 px-3 py-2.5 text-left hover:bg-blue-50 ${
              selectedId === c.id ? 'bg-blue-50 border-l-4 border-l-blue-600' : ''
            }`}
          >
            <div className="flex items-center justify-between">
              <span className="text-sm font-medium text-slate-800">{c.name}</span>
              {c.customer_level && (
                <span className="rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-700">{c.customer_level}</span>
              )}
            </div>
            <div className="mt-0.5 text-xs text-slate-500">
              {c.occupation || '—'} · {c.age != null ? `${c.age}岁` : '—'}
            </div>
          </button>
        ))}
        {!loading && !customers.length && !error && (
          <p className="p-3 text-sm text-slate-400">暂无客户</p>
        )}
      </div>
    </div>
  )
}
