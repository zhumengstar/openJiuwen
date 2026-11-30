import { useEffect, useRef, useState } from 'react'
import ReactMarkdown from 'react-markdown'
import remarkGfm from 'remark-gfm'
import { createSession, deleteSession, getMessages, getSessions, streamChat } from '../api'
import type { ChatMessage, ChatSession, Customer, Product, ToolEvent } from '../types'
import ProductPicker from './ProductPicker'

interface Props {
  customer: Customer | null
}

type PickerMode = 'analysis' | 'compare'

const SKILL_CHIPS: { label: string; message?: string; picker?: PickerMode }[] = [
  { label: '📊 客户分析', message: '请对当前客户做一次全面的客户分析（资产负债、风险偏好、持仓结构），给出结论与建议。' },
  { label: '💡 推荐理由', message: '请针对系统为当前客户维护的推荐产品（客户数据中的 recommendedProducts）逐一生成推荐理由说明：适当性验证结论、三条推荐理由、风险提示。若客户暂无推荐产品，请直接说明，不要自行挑选产品。' },
  { label: '💬 推荐话术', message: '请为当前客户的推荐产品（客户数据中的 recommendedProducts）生成营销话术：短信/企微各三条、消保检查结果（适当性三适当）、触达策略。严格遵守金融消保要求，不承诺收益、不保本。若客户暂无推荐产品，请直接说明，不要自行挑选产品。' },
  { label: '📈 产品分析', picker: 'analysis' },
  { label: '⚖️ 产品对比', picker: 'compare' },
]

