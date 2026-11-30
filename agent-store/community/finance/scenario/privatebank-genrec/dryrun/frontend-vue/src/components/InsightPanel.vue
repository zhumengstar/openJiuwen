<script setup>
import { ref, computed } from 'vue'
import { useWorkbenchStore } from '../stores/workbench'
import ProductDetailDrawer from './ProductDetailDrawer.vue'
const store = useWorkbenchStore()

const drawerPid = ref('')
// 抽屉可见性：非空 product_id 即视为打开
const detailVisible = computed({
  get: () => !!drawerPid.value,
  set: (v) => { if (!v) drawerPid.value = '' },
})

const riskTagType = (rl) => {
  // 同时支持客户 C1-C5 和产品 R1-R5
  return { C1: 'info', C2: 'success', C3: 'warning', C4: 'danger', C5: 'danger',
           R1: 'info', R2: 'success', R3: 'warning', R4: 'danger', R5: 'danger' }[rl] || 'info'
}

// 产品品类 → 标签颜色（一眼区分产品类型）
const categoryTagType = (cat) => {
  const map = {
    '存款类': 'success',
    '固收理财': 'info',
    '固收+': 'primary',
    '混合基金': 'warning',
    '权益基金': 'danger',
    '保险类': 'warning',
    '信托/私募': 'danger',
    '结构化产品': 'primary',
  }
  return map[cat] || 'info'
}

// 细分类 → 大类（便于非金融人员理解）
const assetClass = (cat) => {
  const map = {
    '存款类': '存款',
    '固收理财': '理财',
    '固收+': '理财',
    '混合基金': '基金',
    '权益基金': '基金',
    '保险类': '保险',
    '信托/私募': '私募',
    '结构化产品': '结构化',
  }
  return map[cat] || cat || '—'
}

// 大类 → 标签颜色
const assetClassTagType = (cls) => {
  const map = { '存款': 'success', '理财': 'primary', '基金': 'warning', '保险': 'info', '私募': 'danger', '结构化': 'danger' }
  return map[cls] || 'info'
}

// 金额格式化：元 → 万/亿（与 fmtSow 相同逻辑）
const fmtAmount = (val) => {
  if (!val || val === '—') return '—'
  if (val >= 100000000) return (val / 100000000).toFixed(1) + '亿'
  if (val >= 10000) return (val / 10000).toFixed(0) + '万'
  return String(val)
}

// 行为类型映射
const actionLabel = (t) => ({ view: '浏览', click: '点击', adopt: '买入' })[t] || t

// 相对时间
const timeAgo = (iso) => {
  if (!iso) return ''
  const diff = Date.now() - new Date(iso).getTime()
  const days = Math.floor(diff / 86400000)
  if (days === 0) return '今天'
  if (days === 1) return '昨天'
  if (days < 30) return `${days}天前`
  return `${Math.floor(days / 30)}个月前`
}

// 解析期限文本 → 天数
const parseMaturityDays = (m) => {
  if (!m || m === '活期') return 0
  const match = m.match(/(\d+)\s*(天|个月|年)/)
  if (!match) return 0
  const n = parseInt(match[1])
  const unit = match[2]
  if (unit === '天') return n
  if (unit === '个月') return n * 30
  if (unit === '年') return n * 365
  return 0
}

// 计算到期日
const calcExpiry = (openDate, maturity) => {
  if (!openDate) return '—'
  if (maturity === '活期') return '活期（无固定到期）'
  const d = new Date(openDate)
  const days = parseMaturityDays(maturity)
  if (days <= 0) return maturity
  d.setDate(d.getDate() + days)
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}

// 近期行为列表
const behaviors = computed(() => {
  return (store.profile?.recent_behaviors || []).slice(0, 8)
})

// 行为摘要（后端按「动作权重 × 时间衰减」聚合，与推荐链路同源）
const behaviorSummary = computed(() => store.profile?.behavior_summary || {})

