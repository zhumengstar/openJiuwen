import { useCallback, useEffect, useState } from 'react'
import {
  createMcpServer,
  deleteMcpServer,
  listMcpServers,
  testMcpServer,
  updateMcpServer,
  type McpServerRow,
} from '../../api'

interface TestState {
  running: boolean
  result: { ok: boolean; tools: { name: string; description: string }[]; error?: string } | null
}

/** MCP 配置：服务表格 + 行内测试（列出工具）+ 新增/编辑/删除/启用开关。 */
export default function McpAdmin() {
  const [servers, setServers] = useState<McpServerRow[]>([])
  const [tests, setTests] = useState<Record<number, TestState>>({})
  const [editing, setEditing] = useState<{ id: number | null; name: string; url: string; api_token: string } | null>(null)
  const [busy, setBusy] = useState(false)
  const [toast, setToast] = useState('')

  const refresh = useCallback(async () => {
    const r = await listMcpServers()
    setServers(r.servers)
  }, [])

  useEffect(() => { refresh().catch(() => {}) }, [refresh])

  const flash = (msg: string) => {
    setToast(msg)
    setTimeout(() => setToast(''), 3000)
  }

  const runTest = async (id: number) => {
    setTests((t) => ({ ...t, [id]: { running: true, result: null } }))
    try {
      const result = await testMcpServer(id)
      setTests((t) => ({ ...t, [id]: { running: false, result } }))
    } catch (e) {
      setTests((t) => ({ ...t, [id]: { running: false, result: { ok: false, tools: [], error: String(e) } } }))
    }
  }

  const toggle = async (row: McpServerRow) => {
    setBusy(true)
    try {
      await updateMcpServer(row.id, { enabled: !row.enabled })
      await refresh()
      flash(row.enabled ? `已停用「${row.name}」，下一条消息生效` : `已启用「${row.name}」，下一条消息生效`)
    } catch (e) {
      flash(`操作失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const save = async () => {
    if (!editing) return
    if (!editing.name.trim() || !editing.url.trim()) { flash('名称和 URL 必填'); return }
    setBusy(true)
    try {
      const payload: { name: string; url: string; api_token?: string } = {
        name: editing.name.trim(),
        url: editing.url.trim(),
      }
      if (editing.api_token.trim() !== '') payload.api_token = editing.api_token.trim()
      if (editing.id == null) await createMcpServer({ ...payload, enabled: true })
      else await updateMcpServer(editing.id, payload)
      setEditing(null)
      await refresh()
      flash('已保存，下一条消息生效')
    } catch (e) {
      flash(`保存失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const remove = async (row: McpServerRow) => {
    if (!window.confirm(`确认删除「${row.name}」？新会话将不再连接它（已建立的连接随进程重启释放）。`)) return
    setBusy(true)
    try {
      await deleteMcpServer(row.id)
      await refresh()
      flash(`已删除「${row.name}」`)
    } catch (e) {
      flash(`删除失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  return (
    <div className="mx-auto max-w-4xl overflow-y-auto p-5">
      {toast && (
        <div className="mb-3 rounded-md border border-blue-200 bg-blue-50 px-3 py-2 text-sm text-blue-800">{toast}</div>
      )}

      <div className="overflow-hidden rounded-lg border border-slate-200 bg-white">
        <div className="flex items-center justify-between border-b border-slate-100 px-4 py-3">
          <h3 className="text-sm font-semibold text-slate-800">MCP 服务（{servers.length}）</h3>
          <button
            onClick={() => setEditing({ id: null, name: '', url: '', api_token: '' })}
            className="rounded bg-blue-700 px-2.5 py-1 text-xs text-white hover:bg-blue-800"
          >
            + 新增
          </button>
        </div>

        {editing && (
          <div className="border-b border-slate-100 bg-slate-50 px-4 py-3">
            <h4 className="mb-2 text-xs font-semibold text-slate-600">{editing.id == null ? '新增服务' : `编辑：${editing.name}`}</h4>
            <div className="grid grid-cols-[6rem_1fr] items-center gap-x-3 gap-y-2">
              <label className="text-right text-sm text-slate-500">名称</label>
              <input
                value={editing.name}
                onChange={(e) => setEditing({ ...editing, name: e.target.value })}
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">URL</label>
              <input
                value={editing.url}
                onChange={(e) => setEditing({ ...editing, url: e.target.value })}
                placeholder="http://localhost:3101/mcp"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">API Token</label>
              <input
                value={editing.api_token}
                onChange={(e) => setEditing({ ...editing, api_token: e.target.value })}
                placeholder="留空 = 不修改"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
            </div>
            <div className="mt-3 flex gap-2">
              <button disabled={busy} onClick={save} className="rounded bg-blue-700 px-3 py-1.5 text-sm text-white hover:bg-blue-800 disabled:opacity-50">保存</button>
              <button onClick={() => setEditing(null)} className="rounded border border-slate-300 px-3 py-1.5 text-sm text-slate-600 hover:bg-slate-100">取消</button>
            </div>
          </div>
        )}

        <ul className="divide-y divide-slate-100">
          {servers.map((row) => {
            const t = tests[row.id]
            return (
              <li key={row.id} className="px-4 py-3">
                <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5">
                  <span className={`h-2 w-2 shrink-0 rounded-full ${row.enabled ? 'bg-green-500' : 'bg-slate-300'}`} title={row.enabled ? '启用中' : '已停用'} />
                  <span className="text-sm font-medium text-slate-800">{row.name}</span>
                  <span className="min-w-0 flex-1 truncate font-mono text-xs text-slate-400">{row.url}</span>
                  {row.api_token_set && <span className="rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-700">token</span>}
                  <label className="flex cursor-pointer items-center gap-1.5 text-xs text-slate-500">
                    <input type="checkbox" checked={row.enabled} disabled={busy} onChange={() => toggle(row)} className="accent-blue-700" />
                    启用
                  </label>
                  <button onClick={() => runTest(row.id)} disabled={t?.running}
                    className="rounded border border-blue-300 px-2 py-1 text-xs text-blue-700 hover:bg-blue-50 disabled:opacity-50">
                    {t?.running ? '测试中…' : '测试'}
                  </button>
                  <button onClick={() => setEditing({ id: row.id, name: row.name, url: row.url, api_token: '' })}
                    className="rounded border border-slate-300 px-2 py-1 text-xs text-slate-600 hover:bg-slate-50">
                    编辑
                  </button>
                  <button onClick={() => remove(row)} disabled={busy}
                    className="rounded border border-red-200 px-2 py-1 text-xs text-red-600 hover:bg-red-50 disabled:opacity-50">
                    删除
                  </button>
                </div>

                {t?.result && (
                  <div className={`mt-2 rounded-md border px-3 py-2 text-xs ${t.result.ok ? 'border-green-200 bg-green-50 text-green-800' : 'border-red-200 bg-red-50 text-red-700'}`}>
                    {t.result.ok ? (
                      <>
                        <p className="font-medium">连通，{t.result.tools.length} 个工具：</p>
                        <ul className="mt-1 space-y-0.5">
                          {t.result.tools.map((tool) => (
                            <li key={tool.name} className="truncate">
                              <span className="font-mono">{tool.name}</span>
                              {tool.description && <span className="ml-2 opacity-70">{tool.description.slice(0, 60)}</span>}
                            </li>
                          ))}
                        </ul>
                      </>
                    ) : (
                      <p className="font-medium">连接失败：{t.result.error}</p>
                    )}
                  </div>
                )}
              </li>
            )
          })}
          {!servers.length && <li className="px-4 py-10 text-center text-sm text-slate-400">暂无 MCP 服务，点击「+ 新增」</li>}
        </ul>
      </div>

      <p className="mt-3 text-xs text-slate-400">
        变更（新增/启用/停用/删除）在下一条消息生效；已建立的连接不会即时断开，随进程重启释放。
      </p>
    </div>
  )
}