export default function ChatPanel({ customer }: Props) {
  const [sessions, setSessions] = useState<ChatSession[]>([])
  const [activeId, setActiveId] = useState<string | null>(null)
  const [messages, setMessages] = useState<ChatMessage[]>([])
  const [input, setInput] = useState('')
  const [busy, setBusy] = useState(false)
  const [pickerMode, setPickerMode] = useState<PickerMode | null>(null)
  const abortRef = useRef<AbortController | null>(null)
  const bottomRef = useRef<HTMLDivElement>(null)

  // 客户切换 → 加载其会话
  useEffect(() => {
    if (!customer) return
    setSessions([])
    setActiveId(null)
    setMessages([])
    getSessions(customer.id).then((list) => {
      const active = (list || []).filter((s) => s.status === 'active')
      setSessions(active)
      if (active.length) selectSession(active[0])
    })
  }, [customer?.id])

  useEffect(() => { bottomRef.current?.scrollIntoView({ behavior: 'smooth' }) }, [messages])

  async function selectSession(s: ChatSession) {
    setActiveId(s.id)
    try {
      const list = await getMessages(s.id) as unknown as ChatMessage[]
      setMessages((list || []).map((m) => ({ ...m })))
    } catch {
      setMessages([])
    }
  }

  async function newSession() {
    if (!customer || busy) return
    const s = await createSession(customer.id, `会话 ${new Date().toLocaleTimeString('zh-CN', { hour: '2-digit', minute: '2-digit' })}`)
    setSessions((prev) => [s, ...prev])
    setActiveId(s.id)
    setMessages([])
  }

  /** 删除会话 tab：删的是当前会话时自动切到剩下的第一个（没有则清空消息区） */
  async function removeSession(s: ChatSession) {
    if (busy || !window.confirm(`删除会话「${s.title}」？聊天记录将一并删除，不可恢复。`)) return
    try {
      await deleteSession(s.id)
    } catch (e) {
      window.alert(`删除失败：${e}`)
      return
    }
    setSessions(sessions.filter((x) => x.id !== s.id))
    if (activeId === s.id) {
      const rest = sessions.filter((x) => x.id !== s.id)
      if (rest[0]) void selectSession(rest[0])
      else {
        setActiveId(null)
        setMessages([])
      }
    }
  }

  /** 弹框选定产品 → 拼装分析/对比 prompt 发送 */
  function confirmPicker(products: Product[]) {
    const mode = pickerMode
    setPickerMode(null)
    if (!products.length) return
    const label = (p: Product) => `「${p.name}」（代码 ${p.code}）`
    if (mode === 'analysis') {
      send(`请对产品 ${label(products[0])} 做一次产品分析：先基于产品信息回答核心要素，再输出关键指标 Markdown 表格，最后给出 150 字以内的产品综述。`)
    } else {
      send(`请对比以下产品：${products.map(label).join('、')}。请从产品类型、风险等级、收益、期限、起投金额、费率等维度输出对比表格，并结合当前客户的持仓情况给出适配建议。`)
    }
  }

  async function send(text: string) {
    const message = text.trim()
    if (!message || !customer || busy) return
    setInput('')
    setBusy(true)
    // 没有会话时自动新建（点技能 chip / 直接输入都可能发生在建会话之前）
    let sid = activeId
    if (!sid) {
      const s = await createSession(customer.id, '会话')
      setSessions((prev) => [s, ...prev])
      setActiveId(s.id)
      sid = s.id
    }
    const controller = new AbortController()
    abortRef.current = controller
    setMessages((prev) => [...prev, { role: 'user', content: message }])

    // 流式占位 assistant 消息
    let assistant: ChatMessage = { role: 'assistant', content: '', reasoning: '', tool_calls: [], streaming: true }
    setMessages((prev) => [...prev, assistant])
    const update = (fn: (m: ChatMessage) => ChatMessage) => {
      assistant = fn(assistant)
      setMessages((prev) => prev.map((m, i) => (i === prev.length - 1 ? assistant : m)))
    }

    try {
      await streamChat(sid, message, {
        signal: controller.signal,
        onEvent: (evt) => {
          if (evt.type === 'text') update((m) => ({ ...m, content: m.content + evt.text }))
          else if (evt.type === 'reasoning') update((m) => ({ ...m, reasoning: (m.reasoning || '') + evt.text }))
          else if (evt.type === 'tool_call') update((m) => ({ ...m, tool_calls: [...(m.tool_calls || []), evt.tool] }))
          else if (evt.type === 'final') update((m) => ({ ...m, content: evt.content || m.content }))
          else if (evt.type === 'error') update((m) => ({ ...m, content: m.content + `\n\n> ⚠️ ${evt.error}` }))
          else if (evt.type === 'done') update((m) => ({ ...m, streaming: false }))
        },
      })
    } catch (e) {
      if ((e as Error).name !== 'AbortError') update((m) => ({ ...m, content: m.content + `\n\n> ⚠️ 连接中断: ${e}` }))
    } finally {
      update((m) => ({ ...m, streaming: false }))
      setBusy(false)
      abortRef.current = null
    }
  }

  if (!customer) {
    return (
      <div className="flex h-full items-center justify-center text-slate-400">← 请先选择客户</div>
    )
  }

  return (
    <div className="flex h-full flex-col">
      {/* 会话 Tab 栏 */}
      <div className="flex items-center gap-1 border-b border-slate-200 px-3 pt-2">
        {sessions.map((s) => (
          <div
            key={s.id}
            className={`group/tab flex max-w-44 items-center gap-0.5 rounded-t px-3 py-1.5 text-sm ${activeId === s.id ? 'border border-b-white border-slate-200 bg-white font-medium text-blue-700' : 'text-slate-500 hover:text-slate-700'}`}
          >
            <button onClick={() => selectSession(s)} className="max-w-36 truncate" title={s.title}>
              {s.title}
            </button>
            <button
              onClick={() => removeSession(s)}
              className="rounded px-1 text-xs text-slate-400 opacity-0 transition-opacity hover:bg-slate-200 hover:text-red-500 group-hover/tab:opacity-100"
              title="删除会话"
            >
              ✕
            </button>
          </div>
        ))}
        <button
          onClick={newSession}
          className="ml-1 rounded border border-dashed border-slate-300 px-2 py-0.5 text-sm text-slate-500 hover:border-blue-400 hover:text-blue-600"
          title="新建会话（不继承旧对话，仅保留客户长期记忆）"
        >
          ＋ 新会话
        </button>
      </div>

      {/* 消息流 */}
      <div className="flex-1 overflow-y-auto px-4 py-3">
        {!messages.length && (
          <div className="mt-8 text-center text-sm text-slate-400">
            开始与财富助理 Agent 对话，数据将实时来自客户/产品系统
          </div>
        )}
        {messages.map((m, i) => (
          <MessageBubble key={i} msg={m} />
        ))}
        <div ref={bottomRef} />
      </div>

      {/* 技能快捷 + 输入区 */}
      <div className="border-t border-slate-200 p-3">
        <div className="mb-2 flex flex-wrap gap-2">
          {SKILL_CHIPS.map((chip) => (
            <button
              key={chip.label}
              disabled={busy}
              onClick={() => (chip.picker ? setPickerMode(chip.picker) : send(chip.message!))}
              className="rounded-full border border-blue-200 bg-blue-50 px-3 py-1 text-xs text-blue-700 hover:bg-blue-100 disabled:opacity-50"
            >
              {chip.label}
            </button>
          ))}
        </div>
        <div className="flex gap-2">
          <textarea
            value={input}
            onChange={(e) => setInput(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                e.preventDefault()
                send(input)
              }
            }}
            rows={2}
            placeholder={`对 ${customer.name} 的会话输入消息…（Enter 发送）`}
            className="w-full resize-none rounded border border-slate-300 px-3 py-2 text-sm focus:border-blue-500 focus:outline-none"
          />
          {busy ? (
            <button onClick={() => abortRef.current?.abort()} className="rounded bg-red-500 px-4 text-sm text-white hover:bg-red-600">停止</button>
          ) : (
            <button onClick={() => send(input)} disabled={!input.trim()} className="rounded bg-blue-600 px-4 text-sm text-white hover:bg-blue-700 disabled:opacity-50">发送</button>
          )}
        </div>
      </div>

      {/* 产品分析/对比 选择弹框 */}
      {pickerMode && (
        <ProductPicker
          mode={pickerMode}
          onClose={() => setPickerMode(null)}
          onConfirm={confirmPicker}
        />
      )}
    </div>
  )
}