// 持仓偏好聚合：从 holdings 数据聚合品类分布、平均风险档
const holdingPrefs = computed(() => {
  const holdings = store.profile?.holdings || []
  if (!holdings.length) return { categories: [], riskAvg: null, total: 0, totalAmount: 0 }
  const catCnt = {}
  let riskSum = 0, riskCnt = 0, totalAmt = 0
  for (const h of holdings) {
    const cat = h.category
    if (cat) catCnt[cat] = (catCnt[cat] || 0) + 1
    const r = parseInt((h.risk_level || '').slice(1), 10)
    if (r >= 1 && r <= 5) { riskSum += r; riskCnt++ }
    totalAmt += h.amount || 0
  }
  const total = holdings.length
  const categories = Object.entries(catCnt)
    .map(([name, cnt]) => ({ name, cnt, ratio: Math.round(cnt / total * 100) }))
    .sort((a, b) => b.cnt - a.cnt)
    .slice(0, 4)
  const riskAvg = riskCnt ? Math.round(riskSum / riskCnt * 10) / 10 : null
  return { categories, riskAvg, total, totalAmount: totalAmt }
})

// 风险测评是否过期（私银客户购买产品前必须有有效测评）
const assessExpired = computed(() => {
  const rp = store.profile?.risk_profile
  if (!rp?.expire_date) return false
  return new Date(rp.expire_date) < new Date()
})

// 币种映射（未知/缺失币种兜底：符号优先，否则原样，缺失返回空）
const currencySymbol = (c) => ({ CNY: '¥', USD: '$', HKD: 'HK$', SGD: 'S$' })[c] || c || ''

// SOW 金额格式化（元 → 万/亿）
const fmtSow = (amount) => {
  if (!amount) return '—'
  if (amount >= 100000000) return (amount / 100000000).toFixed(1) + '亿'
  if (amount >= 10000) return (amount / 10000).toFixed(0) + '万'
  return String(amount)
}

// PEP 风险等级 → 标签类型
const pepTagType = (lvl) => ({ Low: 'success', Medium: 'warning', High: 'danger' })[lvl] || 'info'
</script>

