import { useCallback, useEffect, useRef, useState } from 'react'
import {
  createSkill,
  deleteSkill,
  exportAllSkills,
  exportSkill,
  getSkill,
  importSkills,
  listSkills,
  updateSkill,
  type AdminSkill,
} from '../../api'

type EditorState = {
  mode: 'edit'
  name: string
  description: string
  content: string
} | { mode: 'none' }

/** 技能管理：左列表 + 右编辑器（SKILL.md 增删改，运行时真源是文件系统）。 */
export default function SkillsAdmin() {
  const [skills, setSkills] = useState<AdminSkill[]>([])
  const [editor, setEditor] = useState<EditorState>({ mode: 'none' })
  const [creating, setCreating] = useState(false)
  const [draft, setDraft] = useState({ name: '', description: '', content: '' })
  const [busy, setBusy] = useState(false)
  const [toast, setToast] = useState('')
  const fileRef = useRef<HTMLInputElement>(null)

  const refresh = useCallback(async () => {
    const r = await listSkills()
    setSkills(r.skills)
  }, [])

  useEffect(() => { refresh().catch(() => {}) }, [refresh])

  const flash = (msg: string) => {
    setToast(msg)
    setTimeout(() => setToast(''), 3000)
  }

  const open = async (name: string) => {
    setCreating(false)
    const d = await getSkill(name)
    setEditor({ mode: 'edit', name, description: d.description, content: d.content })
  }

  const save = async () => {
    if (editor.mode !== 'edit') return
    if (!editor.description.trim()) { flash('description 不能为空'); return }
    setBusy(true)
    try {
      await updateSkill(editor.name, { description: editor.description, content: editor.content })
      await refresh()
      flash(`已保存「${editor.name}」，下一条消息生效`)
    } catch (e) {
      flash(`保存失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const remove = async (name: string) => {
    if (!window.confirm(`确认删除技能「${name}」？该操作不可恢复。`)) return
    setBusy(true)
    try {
      await deleteSkill(name)
      if (editor.mode === 'edit' && editor.name === name) setEditor({ mode: 'none' })
      await refresh()
      flash(`已删除「${name}」`)
    } catch (e) {
      flash(`删除失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const create = async () => {
    if (!draft.name.trim() || !draft.description.trim()) { flash('名称和 description 必填'); return }
    setBusy(true)
    try {
      await createSkill(draft)
      setCreating(false)
      setDraft({ name: '', description: '', content: '' })
      await refresh()
      flash('已创建，下一条消息生效')
    } catch (e) {
      flash(`创建失败：${String(e)}`)
    } finally {
      setBusy(false)
    }
  }

  const exportOne = async (name: string) => {
    try {
      await exportSkill(name)
      flash(`已导出「${name}.zip」`)
    } catch (e) {
      flash(`导出失败：${String(e)}`)
    }
  }

  const exportAll = async () => {
    try {
      await exportAllSkills()
      flash('已导出全部技能（skills-export.zip）')
    } catch (e) {
      flash(`导出失败：${String(e)}`)
    }
  }

  const onImportFile = async (file: File) => {
    setBusy(true)
    try {
      let r = await importSkills(file, false)
      if (r.skipped.length) {
        if (window.confirm(`以下技能已存在：\n${r.skipped.join('、')}\n\n覆盖导入？（同名技能将被整体替换）`)) {
          r = await importSkills(file, true)
          r.skipped = []
        }
      }
      await refresh()
      const parts: string[] = []
      if (r.imported.length) parts.push(`已导入：${r.imported.join('、')}`)
      if (r.skipped.length) parts.push(`跳过（已存在）：${r.skipped.join('、')}`)
      flash(parts.join('；') || '未导入任何技能')
    } catch (e) {
      flash(`导入失败：${String(e)}`)
    } finally {
      setBusy(false)
      if (fileRef.current) fileRef.current.value = ''  // 允许重复选同一文件
    }
  }

  return (
    <div className="flex h-full">
      {/* 左：技能列表 */}
      <div className="flex w-80 shrink-0 flex-col border-r border-slate-200 bg-white">
        <div className="flex items-center justify-between border-b border-slate-100 px-3 py-2">
          <span className="text-sm font-semibold text-slate-700">技能（{skills.length}）</span>
          <div className="flex items-center gap-1.5">
            <input
              ref={fileRef}
              type="file"
              accept=".zip"
              className="hidden"
              onChange={(e) => {
                const f = e.target.files?.[0]
                if (f) onImportFile(f).catch(() => {})
              }}
            />
            <button
              onClick={() => fileRef.current?.click()}
              disabled={busy}
              className="rounded border border-slate-300 px-2 py-1 text-xs text-slate-600 hover:bg-slate-50 disabled:opacity-50"
            >
              导入
            </button>
            <button
              onClick={() => exportAll().catch(() => {})}
              disabled={busy || !skills.length}
              className="rounded border border-slate-300 px-2 py-1 text-xs text-slate-600 hover:bg-slate-50 disabled:opacity-50"
            >
              导出全部
            </button>
            <button
              onClick={() => { setCreating(true); setEditor({ mode: 'none' }) }}
              className="rounded bg-blue-700 px-2.5 py-1 text-xs text-white hover:bg-blue-800"
            >
              + 新建
            </button>
          </div>
        </div>
        <ul className="flex-1 overflow-y-auto p-2">
          {skills.map((s) => (
            <li key={s.name}>
              <button
                onClick={() => open(s.name).catch(() => {})}
                className={`w-full rounded-md px-2.5 py-2 text-left transition-colors ${
                  editor.mode === 'edit' && editor.name === s.name ? 'bg-blue-50 ring-1 ring-blue-200' : 'hover:bg-slate-50'
                }`}
              >
                <span className="block truncate text-sm font-medium text-slate-800">{s.name}</span>
                <span className="mt-0.5 block truncate text-xs text-slate-400">{s.description || '（无描述）'}</span>
              </button>
            </li>
          ))}
          {!skills.length && <li className="px-3 py-6 text-center text-sm text-slate-400">暂无技能</li>}
        </ul>
      </div>

      {/* 右：编辑区 */}
      <div className="min-w-0 flex-1 overflow-y-auto p-5">
        {toast && (
          <div className="mb-3 rounded-md border border-blue-200 bg-blue-50 px-3 py-2 text-sm text-blue-800">{toast}</div>
        )}

        {creating && (
          <div className="mb-5 rounded-lg border border-slate-200 bg-white p-4">
            <h3 className="mb-3 text-sm font-semibold text-slate-700">新建技能</h3>
            <div className="grid grid-cols-[7rem_1fr] items-center gap-x-3 gap-y-2">
              <label className="text-right text-sm text-slate-500">名称</label>
              <input
                value={draft.name}
                onChange={(e) => setDraft({ ...draft, name: e.target.value })}
                placeholder="如 product-analysis（自动转 kebab-case）"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
              <label className="text-right text-sm text-slate-500">description</label>
              <input
                value={draft.description}
                onChange={(e) => setDraft({ ...draft, description: e.target.value })}
                placeholder="触发时机描述（SkillUseRail 靠它决定是否注入）"
                className="rounded-md border border-slate-300 px-2 py-1.5 text-sm focus:border-blue-500 focus:outline-none"
              />
            </div>
            <textarea
              value={draft.content}
              onChange={(e) => setDraft({ ...draft, content: e.target.value })}
              placeholder="# 技能正文（Markdown，将写入 SKILL.md）"
              className="mt-3 h-48 w-full rounded-md border border-slate-300 p-2 font-mono text-xs leading-relaxed focus:border-blue-500 focus:outline-none"
            />
            <div className="mt-3 flex gap-2">
              <button disabled={busy} onClick={create} className="rounded bg-blue-700 px-3 py-1.5 text-sm text-white hover:bg-blue-800 disabled:opacity-50">创建</button>
              <button onClick={() => setCreating(false)} className="rounded border border-slate-300 px-3 py-1.5 text-sm text-slate-600 hover:bg-slate-50">取消</button>
            </div>
          </div>
        )}

        {editor.mode === 'edit' ? (
          <div className="rounded-lg border border-slate-200 bg-white p-4">
            <div className="mb-3 flex items-center justify-between">
              <h3 className="text-sm font-semibold text-slate-800">{editor.name}</h3>
              <div className="flex items-center gap-2">
                <button
                  onClick={() => exportOne(editor.name).catch(() => {})}
                  disabled={busy}
                  className="rounded border border-slate-300 px-2.5 py-1 text-xs text-slate-600 hover:bg-slate-50 disabled:opacity-50"
                >
                  导出
                </button>
                <button
                  onClick={() => remove(editor.name).catch(() => {})}
                  disabled={busy}
                  className="rounded border border-red-200 px-2.5 py-1 text-xs text-red-600 hover:bg-red-50 disabled:opacity-50"
                >
                  删除
                </button>
              </div>
            </div>
            <label className="mb-1 block text-xs text-slate-500">description（frontmatter）</label>
            <textarea
              value={editor.description}
              onChange={(e) => setEditor({ ...editor, description: e.target.value })}
              rows={2}
              className="w-full rounded-md border border-slate-300 p-2 text-sm focus:border-blue-500 focus:outline-none"
            />
            <label className="mb-1 mt-3 block text-xs text-slate-500">正文（Markdown）</label>
            <textarea
              value={editor.content}
              onChange={(e) => setEditor({ ...editor, content: e.target.value })}
              className="h-[26rem] w-full rounded-md border border-slate-300 p-3 font-mono text-xs leading-relaxed focus:border-blue-500 focus:outline-none"
            />
            <div className="mt-3 flex items-center gap-2">
              <button disabled={busy} onClick={save} className="rounded bg-blue-700 px-3 py-1.5 text-sm text-white hover:bg-blue-800 disabled:opacity-50">保存</button>
              <span className="text-xs text-slate-400">frontmatter 由服务端重建；保存后 agent 缓存清空</span>
            </div>
          </div>
        ) : (
          !creating && <div className="py-20 text-center text-sm text-slate-400">从左侧选择技能，或点击「+ 新建」</div>
        )}
      </div>
    </div>
  )
}
