import { useCallback, useEffect, useState } from 'react'
import {
  createModel,
  deleteModel,
  listModels,
  testModelDraft,
  testModelRow,
  updateModel,
  type ModelRow,
} from '../../api'

interface TestState {
  running: boolean
  result: { ok: boolean; latency_ms?: number; preview?: string; error?: string } | null
}

interface EditingState {
  id: number | null
  name: string
  base_url: string
  model: string
  token: string
  role: string
  thinking_budget: string
  max_tokens: string
}

const EMPTY_EDITING: EditingState = {
  id: null, name: '', base_url: '', model: '', token: '', role: 'main', thinking_budget: '1024', max_tokens: '8192',
}

const ROLE_OPTIONS = [
  { value: 'main', label: '主对话（会话/技能执行，thinking 开启）' },
  { value: 'impression', label: '初印象（短生成任务，thinking 关闭，首字快）' },
  { value: 'standby', label: '备用（仅保存，不启用）' },
]

const ROLE_BADGE: Record<string, string> = {
  main: 'bg-blue-50 text-blue-700',
  impression: 'bg-purple-50 text-purple-700',
  standby: 'bg-slate-100 text-slate-500',
}

/** 模型配置：CRUD + 行内连通性测试（风格与 MCP 管理页一致）。 */
export default function ModelAdmin() {
  const [models, setModels] = useState<ModelRow[]>([])
  const [tests, setTests] = useState<Record<number, TestState>>({})
  const [editing, setEditing] = useState<EditingState | null>(null)
  const [busy, setBusy] = useState(false)
  const [toast, setToast] = useState('')
  const [draftResult, setDraftResult] = useState<{ ok: boolean; latency_ms?: number; preview?: string; error?: string } | null>(null)

  const refresh = useCallback(async () => {
    const r = await listModels()
    setModels(r.models)
  }, [])

  useEffect(() => { refresh().catch(() => flash('加载模型列表失败')) }, [refresh])

  const flash = (msg: string) => {
    setToast(msg)
    setTimeout(() => setToast(''), 3000)
  }

  const runTest = async (row: ModelRow) => {
    setTests((t) => ({ ...t, [row.id]: { running: true, result: null } }))
    try {
      const result = await testModelRow(row.id)
      setTests((t) => ({ ...t, [row.id]: { running: false, result } }))
    } catch (e) {
      setTests((t) => ({ ...t, [row.id]: { running: false, result: { ok: false, error: String(e) } } }))
    }
  }

  const toggle = async (row: ModelRow) => {
    setBusy(true)
    try {
      await updateModel(row.id, { enabled: !row.enabled })
      await refresh()
      flash(row.enabled ? `已停用「${row.name}」，下一条消息生效` : `已启用「${row.name}」，下一条消息生效`)
    } catch (e) {
      flash(`操作失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const runDraftTest = async () => {
    if (!editing) return
    setBusy(true)
    setDraftResult(null)
    try {
      // token 留空时后端回落已存模型的 token（编辑场景只改了其他字段）
      const result = await testModelDraft({
        name: editing.name, base_url: editing.base_url, model: editing.model,
        role: editing.role, enabled: true,
        token: editing.token.trim(),
        model_id: editing.id ?? undefined,
        thinking_budget: Number(editing.thinking_budget) || 1024,
        max_tokens: Number(editing.max_tokens) || 8192,
      })
      setDraftResult(result)
    } catch (e) {
      setDraftResult({ ok: false, error: String(e) })
    } finally {
      setBusy(false)
    }
  }

  const save = async () => {
    if (!editing) return
    if (!editing.name.trim() || !editing.base_url.trim() || !editing.model.trim()) { flash('名称、Base URL、模型名必填'); return }
    setBusy(true)
    try {
      const payload = {
        name: editing.name.trim(),
        base_url: editing.base_url.trim(),
        model: editing.model.trim(),
        role: editing.role,
        enabled: true,
        thinking_budget: Number(editing.thinking_budget) || 1024,
        max_tokens: Number(editing.max_tokens) || 8192,
        ...(editing.token.trim() !== '' ? { token: editing.token.trim() } : {}),
      }
      if (editing.id == null) await createModel(payload)
      else await updateModel(editing.id, payload)
      setEditing(null)
      setDraftResult(null)
      await refresh()
      flash('已保存，下一条消息生效')
    } catch (e) {
      flash(`保存失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const remove = async (row: ModelRow) => {
    const warn = row.role === 'main'
      ? `确认删除「${row.name}」？它是当前主对话模型，删除后会话将回落 .env 配置（未配置则无法对话）。`
      : `确认删除「${row.name}」？`
    if (!window.confirm(warn)) return
    setBusy(true)
    try {
      await deleteModel(row.id)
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
          <h3 className="text-sm font-semibold text-slate-800">已配置模型（{models.length}）</h3>
          <button
            onClick={() => { setEditing({ ...EMPTY_EDITING }); setDraftResult(null) }}
            className="rounded bg-blue-700 px-2.5 py-1 text-xs text-white hover:bg-blue-800"
          >
            + 新增
          </button>
        </div>

        {editing && (
          <div className="border-b border-slate-100 bg-slate-50 px-4 py-3">
            <h4 className="mb-2 text-xs font-semibold text-slate-600">{editing.id == null ? '新增模型' : `编辑：${editing.name}`}</h4>
            <div className="grid grid-cols-[6rem_1fr] items-center gap-x-3 gap-y-2">
              <label className="text-right text-sm text-slate-500">名称</label>
              <input
                value={editing.name}
                onChange={(e) => setEditing({ ...editing, name: e.target.value })}
                placeholder="如：GLM 主力 / DeepSeek 轻量"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">Base URL</label>
              <input
                value={editing.base_url}
                onChange={(e) => setEditing({ ...editing, base_url: e.target.value })}
                placeholder="https://gateway.example.com/compatible（Anthropic 兼容网关）"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">模型名</label>
              <input
                value={editing.model}
                onChange={(e) => setEditing({ ...editing, model: e.target.value })}
                placeholder="如 __YOUR_MODEL_ID__"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">API Token</label>
              <input
                type="password"
                value={editing.token}
                onChange={(e) => setEditing({ ...editing, token: e.target.value })}
                placeholder={editing.id == null ? '网关 Bearer Token' : '留空 = 不修改'}
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">用途</label>
              <select
                value={editing.role}
                onChange={(e) => setEditing({ ...editing, role: e.target.value })}
                className="rounded-md border border-slate-300 bg-white px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              >
                {ROLE_OPTIONS.map((o) => <option key={o.value} value={o.value}>{o.label}</option>)}
              </select>
              <label className="text-right text-sm text-slate-500">Thinking</label>
              <input
                type="number"
                value={editing.thinking_budget}
                onChange={(e) => setEditing({ ...editing, thinking_budget: e.target.value })}
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">Max Tokens</label>
              <input
                type="number"
                value={editing.max_tokens}
                onChange={(e) => setEditing({ ...editing, max_tokens: e.target.value })}
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
            </div>
            <div className="mt-3 flex gap-2">
              <button disabled={busy} onClick={save} className="rounded bg-blue-700 px-3 py-1.5 text-sm text-white hover:bg-blue-800 disabled:opacity-50">保存</button>
              <button disabled={busy} onClick={runDraftTest} className="rounded border border-blue-300 px-3 py-1.5 text-sm text-blue-700 hover:bg-blue-50 disabled:opacity-50">测试连接（草稿）</button>
              <button onClick={() => { setEditing(null); setDraftResult(null) }} className="rounded border border-slate-300 px-3 py-1.5 text-sm text-slate-600 hover:bg-slate-100">取消</button>
            </div>
            {draftResult && (
              <div className={`mt-3 rounded-md border px-3 py-2 text-xs ${draftResult.ok ? 'border-green-200 bg-green-50 text-green-800' : 'border-red-200 bg-red-50 text-red-700'}`}>
                {draftResult.ok ? (
                  <>
                    <p className="font-medium">连接成功（{draftResult.latency_ms}ms）</p>
                    {draftResult.preview && <p className="mt-1 truncate opacity-80">模型回复：{draftResult.preview}</p>}
                  </>
                ) : (
                  <p className="font-medium">连接失败：{draftResult.error}</p>
                )}
              </div>
            )}
          </div>
        )}

        <ul className="divide-y divide-slate-100">
          {models.map((row) => {
            const t = tests[row.id]
            return (
              <li key={row.id} className="px-4 py-3">
                <div className="flex flex-wrap items-center gap-x-3 gap-y-1.5">
                  <span className={`h-2 w-2 shrink-0 rounded-full ${row.enabled ? 'bg-green-500' : 'bg-slate-300'}`} title={row.enabled ? '启用中' : '已停用'} />
                  <span className="text-sm font-medium text-slate-800">{row.name}</span>
                  <span className={`rounded px-1.5 py-0.5 text-xs ${ROLE_BADGE[row.role] ?? 'bg-slate-100 text-slate-500'}`}>{row.role_label}</span>
                  <span className="rounded bg-slate-100 px-1.5 py-0.5 font-mono text-xs text-slate-600">{row.model}</span>
                  {row.token_set && <span className="rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-700">token</span>}
                  <span className="min-w-0 flex-1 truncate font-mono text-xs text-slate-400">{row.base_url}</span>
                  <label className="flex cursor-pointer items-center gap-1.5 text-xs text-slate-500">
                    <input type="checkbox" checked={row.enabled} disabled={busy} onChange={() => toggle(row)} className="accent-blue-700" />
                    启用
                  </label>
                  <button onClick={() => runTest(row)} disabled={t?.running}
                    className="rounded border border-blue-300 px-2 py-1 text-xs text-blue-700 hover:bg-blue-50 disabled:opacity-50">
                    {t?.running ? '测试中…' : '测试'}
                  </button>
                  <button onClick={() => setEditing({
                    id: row.id, name: row.name, base_url: row.base_url, model: row.model,
                    token: '', role: row.role,
                    thinking_budget: String(row.thinking_budget), max_tokens: String(row.max_tokens),
                  })}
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
                        <p className="font-medium">连通（{t.result.latency_ms}ms）</p>
                        {t.result.preview && <p className="mt-1 truncate opacity-80">模型回复：{t.result.preview}</p>}
                      </>
                    ) : (
                      <p className="font-medium">连接失败：{t.result.error}</p>
                    )}
                  </div>
                )}
              </li>
            )
          })}
          {!models.length && (
            <li className="px-4 py-10 text-center text-sm text-slate-400">
              暂无模型，点击「+ 新增」配置第一个模型（至少需要一个「主对话」用途的模型）
            </li>
          )}
        </ul>
      </div>

      <p className="mt-3 text-xs text-slate-400">
        「主对话」和「初印象」用途各只生效一条（新增同用途自动顶替原模型）；变更保存后下一条消息生效。
        未配置「初印象」模型时短生成任务复用主对话模型（首字较慢）。网关需兼容 Anthropic 协议（Bearer 鉴权）。
      </p>
    </div>
  )
}
