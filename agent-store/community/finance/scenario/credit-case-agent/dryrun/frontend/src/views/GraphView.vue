<template>
  <div class="tab-page graph-page">
    <div class="panel-card graph-card">
      <div class="graph-head">
        <div class="panel-title">关联图谱（借款人 × 股东 × 实际控制人 × 案件）</div>
        <el-segmented v-model="mode" :options="modeOptions" size="small" />
      </div>
      <div class="graph-scroll">
        <div class="graph-body">
          <svg :width="width" :height="height">
            <!-- 案件 → 借款人 档案边 -->
            <line
              v-for="a in layout.archive"
              :key="a.key"
              :x1="a.x1" :y1="a.y1" :x2="a.x2" :y2="a.y2"
              class="g-arch"
            />
            <!-- 实体关系边（互保双向合并为一条，金额只标一次） -->
            <g v-for="l in layout.edges" :key="l.linkId" class="g-edge" :class="{ hot: l.hot }">
              <line
                :x1="l.x1" :y1="l.y1" :x2="l.x2" :y2="l.y2"
                :class="`rel-${l.relation}`"
              />
              <text :x="l.lx" :y="l.ly" class="g-edge-label" :class="`rel-text-${l.relation}`">
                {{ l.label }}
              </text>
              <title>{{ l.tip }}</title>
            </g>
            <!-- 节点 -->
            <g
              v-for="nd in layout.nodes"
              :key="nd.id"
              class="g-node"
              :class="{ focus: nd.kind === 'case' && nd.caseId === caseId }"
              :transform="`translate(${nd.x},${nd.y})`"
              @click="nd.kind === 'case' && openCase(nd.caseId)"
            >
              <circle v-if="nd.kind === 'case'" r="30" class="g-ring" :class="`ring-${nd.riskLevel}`" />
              <circle :r="nd.r" :class="`n-${nd.kind}`" />
              <text v-if="nd.kind === 'case'" :y="-(nd.r + 10)" class="g-sub">{{ nd.sub }}</text>
              <text :y="nd.r + 16" class="g-label">{{ nd.label }}</text>
              <title>{{ nd.tip }}</title>
            </g>
          </svg>
          <div class="graph-legend">
            <div class="legend-row">
              <span><i class="dot dot-case"></i>案件</span>
              <span><i class="dot dot-borrower"></i>借款人</span>
              <span><i class="dot dot-shareholder"></i>股东</span>
              <span><i class="dot dot-controller"></i>实际控制人</span>
            </div>
            <div class="legend-row">
              <span><i class="line ln-shareholder"></i>持股</span>
              <span><i class="line ln-actual_controller"></i>实际控制</span>
              <span><i class="line ln-guarantee"></i>担保</span>
              <span><i class="line ln-mutual_guarantee"></i>互保</span>
              <span><i class="line ln-counterparty"></i>交易对手</span>
            </div>
          </div>
        </div>
      </div>
      <div class="graph-note">{{ note }}</div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="graph-head">
        <div class="panel-title">风险传染扫描（高风险案件 → 共享实体一跳关联）</div>
        <el-button size="small" type="primary" :loading="scanning" @click="runScan">
          执行传染扫描
        </el-button>
      </div>
      <div class="panel-body">
        <template v-if="scan">
          <div class="scan-summary">
            触发 {{ scan.triggered.length }} 条（新增 {{ scan.newlyAdded }} · 已存在 {{ scan.existing }}）
            <el-divider direction="vertical" />
            未触发 {{ scan.notTriggered.length }} 条
            <span class="scan-time">扫描于 {{ shortTs(scan.scannedAt) }}</span>
          </div>
          <div v-for="(t, i) in scan.triggered" :key="`t-${i}`" class="scan-row">
            <el-tag size="small" :type="t.status === 'added' ? 'danger' : 'info'">
              {{ t.status === 'added' ? '新增提醒' : '已存在' }}
            </el-tag>
            <span class="scan-src">{{ t.sourceCaseId }}</span>
            <span class="scan-arrow">→</span>
            <el-link type="primary" :underline="false" @click="goInbox(t.targetCaseId)">
              {{ t.targetCaseId }} 收件箱
            </el-link>
            <span class="scan-detail">
              共享实体 {{ t.sharedEntities.join('、') }}（{{ relTexts(t.relations) }}）
            </span>
          </div>
          <div v-for="(t, i) in scan.notTriggered" :key="`n-${i}`" class="scan-row muted">
            {{ t.sourceCaseId || '—' }} {{ t.targetCaseId ? `→ ${t.targetCaseId}` : '' }}：{{ t.reason }}
          </div>
        </template>
        <div v-else class="empty-hint">
          尚未执行扫描：以高风险案件为源，沿共享实体一跳生成"待核实线索"提醒（幂等落箱，不冒充已核实事实）
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">关联簇（敞口与联动风险）</div>
      <div class="panel-body">
        <div v-if="!clusters.length" class="empty-hint">暂无关联簇</div>
        <div v-for="cl in clusters" :key="cl.clusterId" class="cluster-row">
          <el-tag size="small" :type="riskTag(cl.contagionRisk)">
            传染风险{{ riskText(cl.contagionRisk) }}
          </el-tag>
          <span class="cluster-cases">
            {{ cl.caseIds.map((id) => ({ id, label: caseLabel(id) })).map((c) => c.label).join('、') }}
          </span>
          <span class="cluster-num">敞口 {{ fmtWan(cl.exposure) }}</span>
          <span class="cluster-num">高风险 {{ cl.highRiskCount }} 案</span>
          <span class="cluster-note">{{ cl.note }}</span>
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">跨案线索（共行业 / 共区域 聚合）</div>
      <div class="panel-body">
        <div v-if="!crossGroups.length" class="empty-hint">暂无可聚合的跨案关联</div>
        <div v-for="g in crossGroups" :key="g.key" class="cross-row">
          <el-tag size="small" type="info">{{ g.dim }}</el-tag>
          <span class="cross-val">{{ g.value }}</span>
          <span class="cross-cases">{{ g.cases.map((c) => c.caseId).join('、') }}</span>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { api } from '@/api'