function MessageBubble({ msg }: { msg: ChatMessage }) {
  if (msg.role === 'user') {
    return (
      <div className="mb-3 flex justify-end">
        <div className="max-w-[80%] whitespace-pre-wrap rounded-lg bg-blue-600 px-3 py-2 text-sm text-white">{msg.content}</div>
      </div>
    )
  }
  return (
    <div className="mb-4">
      <div className="max-w-[92%] rounded-lg bg-slate-100 px-3 py-2 text-sm text-slate-800 [&_p]:my-1 [&_ul]:my-1 [&_li]:my-0.5 [&_table]:my-2 [&_table]:w-full [&_table]:border-collapse [&_th]:border [&_th]:border-slate-300 [&_th]:bg-slate-50 [&_th]:px-2 [&_th]:py-1 [&_th]:text-left [&_td]:border [&_td]:border-slate-200 [&_td]:px-2 [&_td]:py-1 [&_td]:align-top [&_pre]:my-1 [&_pre]:overflow-x-auto">
        {(msg.reasoning || '').trim() && <ReasoningBlock text={msg.reasoning!} streaming={msg.streaming} />}
        {(msg.tool_calls || []).length > 0 && <ToolBlock tools={msg.tool_calls!} />}
        {msg.content
          ? <ReactMarkdown remarkPlugins={[remarkGfm]}>{msg.content}</ReactMarkdown>
          : msg.streaming && <span className="inline-block animate-pulse text-slate-400">思考中…</span>}
      </div>
    </div>
  )
}

function ReasoningBlock({ text, streaming }: { text: string; streaming?: boolean }) {
  const [open, setOpen] = useState(true) // 默认展开，流式可见
  const preRef = useRef<HTMLPreElement>(null)
  // 流式输出时推理区自动滚到最新内容
  useEffect(() => {
    if (open && streaming && preRef.current) preRef.current.scrollTop = preRef.current.scrollHeight
  }, [text, open, streaming])
  return (
    <div className="mb-2 rounded border border-slate-200 bg-white/60">
      <button onClick={() => setOpen(!open)} className="w-full px-2 py-1 text-left text-xs text-slate-500 hover:text-slate-700">
        {open ? '▼' : '▶'} 思考过程{streaming && <span className="ml-1 animate-pulse">…</span>}
      </button>
      {open && <pre ref={preRef} className="max-h-60 overflow-y-auto whitespace-pre-wrap px-3 pb-2 text-xs text-slate-500">{text}</pre>}
    </div>
  )
}

function ToolBlock({ tools }: { tools: ToolEvent[] }) {
  const [open, setOpen] = useState(false)
  const shortName = (n: string) => n.replace(/^mcp_[^_]+_/, '').replace(/_/g, ' ')
  return (
    <div className="mb-2 rounded border border-emerald-200 bg-emerald-50/60">
      <button onClick={() => setOpen(!open)} className="w-full px-2 py-1 text-left text-xs text-emerald-700 hover:text-emerald-900">
        {open ? '▼' : '▶'} 🔧 工具调用 ×{tools.length}
      </button>
      {open && (
        <div className="space-y-1 px-3 pb-2">
          {tools.map((t, i) => (
            <div key={i} className="text-xs text-emerald-800">
              <span className="font-medium">{t.phase === 'start' ? '→' : '←'} {shortName(t.name)}</span>
              {t.preview && <pre className="mt-0.5 max-h-40 overflow-y-auto whitespace-pre-wrap text-emerald-700/80">{t.preview.slice(0, 500)}</pre>}
            </div>
          ))}
        </div>
      )}
    </div>
  )
}
