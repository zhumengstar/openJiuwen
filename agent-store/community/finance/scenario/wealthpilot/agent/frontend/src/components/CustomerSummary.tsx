import { useEffect, useState } from 'react'
import { resetImpression, streamFirstImpression } from '../api'
import type { ImpressionState } from '../api'
import type { CustomerSummary } from '../types'

const RISK_MAP: Record<string, string> = { '1': 'R1 低风险', '2': 'R2 较低', '3': 'R3 中等', '4': 'R4 较高', '5': 'R5 高' }

/** 序列色（已过 dataviz 校验，浅色模式）：环形图按固定槽位顺序取色 */
const DONUT_COLORS = ['#2a78d6', '#eb6834', '#1baf7a']
/** meter：填充 + 同族浅阶轨道 */
const SERIES = '#2a78d6'
const TRACK = '#cde2fb'

/** 金额中文紧凑格式：万元以上用「万」，否则千分位 */
function fmtMoney(v: number): string {
  if (!Number.isFinite(v)) return '—'
  if (v >= 100000000) return `${(v / 100000000).toFixed(2)}亿`
  if (v >= 10000) return `${(v / 10000).toFixed(v >= 100000 ? 1 : 2)}万`
  return v.toLocaleString('zh-CN', { maximumFractionDigits: 0 })
}

function Section({ title, extra, children }: { title: string; extra?: React.ReactNode; children: React.ReactNode }) {
  return (
    <section className="border-b border-slate-100 px-3 py-3">
      <div className="mb-2 flex items-center justify-between">
        <h3 className="text-xs font-semibold tracking-wide text-slate-500">{title}</h3>
        {extra}
      </div>
      {children}
    </section>
  )
}

function Field({ label, value }: { label: string; value: React.ReactNode }) {
  return (
    <div className="flex justify-between py-1.5 text-sm">
      <span className="text-slate-500">{label}</span>
      <span className="max-w-[60%] truncate text-right text-slate-800">{value ?? '—'}</span>
    </div>
  )
}

interface Holding {
  name: string
  value: number
  date: string
}

/** 持仓构成：环形图（part-to-whole，≤3 只直接展示，超出并入「其他」）。
 *  悬停切片/图例 → 中心数字切换为该产品占比，实现 per-mark tooltip。 */
function HoldingDonut({ holdings, total }: { holdings: Holding[]; total: number }) {
  const [hover, setHover] = useState<number | null>(null)
  const sorted = [...holdings].sort((a, b) => b.value - a.value)
  const top = sorted.slice(0, 3)
  const rest = sorted.slice(3)
  const slices = top.map((h, i) => ({ ...h, color: DONUT_COLORS[i] }))
  if (rest.length) {
    slices.push({
      name: `其他 ${rest.length} 只`,
      value: rest.reduce((s, h) => s + h.value, 0),
      date: '',
      color: '#94a3b8',
    })
  }
  const active = hover != null ? slices[hover] : null
  const R = 15.9155 // 周长≈100，用百分比直接算 dasharray
  let cum = 0
  return (
    <div className="flex items-center gap-4">
      <div className="relative h-28 w-28 shrink-0">
        <svg viewBox="0 0 42 42" className="h-full w-full -rotate-90">
          {/* 占比 <2% 的切片画不出 2px 间隙，退化为底环 */}
          <circle cx="21" cy="21" r={R} fill="none" stroke="#f1f5f9" strokeWidth="6" />
          {slices.map((s, i) => {
            const pct = total > 0 ? (s.value / total) * 100 : 0
            // 切片间 2px 表面间隙（周长百分比）；占比过小的切片不扣间隙，避免 len 超过自身占比盖到下一片
            const gap = pct > 1 ? Math.min(pct * 0.5, 1.6) : 0
            const len = Math.max(pct - gap, 0.4)
            const offset = 25 - cum // 25 起点在 12 点方向
            cum += pct
            return (
              <circle
                key={i}
                cx="21"
                cy="21"
                r={R}
                fill="none"
                stroke={s.color}
                strokeWidth={hover === i ? 7 : 6}
                strokeDasharray={`${len} ${100 - len}`}
                strokeDashoffset={offset}
                className="cursor-pointer transition-[stroke-width]"
                onMouseEnter={() => setHover(i)}
                onMouseLeave={() => setHover(null)}
              >
                <title>{`${s.name} ¥${fmtMoney(s.value)}（${total > 0 ? ((s.value / total) * 100).toFixed(1) : '0'}%）`}</title>
              </circle>
            )
          })}
        </svg>
        {/* 中心：默认总市值，悬停切换为该产品占比 */}
        <div className="pointer-events-none absolute inset-0 flex flex-col items-center justify-center text-center">
          <span className="max-w-full truncate px-2 text-[10px] text-slate-400">{active ? active.name : '持仓市值'}</span>
          <span className="text-sm font-semibold text-slate-800">
            {active && total > 0 ? `${((active.value / total) * 100).toFixed(1)}%` : `¥${fmtMoney(total)}`}
          </span>
        </div>
      </div>
      <ul className="min-w-0 flex-1 space-y-2 self-center">
        {slices.map((s, i) => (
          <li
            key={i}
            onMouseEnter={() => setHover(i)}
            onMouseLeave={() => setHover(null)}
            className={`cursor-default rounded px-1 py-0.5 ${hover === i ? 'bg-slate-50' : ''}`}
          >
            <div className="flex items-center gap-1.5">
              <span className="h-2 w-2 shrink-0 rounded-full" style={{ backgroundColor: s.color }} />
              <span
                className="truncate text-xs text-slate-700"
                title={s.date ? `${s.name}（${s.date} 起）` : s.name}
              >
                {s.name}
              </span>
            </div>
            <div className="pl-3.5 text-xs tabular-nums">
              <span className="font-medium text-slate-800">¥{fmtMoney(s.value)}</span>
              <span className="ml-1.5 text-slate-400">{total > 0 ? `${((s.value / total) * 100).toFixed(0)}%` : ''}</span>
            </div>
          </li>
        ))}
      </ul>
    </div>
  )
}