import { riskText } from '@/composables'

const props = defineProps({ caseId: { type: String, required: true } })

const graph = ref(null)
const mode = ref('all')
const scanning = ref(false)
const scan = ref(null)
const width = 980
const height = 500
let timer = null

const REL_TEXT = {
  shareholder: '持股', actual_controller: '实际控制', guarantee: '担保',
  mutual_guarantee: '互保', counterparty: '交易对手', shared_entity: '共享实体',
}

const modeOptions = computed(() => [
  { label: '全图', value: 'all' },
  { label: `${props.caseId} 一跳`, value: 'hop' },
])

function idsOf(e) {
  if (e.caseIds && e.caseIds.length) return e.caseIds
  return e.caseId ? [e.caseId] : []
}

function shortName(s, len = 10) {
  return s && s.length > len ? `${s.slice(0, len)}…` : s || ''
}

function fmtWan(v) {
  if (v == null) return '—'
  return `${(v / 10000).toLocaleString('zh-CN', { maximumFractionDigits: 1 })} 万元`
}

function shortTs(ts) {
  return ts ? ts.replace('T', ' ').slice(5, 16) : ''
}

function relTexts(rels) {
  return (rels || []).map((r) => REL_TEXT[r] || r).join('、')
}

function riskTag(level) {
  return { high: 'danger', medium: 'warning', low: 'success' }[level] || 'info'
}

function caseLabel(id) {
  const c = (graph.value?.cases || []).find((x) => x.caseId === id)
  return c ? `${id}（${shortName(c.borrower, 8)}）` : id
}

const note = computed(() => graph.value?.note || '')
const clusters = computed(() => graph.value?.clusters || [])