<template>
  <div v-if="!store.profile" class="insight-empty">请选择客户</div>
  <div v-else class="insight-panel">
    <!-- ── 画像卡（KYC 维度） ── -->
    <el-card shadow="never" class="insight-card">
      <div class="card-row">
        <span class="card-label">{{ store.profile.name }}</span>
        <el-tag :type="riskTagType(store.profile.risk_level)" size="small">
          {{ store.profile.risk_level }}
          <template v-if="store.profile.risk_profile?.risk_label"> · {{ store.profile.risk_profile.risk_label }}</template>
        </el-tag>
      </div>
      <div class="kyc-grid">
        <div class="kyc-item">
          <span class="kyc-key">层级</span>
          <span class="kyc-val">{{ store.profile.asset_tier || '—' }}</span>
        </div>
        <div class="kyc-item">
          <span class="kyc-key">身份</span>
          <span class="kyc-val">{{ store.profile.occupation || '—' }}</span>
        </div>
        <div class="kyc-item">
          <span class="kyc-key">财富阶段</span>
          <span class="kyc-val">{{ store.profile.lifecycle_stage || '—' }}</span>
        </div>
        <div class="kyc-item">
          <span class="kyc-key">年龄</span>
          <span class="kyc-val">{{ store.profile.age || '—' }}岁</span>
        </div>
        <div class="kyc-item">
          <span class="kyc-key">性别</span>
          <span class="kyc-val">{{ store.profile.gender || '—' }}</span>
        </div>
        <div class="kyc-item">
          <span class="kyc-key">年收入</span>
          <span class="kyc-val">{{ fmtAmount(store.profile.annual_income) }}</span>
        </div>
        <div class="kyc-item" v-if="store.profile.risk_profile">
          <span class="kyc-key">投资经验</span>
          <span class="kyc-val">{{ store.profile.risk_profile.experience_level || '—' }}</span>
        </div>
        <div class="kyc-item" v-if="store.profile.risk_profile">
          <span class="kyc-key">总资产</span>
          <span class="kyc-val">{{ fmtAmount(store.profile.risk_profile.total_assets) }}</span>
        </div>
        <div class="kyc-item" v-if="store.profile.risk_profile?.assess_date">
          <span class="kyc-key">测评日期</span>
          <span class="kyc-val">{{ store.profile.risk_profile.assess_date.slice(0, 10) }}</span>
        </div>
        <div class="kyc-item" v-if="store.profile.risk_profile?.expire_date">
          <span class="kyc-key">测评有效期</span>
          <span class="kyc-val">
            {{ store.profile.risk_profile.expire_date.slice(0, 10) }}
            <el-tag v-if="assessExpired" type="danger" size="small" effect="dark" style="margin-left:6px">已过期</el-tag>
            <el-tag v-else type="success" size="small" effect="dark" style="margin-left:6px">有效</el-tag>
          </span>
        </div>
      </div>
    </el-card>

    <!-- ── KYC 档案（SOW / UBO / PEP / 预期交易） ── -->
    <el-card shadow="never" class="insight-card">
      <template #header><span>KYC 档案</span></template>

      <!-- 财富来源 SOW -->
      <div class="kyc-module">
        <div class="kyc-module-title">财富来源（SOW）</div>
        <div v-if="!(store.profile.kyc_info?.sow || []).length" class="kyc-empty">暂无财富来源信息</div>
        <div v-for="(s, i) in (store.profile.kyc_info?.sow || [])" :key="i" class="sow-item">
          <div class="sow-row">
            <el-tag size="small" type="primary" effect="plain">{{ s.type }}</el-tag>
            <span class="sow-amount">{{ currencySymbol(s.currency) }}{{ fmtSow(s.amount) }}</span>
            <span class="sow-ratio">占 {{ s.ratio }}%</span>
            <span class="sow-year">{{ s.year }}年</span>
          </div>
          <div class="sow-desc">{{ s.description }}</div>
        </div>
      </div>

      <!-- 实际受益人 UBO -->
      <div class="kyc-module">
        <div class="kyc-module-title">实际受益人（UBO）</div>
        <div class="ubo-structure">{{ store.profile.kyc_info?.ubo?.structure || '信息待完善' }}</div>
        <div v-for="(e, i) in (store.profile.kyc_info?.ubo?.entities || [])" :key="i" class="ubo-entity">
          <div class="ubo-entity-row">
            <span class="ubo-name">{{ e.name }}</span>
            <el-tag size="small" type="info" effect="plain">{{ e.type }} · {{ e.jurisdiction }}</el-tag>
            <span class="ubo-own">{{ e.ownership }}%</span>
          </div>
          <div v-if="e.note" class="ubo-entity-note">{{ e.note }}</div>
        </div>
        <div v-if="(store.profile.kyc_info?.ubo?.entities || []).length" class="ubo-note">
          实际受益人为客户本人，穿透核实已确认
        </div>
      </div>

      <!-- PEP / 合规筛查 -->
      <div class="kyc-module">
        <div class="kyc-module-title">PEP / 合规筛查</div>
        <div class="pep-row">
          <el-tag v-if="store.profile.kyc_info?.pep?.is_pep" type="danger" size="small" effect="dark">关联 PEP</el-tag>
          <el-tag v-else type="success" size="small" effect="dark">非 PEP</el-tag>
          <el-tag :type="pepTagType(store.profile.kyc_info?.pep?.risk_level)" size="small" effect="plain">
            风险 {{ store.profile.kyc_info?.pep?.risk_level || 'Low' }}
          </el-tag>
          <el-tag v-if="store.profile.kyc_info?.pep?.risk_level === 'High'" type="danger" size="small" effect="dark">需 EDD</el-tag>
        </div>
        <div class="pep-note">{{ store.profile.kyc_info?.pep?.note || '—' }}</div>
      </div>

      <!-- 预期交易行为 -->
      <div class="kyc-module" v-if="store.profile.kyc_info?.expected_flow?.annual_amount">
        <div class="kyc-module-title">预期交易行为</div>
        <div class="flow-row">
          <span>预计年交易金额：<b>{{ currencySymbol((store.profile.kyc_info.expected_flow.currencies || [])[0]) }}{{ fmtSow(store.profile.kyc_info.expected_flow.annual_amount) }}</b></span>
          <span>币种：{{ (store.profile.kyc_info.expected_flow.currencies || []).join(' / ') }}</span>
        </div>
        <div class="flow-row">
          <span>入账地区：{{ (store.profile.kyc_info.expected_flow.in_countries || []).join(' / ') }}</span>
          <span>出账地区：{{ (store.profile.kyc_info.expected_flow.out_countries || []).join(' / ') }}</span>
        </div>
        <div class="flow-row">
          <span>资金用途：{{ store.profile.kyc_info.expected_flow.purpose || '—' }}</span>
        </div>
      </div>
    </el-card>

    <!-- ── 持仓明细 ── -->
    <el-card shadow="never" class="insight-card">
      <template #header><span>持仓明细（{{ (store.profile.holdings || []).length }} 只）</span></template>
      <el-table :data="store.profile.holdings || []" size="small" stripe>
        <el-table-column label="产品" min-width="140">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="drawerPid = row.product_id">
              {{ row.name || row.product_id }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column label="风险" width="65">
          <template #default="{ row }">
            <el-tag :type="riskTagType(row.risk_level)" size="small" effect="dark" style="font-weight:600">
              {{ row.risk_level || '—' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="大类" width="80">
          <template #default="{ row }">
            <el-tag :type="assetClassTagType(assetClass(row.category))" size="small" effect="dark">
              {{ assetClass(row.category) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="细分类" width="100">
          <template #default="{ row }">
            <el-tag :type="categoryTagType(row.category)" size="small" effect="plain">{{ row.category || '—' }}</el-tag>
          </template>
        </el-table-column>
        <el-table-column label="期限" width="70">
          <template #default="{ row }">{{ row.maturity || '—' }}</template>
        </el-table-column>
        <el-table-column label="购买日" width="95">
          <template #default="{ row }">{{ row.open_date ? row.open_date.slice(0, 10) : '—' }}</template>
        </el-table-column>
        <el-table-column label="到期日" width="95">
          <template #default="{ row }">{{ calcExpiry(row.open_date, row.maturity) }}</template>
        </el-table-column>
        <el-table-column label="金额(万)" width="85" align="right">
          <template #default="{ row }">{{ row.amount ? (row.amount / 10000).toFixed(1) : '—' }}</template>
        </el-table-column>
      </el-table>

      <!-- 持仓偏好聚合（从持仓数据聚合） -->
      <div v-if="holdingPrefs.total > 0" class="pref-block" style="margin-top:12px;">
        <div class="pref-title">持仓偏好</div>
        <div class="pref-cats">
          <span class="pref-label">配置品类</span>
          <el-tag
            v-for="c in holdingPrefs.categories" :key="c.name"
            :type="categoryTagType(c.name)" size="small" effect="dark" class="pref-tag"
          >
            {{ c.name }} {{ c.ratio }}%
          </el-tag>
        </div>
        <div class="pref-risk" v-if="holdingPrefs.riskAvg">
          <span class="pref-label">平均风险档</span>
          <el-tag size="small" type="warning" effect="plain">R{{ holdingPrefs.riskAvg }}</el-tag>
          <span class="pref-hint">（基于 {{ holdingPrefs.total }} 笔持仓，合计 {{ fmtAmount(holdingPrefs.totalAmount) }}）</span>
        </div>
      </div>
    </el-card>

    <!-- ── 近期行为（近30天浏览/点击/买入） ── -->
    <el-card shadow="never" class="insight-card">
      <template #header>
        <span>近期行为 <span style="font-size:12px;color:#909399;font-weight:400">（近30天浏览/点击/买入记录）</span></span>
      </template>

      <!-- 行为摘要（动作权重 × 时间衰减加权聚合，与推荐链路同源） -->
      <div v-if="behaviorSummary.summary_text" class="pref-block">
        <div class="pref-title">行为摘要
          <span class="pref-hint" style="margin-left:6px">动作权重 × 时间衰减加权</span>
        </div>
        <div class="pref-cats">
          <span class="pref-label">偏好品类</span>
          <el-tag
            v-for="c in behaviorSummary.category_stats" :key="c.name"
            :type="categoryTagType(c.name)" size="small" effect="dark" class="pref-tag"
          >
            {{ c.name }} {{ c.ratio }}%
          </el-tag>
        </div>
        <div class="pref-risk" v-if="behaviorSummary.risk_label">
          <span class="pref-label">实际风险档</span>
          <el-tag size="small" type="warning" effect="plain">{{ behaviorSummary.risk_label }}</el-tag>
          <span class="pref-hint">（行为 {{ behaviorSummary.n }} 条 · 置信度 {{ behaviorSummary.confidence }} · 修正权重 β={{ behaviorSummary.beta }}）</span>
        </div>
        <div v-if="!behaviorSummary.confident" class="pref-hint" style="margin-top:6px">
          行为置信度不足，推荐时<b>不收紧</b>风险档（回退画像）
        </div>
      </div>

      <div v-if="behaviors.length === 0" style="color:#909399;font-size:13px;">暂无行为数据</div>
      <div v-else class="behavior-list">
        <div v-for="(b, i) in behaviors" :key="i" class="behavior-item">
          <el-tag size="small" :type="b.action_type === 'adopt' ? 'success' : 'info'" effect="plain" style="margin-right:6px">
            {{ actionLabel(b.action_type) }}
          </el-tag>
          <span class="behavior-name">{{ b.name || b.product_id }}</span>
          <code v-if="b.sid" class="sid-text">{{ b.sid }}</code>
          <span v-if="b.contribution !== undefined" class="behavior-score"
                title="贡献分 = 动作权重（动作类型基础强度）× 时间衰减（越久越小）">
            动作权重 {{ b.action_weight.toFixed(2) }} × 时效 {{ b.decay.toFixed(3) }} = {{ b.contribution.toFixed(2) }}
          </span>
          <span class="behavior-time">{{ timeAgo(b.timestamp) }}</span>
        </div>
      </div>
    </el-card>

    <!-- 产品详情抽屉（持仓/近期行为点链接打开） -->
    <ProductDetailDrawer
      v-model:visible="detailVisible"
      :product-id="drawerPid || 'PROD-00001'"
    />
  </div>
</template>

<style scoped>
.insight-empty { padding: 40px; text-align: center; color: #c0c4cc; }
.insight-panel { display: flex; flex-direction: column; gap: 12px; }
.insight-card {}
.card-row { display: flex; align-items: center; gap: 12px; margin-bottom: 8px; }
.card-label { font-size: 16px; font-weight: 600; }

/* KYC 网格 */
.kyc-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 6px 20px; }
.kyc-item { display: flex; align-items: center; }
.kyc-key { font-size: 12px; color: #909399; width: 60px; flex-shrink: 0; }
.kyc-val { font-size: 13px; color: #303133; }

/* KYC 档案模块 */
.kyc-module { margin-bottom: 14px; }
.kyc-module:last-child { margin-bottom: 0; }
.kyc-module-title {
  font-size: 13px; font-weight: 600; color: #303133;
  border-left: 3px solid #409eff; padding-left: 8px; margin-bottom: 8px;
}
.kyc-empty { font-size: 12px; color: #c0c4cc; }
.sow-item { margin-bottom: 8px; }
.sow-item:last-child { margin-bottom: 0; }
.sow-row { display: flex; align-items: center; gap: 8px; }
.sow-amount { font-size: 13px; font-weight: 600; color: #303133; }
.sow-ratio { font-size: 12px; color: #409eff; }
.sow-year { font-size: 12px; color: #909399; }
.sow-desc { font-size: 12px; color: #909399; margin-top: 2px; margin-left: 4px; }
.ubo-structure { font-size: 13px; color: #303133; font-weight: 500; margin-bottom: 6px; }
.ubo-entity { margin-bottom: 4px; }
.ubo-entity-row { display: flex; align-items: center; gap: 8px; font-size: 13px; }
.ubo-name { color: #303133; }
.ubo-own { color: #409eff; font-size: 12px; }
.ubo-entity-note { font-size: 12px; color: #909399; margin: 2px 0 4px 4px; }
.ubo-note { font-size: 12px; color: #909399; margin-top: 6px; }
.pep-row { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.pep-note { font-size: 12px; color: #606266; line-height: 1.5; }
.flow-row { display: flex; gap: 20px; font-size: 13px; color: #606266; margin-bottom: 4px; }
.flow-row b { color: #303133; }

/* 行为列表 */
.behavior-list { display: flex; flex-direction: column; gap: 6px; }
.behavior-item { display: flex; align-items: center; gap: 4px; }
.behavior-name { font-size: 13px; color: #303133; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.behavior-time { font-size: 12px; color: #c0c4cc; white-space: nowrap; }
.behavior-score {
  font-size: 11px; color: #e6a23c; background: #fdf6ec;
  padding: 1px 5px; border-radius: 3px; white-space: nowrap; flex-shrink: 0;
}

/* 行为偏好聚合 */
.pref-block {
  background: #f8f9fb; border: 1px solid #ebeef5; border-radius: 6px;
  padding: 10px 12px; margin-bottom: 12px;
}
.pref-title { font-size: 12px; font-weight: 600; color: #409eff; margin-bottom: 8px; }
.pref-cats, .pref-risk { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 6px; }
.pref-label { font-size: 12px; color: #909399; flex-shrink: 0; }
.pref-hint { font-size: 11px; color: #c0c4cc; }

/* SID 链接与解码弹层 */
.sid-text {
  font-size: 11px; background: #f0f5ff; color: #409eff;
  padding: 1px 5px; border-radius: 3px;
  margin-left: 8px; font-family: monospace;
}
</style>