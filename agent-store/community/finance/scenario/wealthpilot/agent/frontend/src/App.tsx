import { useEffect, useRef, useState } from 'react'
import AdminPage from './components/admin/AdminPage'
import ChatPanel from './components/ChatPanel'
import CustomerList from './components/CustomerList'
import CustomerSummaryPanel from './components/CustomerSummary'
import { getCustomerSummary } from './api'
import type { Customer, CustomerSummary } from './types'

type View = 'workbench' | 'admin'

function initialView(): View {
  // 深链：/?view=admin 直达管理页（截图/分享/自测用）
  return new URLSearchParams(window.location.search).get('view') === 'admin' ? 'admin' : 'workbench'
}

export default function App() {
  const [view, setView] = useState<View>(initialView)
  const [selected, setSelected] = useState<Customer | null>(null)
  const [summary, setSummary] = useState<CustomerSummary | null>(null)
  // 请求序号：快速切换客户时丢弃慢的旧响应，避免 A 的摘要覆盖 B
  const summaryReq = useRef(0)

  // 深链：/?customer=<id> 直接定位客户（也便于截图/分享）
  useEffect(() => {
    const id = Number(new URLSearchParams(window.location.search).get('customer'))
    if (!id) return
    getCustomerSummary(id)
      .then((s) => setSelected({ ...s.customer, id, name: String(s.customer.CUST_NAME ?? '') }))
      .catch(() => {})
  }, [])

  useEffect(() => {
    setSummary(null)
    if (!selected) return
    const req = ++summaryReq.current
    getCustomerSummary(selected.id)
      .then((s) => { if (req === summaryReq.current) setSummary(s) })
      .catch(() => { if (req === summaryReq.current) setSummary(null) })
  }, [selected?.id])

  return (
    <div className="flex h-full bg-slate-50 text-slate-900">
      {/* 左栏：品牌 + 视图切换 + 客户列表 */}
      <aside className="flex w-64 shrink-0 flex-col border-r border-slate-200 bg-white">
        <header className="border-b border-blue-800/30 bg-blue-700 px-3 py-2.5 text-white">
          <h1 className="text-base font-semibold">WealthPilot</h1>
          <p className="text-xs text-blue-200">客户经理财富助理工作台</p>
          <nav className="mt-2 flex gap-1">
            {([['workbench', '工作台'], ['admin', '管理']] as [View, string][]).map(([key, label]) => (
              <button
                key={key}
                onClick={() => setView(key)}
                className={`rounded px-2.5 py-1 text-xs transition-colors ${
                  view === key ? 'bg-white text-blue-700 font-medium' : 'bg-blue-600/60 text-blue-100 hover:bg-blue-600'
                }`}
              >
                {label}
              </button>
            ))}
          </nav>
        </header>
        <div className="min-h-0 flex-1">
          {view === 'workbench' ? (
            <CustomerList selectedId={selected?.id ?? null} onSelect={setSelected} />
          ) : (
            <p className="p-3 text-xs leading-relaxed text-slate-400">
              管理视图已全屏展开，配置见右侧。<br />技能/模型/MCP 变更后下一条消息生效。
            </p>
          )}
        </div>
      </aside>

      {view === 'admin' ? (
        <main className="min-w-0 flex-1">
          <AdminPage />
        </main>
      ) : (
        <>
          {/* 中栏：会话工作区 */}
          <main className="min-w-0 flex-1">
            <ChatPanel customer={selected} />
          </main>

          {/* 右栏：客户摘要（360 视图） */}
          <aside className="hidden w-80 shrink-0 border-l border-slate-200 bg-white lg:block">
            {summary && selected ? <CustomerSummaryPanel summary={summary} customerId={selected.id} /> : (
              <div className="p-3 text-sm text-slate-400">{selected ? '加载摘要…' : '选择客户后展示摘要'}</div>
            )}
          </aside>
        </>
      )}
    </div>
  )
}