// 布局：案件外圈；实体按锚定案件扇形展开；多案实体（共享股东）放质心方向靠中心
const layout = computed(() => {
  const g = graph.value
  if (!g) return { nodes: [], edges: [], archive: [] }
  const cx = width / 2
  const cy = height / 2
  const R = 168
  const pos = new Map()
  const nodes = []

  const cs = g.cases || []
  const total = cs.length || 1
  const casePos = new Map()
  cs.forEach((c, i) => {
    const ang = (2 * Math.PI * i) / total - Math.PI / 2
    const x = cx + R * Math.cos(ang)
    const y = cy + R * Math.sin(ang)
    casePos.set(c.caseId, { ang, x, y })
    pos.set(`case-${c.caseId}`, { x, y })
    nodes.push({
      id: `case-${c.caseId}`, kind: 'case', caseId: c.caseId,
      label: c.caseId, sub: riskText(c.riskLevel), riskLevel: c.riskLevel,
      x, y, r: 24,
      tip: `${c.caseId} ${c.borrower}\n${riskText(c.riskLevel)} · ${fmtWan(c.amount)} · ${c.industry}`,
    })
  })

  const ents = (g.entities || []).filter((e) => e.type !== 'case')
  const entById = new Map(ents.map((e) => [e.entityId, e]))
  const singles = ents.filter((e) => idsOf(e).length <= 1)
  const multis = ents.filter((e) => idsOf(e).length > 1)
  const byAnchor = new Map()
  singles.forEach((e) => {
    const a = idsOf(e)[0]
    if (!casePos.has(a)) return
    if (!byAnchor.has(a)) byAnchor.set(a, [])
    byAnchor.get(a).push(e)
  })
  const pushEnt = (e, x, y) => {
    pos.set(e.entityId, { x, y })
    nodes.push({
      id: e.entityId, kind: e.type, label: shortName(e.name, 10),
      x, y, r: e.type === 'borrower' ? 15 : 12,
      tip: [e.name, e.note, `关联案件：${idsOf(e).join('、')}`].filter(Boolean).join('\n'),
    })
  }
  byAnchor.forEach((group, anchor) => {
    const ap = casePos.get(anchor)
    group.forEach((e, idx) => {
      const ang = ap.ang + (idx - (group.length - 1) / 2) * 0.38
      const t = e.type === 'borrower' ? 0.72 : 0.5
      pushEnt(e, cx + R * t * Math.cos(ang), cy + R * t * Math.sin(ang))
    })
  })
  multis.forEach((e, idx) => {
    const pts = idsOf(e).map((id) => casePos.get(id)).filter(Boolean)
    let ang = -Math.PI / 2
    if (pts.length) {
      const mx = pts.reduce((s, p) => s + p.x, 0) / pts.length
      const my = pts.reduce((s, p) => s + p.y, 0) / pts.length
      ang = Math.atan2(my - cy, mx - cx)
    }
    const off = (idx - (multis.length - 1) / 2) * 0.5
    const t = 0.34
    pushEnt(e, cx + R * t * Math.cos(ang + off), cy + R * t * Math.sin(ang + off))
  })

  // 合并互保双向边：同一无序实体对 + 同关系只画一条，金额标一次
  const seen = new Map()
  const rawEdges = []
  ;(g.links || []).forEach((l) => {
    const key = `${l.relation}|${[l.source, l.target].sort().join('->')}`
    if (seen.has(key)) {
      seen.get(key).bidirectional = true
      return
    }
    const entry = { ...l, bidirectional: false }
    seen.set(key, entry)
    rawEdges.push(entry)
  })

  const focus = props.caseId
  let visNodes = nodes
  let edges = rawEdges
  let caseIds = null
  let entIds = null
  if (mode.value === 'hop') {
    entIds = new Set(ents.filter((e) => idsOf(e).includes(focus)).map((e) => e.entityId))
    edges = rawEdges.filter((l) => entIds.has(l.source) || entIds.has(l.target))
    edges.forEach((l) => {
      entIds.add(l.source)
      entIds.add(l.target)
    })
    caseIds = new Set([focus])
    entIds.forEach((id) => idsOf(entById.get(id) || {}).forEach((cid) => caseIds.add(cid)))
    edges.forEach((l) => (l.cases || []).forEach((cid) => caseIds.add(cid)))
    visNodes = nodes.filter((nd) =>
      nd.kind === 'case' ? caseIds.has(nd.caseId) : entIds.has(nd.id))
  }

  // 档案边（案件 → 借款人实体）：只画可见两端
  const archive = []
  ;(g.relations || []).forEach((r, i) => {
    if (r.type !== '借款人') return
    const a = pos.get(r.from)
    const b = pos.get(r.to)
    if (!a || !b) return
    const fromCase = String(r.from).replace(/^case-/, '')
    const entId = String(r.to)
    if (caseIds && !caseIds.has(fromCase)) return
    if (entIds && !entIds.has(entId)) return
    archive.push({ key: `ar-${i}`, x1: a.x, y1: a.y, x2: b.x, y2: b.y })
  })

  const viewEdges = edges
    .filter((l) => pos.get(l.source) && pos.get(l.target))
    .map((l) => {
      const a = pos.get(l.source)
      const b = pos.get(l.target)
      const parts = [l.bidirectional ? '互保' : l.relationLabel]
      if (l.ratio != null) parts.push(`${Math.round(l.ratio * 100)}%`)
      if (l.amount != null) parts.push(fmtWan(l.amount))
      return {
        ...l,
        x1: a.x, y1: a.y, x2: b.x, y2: b.y,
        lx: (a.x + b.x) / 2, ly: (a.y + b.y) / 2 - 5,
        label: parts.join(' '),
        hot: (l.cases || []).includes(focus),
        tip: [
          `${l.sourceName} → ${l.targetName}（${l.relationLabel}${l.bidirectional ? '，双向互保' : ''}）`,
          l.sourceNote, l.note, `涉及案件：${(l.cases || []).join('、')}`,
        ].filter(Boolean).join('\n'),
      }
    })
  return { nodes: visNodes, edges: viewEdges, archive }
})