/** 风险承受等级：R1-R5 meter（填充=当前等级，轨道同族浅阶） */
function RiskMeter({ level }: { level: number }) {
  const pct = (Math.min(Math.max(level, 1), 5) / 5) * 100
  return (
    <div>
      <div className="relative h-2 rounded-full" style={{ backgroundColor: TRACK }}>
        <div className="h-full rounded-full" style={{ width: `${pct}%`, backgroundColor: SERIES }} />
      </div>
      <div className="mt-1 flex justify-between text-xs">
        {['R1', 'R2', 'R3', 'R4', 'R5'].map((r, i) => (
          <span key={r} className={i + 1 === level ? 'font-semibold text-slate-700' : 'text-slate-400'}>{r}</span>
        ))}
      </div>
    </div>
  )
}

interface Props {
  summary: CustomerSummary
  customerId: number
}

/** 客户初印象：LLM 流式生成 200 字总结，放客户名下方（缓存命中即整段显示）。 */
function FirstImpression({ customerId }: { customerId: number }) {
  const [state, setState] = useState<ImpressionState>({ text: '', done: false })
  const [attempt, setAttempt] = useState(0)

  useEffect(() => {
    setState({ text: '', done: false }) // 切换客户先清空，避免闪现上一个客户的初印象
    return streamFirstImpression(customerId, setState)
  }, [customerId, attempt])

  return (
    <div className="mt-2 rounded-md bg-blue-50/70 px-2.5 py-2">
      <div className="mb-1 flex items-center gap-1.5">
        <span className="text-[10px] font-semibold tracking-wide text-blue-700">AI 初印象</span>
        <span className="text-[10px] text-slate-400">仅供参考</span>
        {!state.done && (
          <span className="text-[10px] text-blue-400">
            {state.text ? '生成中…' : '正在生成…'}
          </span>
        )}
      </div>
      {state.error ? (
        <p className="text-sm leading-relaxed text-red-500">
          生成失败
          <button onClick={() => { resetImpression(customerId); setAttempt((n) => n + 1) }} className="ml-2 text-blue-600 underline">
            重试
          </button>
        </p>
      ) : (
        <p className="text-sm leading-relaxed text-slate-700">
          {state.text}
          {!state.done && <span className="ml-0.5 animate-pulse">▍</span>}
        </p>
      )}
    </div>
  )
}

