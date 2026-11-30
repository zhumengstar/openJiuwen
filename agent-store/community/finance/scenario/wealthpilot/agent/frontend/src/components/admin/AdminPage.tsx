import { useEffect, useState } from 'react'
import ModelAdmin from './ModelAdmin'
import McpAdmin from './McpAdmin'
import SkillsAdmin from './SkillsAdmin'

type Tab = 'skills' | 'model' | 'mcp'

const TABS: { key: Tab; label: string }[] = [
  { key: 'skills', label: '技能' },
  { key: 'model', label: '模型' },
  { key: 'mcp', label: 'MCP' },
]

// 深链：/?view=admin&tab=model 直达指定 tab（截图/分享/自测用）
function initialTab(): Tab {
  const t = new URLSearchParams(window.location.search).get('tab')
  return (TABS.some((x) => x.key === t) ? t : 'skills') as Tab
}

/** 平台管理页：技能增删改 / 模型配置 / MCP 配置（全宽，替换工作台三栏）。 */
export default function AdminPage() {
  const [tab, setTab] = useState<Tab>(initialTab)

  useEffect(() => {
    document.title = 'WealthPilot · 平台管理'
    return () => { document.title = 'WealthPilot' }
  }, [])

  return (
    <div className="flex h-full flex-col bg-slate-50">
      <header className="flex items-center gap-4 border-b border-slate-200 bg-white px-5 py-3">
        <h1 className="text-base font-semibold text-slate-800">平台管理</h1>
        <nav className="flex gap-1">
          {TABS.map((t) => (
            <button
              key={t.key}
              onClick={() => setTab(t.key)}
              className={`rounded-md px-3 py-1.5 text-sm transition-colors ${
                tab === t.key
                  ? 'bg-blue-700 text-white'
                  : 'text-slate-600 hover:bg-slate-100'
              }`}
            >
              {t.label}
            </button>
          ))}
        </nav>
        <p className="ml-auto text-xs text-slate-400">配置变更后下一条消息生效（已有会话不受影响）</p>
      </header>
      <div className="min-h-0 flex-1 overflow-hidden">
        {tab === 'skills' && <SkillsAdmin />}
        {tab === 'model' && <ModelAdmin />}
        {tab === 'mcp' && <McpAdmin />}
      </div>
    </div>
  )
}