const crossGroups = computed(() => {
  if (!graph.value) return []
  const groups = []
  const by = (key, dim) => {
    const m = new Map()
    ;(graph.value.cases || []).forEach((c) => {
      if (!c[key]) return
      if (!m.has(c[key])) m.set(c[key], [])
      m.get(c[key]).push(c)
    })
    m.forEach((v, k) => {
      if (v.length > 1) groups.push({ key: `${dim}-${k}`, dim, value: k, cases: v })
    })
  }
  by('industry', '行业')
  by('region', '区域')
  return groups
})

function openCase(id) {
  window.dispatchEvent(new CustomEvent('go-tab', {
    detail: { tab: 'investigation', caseId: id },
  }))
}

function goInbox(id) {
  window.dispatchEvent(new CustomEvent('go-tab', {
    detail: { tab: 'postloan', caseId: id },
  }))
}

async function runScan() {
  scanning.value = true
  try {
    scan.value = await api.post('/api/graph/contagion-scan')
    ElMessage.success(`传染扫描完成：新增 ${scan.value.newlyAdded} 条提醒`)
  } catch (e) {
    ElMessage.error(e.message)
  } finally {
    scanning.value = false
  }
}

async function load() {
  try {
    graph.value = await api.get('/api/graph')
  } catch {
    /* ignore */
  }
}

onMounted(() => {
  load()
  timer = setInterval(load, 10000)
})
onBeforeUnmount(() => clearInterval(timer))
</script>