export default function CustomerSummaryPanel({ summary, customerId }: Props) {
  const { customer, assetInfo, activityInfo, stats, heldProducts, maturedProducts } = summary
  const risk = Number(customer.CUSTM_RSK_LVL_CD ?? 0) || 0
  const aum = Number(assetInfo?.AUM ?? 0)
  const holdings: Holding[] = heldProducts.map((p, i) => ({
    name: String(p.prd_nm ?? p.product_name ?? `#${i + 1}`),
    value: Number(p.BAL ?? p.current_value ?? 0) || 0,
    date: String(p.hld_dt ?? '').slice(0, 10),
  }))
  const matures = maturedProducts.map((p) => ({
    name: String(p.PRD_NM ?? p.product_name ?? ''),
    amount: Number(p.DUE_AMT ?? 0) || 0,
    date: String(p.DUE_DT ?? '').slice(0, 10),
  }))
  const total = stats.holdingValue || holdings.reduce((s, h) => s + h.value, 0)
  const openDate = String(customer.OPN_ACC_DT ?? '').slice(0, 10)

  return (
    <div className="flex h-full flex-col overflow-y-auto">
      {/* 客户卡头：姓名 + 客户号，下方 AI 初印象（流式） */}
      <div className="border-b border-slate-200 px-3 py-3">
        <div className="flex items-center justify-between">
          <div className="flex items-center gap-2">
            <span className="text-base font-semibold text-slate-800">{String(customer.CUST_NAME ?? '—')}</span>
            {customer.CUST_LVL_CD_label != null && (
              <span className="rounded bg-amber-100 px-1.5 py-0.5 text-xs text-amber-700">
                {String(customer.CUST_LVL_CD_label)}
              </span>
            )}
          </div>
          <span className="text-xs text-slate-400">{String(customer.CUST_NO ?? '')}</span>
        </div>
        <FirstImpression customerId={customerId} />
      </div>

      {/* KPI：AUM / 持仓市值为主指标，持仓数/到期数次级 */}
      <div className="grid grid-cols-2 gap-2 border-b border-slate-100 px-3 py-3">
        <div className="col-span-2 rounded-lg border border-slate-200 bg-slate-50 px-3 py-2.5">
          <p className="text-xs text-slate-500">金融资产规模（AUM）</p>
          <p className="mt-0.5 text-2xl font-semibold text-slate-900">¥{fmtMoney(aum)}</p>
        </div>
        <div className="col-span-2 rounded-lg border border-slate-200 bg-slate-50 px-3 py-2.5">
          <p className="text-xs text-slate-500">持仓总市值</p>
          <p className="mt-0.5 text-2xl font-semibold text-slate-900">
            ¥{fmtMoney(total)}
            <span className="ml-1 text-xs font-normal text-slate-400">{holdings.length} 只产品</span>
          </p>
        </div>
        <div className="rounded-lg border border-slate-200 px-3 py-2">
          <p className="text-xs text-slate-500">在持产品</p>
          <p className="text-lg font-semibold text-slate-800">{stats.heldCount}</p>
        </div>
        <div className="rounded-lg border border-slate-200 px-3 py-2">
          <p className="text-xs text-slate-500">已到期</p>
          <p className="text-lg font-semibold text-slate-800">{stats.maturedCount}</p>
        </div>
      </div>

      <Section title="风险承受等级" extra={<span className="text-xs text-slate-600">{RISK_MAP[String(risk)] ?? '—'}</span>}>
        {risk >= 1 ? <RiskMeter level={risk} /> : <p className="text-sm text-slate-400">未评估</p>}
      </Section>

      <Section title="持仓构成" extra={<span className="text-xs text-slate-400">单位：元</span>}>
        {holdings.length ? <HoldingDonut holdings={holdings} total={total} /> : <p className="text-sm text-slate-400">暂无在持产品</p>}
      </Section>

      {matures.length > 0 && (
        <Section title="到期记录">
          <ol className="relative ml-1 space-y-3 border-l border-slate-200 pl-3">
            {matures.map((m, i) => (
              <li key={i} className="relative">
                <span className="absolute -left-[17px] top-1.5 h-2 w-2 rounded-full bg-slate-300 ring-2 ring-white" />
                <div className="flex items-baseline justify-between gap-2">
                  <span className="truncate text-sm text-slate-700" title={m.name}>{m.name}</span>
                  <span className="shrink-0 text-sm tabular-nums text-slate-600">¥{fmtMoney(m.amount)}</span>
                </div>
                <p className="text-xs text-slate-400">{m.date} 到期</p>
              </li>
            ))}
          </ol>
        </Section>
      )}

      <Section title="基本信息">
        <div className="divide-y divide-slate-50">
          <Field label="性别" value={String(customer.性别 ?? customer.GNDR_CD_label ?? '—')} />
          <Field label="年龄" value={customer.AGE != null ? `${customer.AGE}岁` : '—'} />
          <Field label="职业" value={String(customer.occupation ?? '—')} />
          <Field label="手机号" value={String(customer.CUST_PHONE_NO ?? '—')} />
          <Field label="常住地" value={String(customer.NTV_PLC ?? '—')} />
          <Field label="开户日期" value={openDate || '—'} />
          <Field label="开户时长" value={customer["开户时长（年）"] != null ? `${customer["开户时长（年）"]} 年` : '—'} />
          <Field label="投资经验" value={String(customer.投资经验年限 ?? '—')} />
          <Field label="高学历客户" value={String(customer.是否高学历客户 ?? '—')} />
          <Field label="风险测评状态" value={String(customer.风险评估测评状态 ?? '—')} />
          <Field label="风险适配诊断" value={String(customer.风险适配诊断结果 ?? '—')} />
        </div>
      </Section>

      {(activityInfo && Object.keys(activityInfo).length > 0) && (
        <Section title="客户活跃度">
          <div className="divide-y divide-slate-50">
            <Field label="近6月有效联系" value={activityInfo.近6月有效联系总次数 != null ? `${Number(activityInfo.近6月有效联系总次数)} 次` : '—'} />
            <Field label="近30天APP访问" value={activityInfo.近30天APP访问总次数 != null ? `${Number(activityInfo.近30天APP访问总次数)} 次` : '—'} />
            <Field label="近6月消费" value={activityInfo.近6月消费总金额 != null ? `¥${fmtMoney(Number(activityInfo.近6月消费总金额))} / ${Number(activityInfo.近6月消费总笔数 ?? 0)} 笔` : '—'} />
          </div>
        </Section>
      )}
    </div>
  )
}