<style scoped>
.graph-page { display: block; }
.graph-card { overflow: hidden; }
.graph-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}
.graph-scroll { overflow-x: auto; }
.graph-body { position: relative; min-width: 980px; }
.g-arch { stroke: #e4e7ed; stroke-width: 1; }
.rel-shareholder { stroke: #409eff; stroke-width: 1.6; }
.rel-actual_controller { stroke: #9254de; stroke-width: 1.6; }
.rel-guarantee { stroke: #e6a23c; stroke-width: 1.6; }
.rel-mutual_guarantee { stroke: #f56c6c; stroke-width: 2.4; }
.rel-counterparty { stroke: #c0c4cc; stroke-width: 1.2; stroke-dasharray: 5 4; }
.g-edge { cursor: help; }
.g-edge.hot > line { stroke-width: 3; }
.rel-text-shareholder { fill: #337ecc; }
.rel-text-actual_controller { fill: #7a50c9; }
.rel-text-guarantee { fill: #b88230; }
.rel-text-mutual_guarantee { fill: #f56c6c; font-weight: 600; }
.rel-text-counterparty { fill: #909399; }
.g-node { cursor: pointer; }
.g-node.focus .n-case { stroke: #303133; stroke-width: 3; }
.n-case { fill: #409eff; }
.n-borrower { fill: #79bbff; }
.n-shareholder { fill: #eebe77; }
.n-controller { fill: #ec809d; }
.g-ring { fill: none; stroke-width: 2; }
.ring-high { stroke: #f56c6c; }
.ring-medium { stroke: #e6a23c; }
.ring-low { stroke: #67c23a; }
.ring-unknown { stroke: #c0c4cc; }
.g-label {
  font-size: 11px;
  text-anchor: middle;
  fill: #303133;
}
.g-sub {
  font-size: 11px;
  font-weight: 600;
  text-anchor: middle;
}
.g-sub.ring-high, .g-sub.ring-medium, .g-sub.ring-low { fill: currentColor; }
.g-edge-label {
  font-size: 10px;
  text-anchor: middle;
}
.g-label, .g-sub, .g-edge-label {
  paint-order: stroke;
  stroke: #ffffff;
  stroke-width: 3px;
  stroke-linejoin: round;
}
.graph-legend {
  position: absolute;
  right: 10px;
  top: 8px;
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: #606266;
  background: #ffffffdd;
  padding: 6px 10px;
  border-radius: 4px;
}
.legend-row { display: flex; gap: 12px; }
.dot {
  display: inline-block;
  width: 10px;
  height: 10px;
  border-radius: 50%;
  margin-right: 4px;
  vertical-align: -1px;
}
.dot-case { background: #409eff; }
.dot-borrower { background: #79bbff; }
.dot-shareholder { background: #eebe77; }
.dot-controller { background: #ec809d; }
.line {
  display: inline-block;
  width: 16px;
  height: 0;
  border-top: 2px solid #909399;
  margin-right: 4px;
  vertical-align: 3px;
}
.ln-shareholder { border-top: 2px solid #409eff; }
.ln-actual_controller { border-top: 2px solid #9254de; }
.ln-guarantee { border-top: 2px solid #e6a23c; }
.ln-mutual_guarantee { border-top: 3px solid #f56c6c; }
.ln-counterparty { border-top: 2px dashed #c0c4cc; }
.graph-note {
  font-size: 12px;
  color: #909399;
  padding: 6px 12px;
  border-top: 1px dashed #ebeef5;
}
.scan-summary {
  font-size: 13px;
  color: #303133;
  margin-bottom: 6px;
  display: flex;
  align-items: center;
  gap: 8px;
}
.scan-time { color: #909399; font-size: 12px; margin-left: auto; }
.scan-row {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 0;
  border-bottom: 1px dashed #ebeef5;
  flex-wrap: wrap;
}
.scan-row.muted { color: #909399; font-size: 13px; }
.scan-src { font-weight: 600; color: #f56c6c; }
.scan-arrow { color: #909399; }
.scan-detail { color: #606266; font-size: 12px; }
.cluster-row {
  display: flex;
  align-items: baseline;
  gap: 12px;
  padding: 8px 0;
  border-bottom: 1px dashed #ebeef5;
  flex-wrap: wrap;
}
.cluster-cases { font-weight: 600; color: #303133; }
.cluster-num { color: #606266; font-size: 13px; }
.cluster-note { color: #909399; font-size: 12px; flex-basis: 100%; }
.cross-row {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 6px 0;
  border-bottom: 1px dashed #ebeef5;
}
.cross-val { font-weight: 600; }
.cross-cases { color: #909399; font-size: 13px; }
</style>
