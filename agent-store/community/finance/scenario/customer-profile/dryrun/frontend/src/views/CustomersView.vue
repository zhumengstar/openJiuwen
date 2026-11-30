<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, errText } from '@/api/client'
import type { CustomerBrief } from '@/api/types'
import { useCustomer } from '@/stores/customer'

const customerStore = useCustomer()
const items = ref<CustomerBrief[]>([])
const total = ref(0)
const q = ref('')
const tierFilter = ref('')
const ownerFilter = ref('')
const loading = ref(false)
const error = ref('')

// 工作台名单（客户检索/受控圈选/标签统计——首组）
const listTab = ref('list')

const qpCity = ref('')
const qpIntent = ref('')
const qpMinAum = ref('')
const qpResult = ref<Record<string, any> | null>(null)
const qpError = ref('')
const qpBusy = ref(false)
const intentOptions = [
  { value: 'retirement', label: '养老规划' },
  { value: 'education_fund', label: '教育金' },
  { value: 'wealth_growth', label: '财富增值' },
  { value: 'insurance_protection', label: '保险保障' },
  { value: 'asset_allocation', label: '资产配置' },
  { value: 'family_governance', label: '家庭治理' }
]

const statsResult = ref<Record<string, any> | null>(null)
const statsError = ref('')

async function runQueryPlan() {
  qpError.value = ''
  qpResult.value = null
  const filters: Array<Record<string, unknown>> = []
  if (qpCity.value) filters.push({ field: 'city', op: 'eq', value: qpCity.value })
  if (qpIntent.value) filters.push({ field: 'intent', op: 'eq', value: `intent:${qpIntent.value}` })
  if (qpMinAum.value) filters.push({ field: 'min_aum', op: 'ge', value: qpMinAum.value })
  if (!filters.length) {
    qpError.value = '请至少选择一个圈选条件（歧义需澄清，不默认高净值）'
    return
  }
  qpBusy.value = true
  try {
    qpResult.value = await api.post('/api/prospects/query-plans', {
      filters,
      sort: 'aum_desc',
      limit: 50,
      purpose: 'customer_service'
    })
  } catch (e) {
    qpError.value = errText(e)
  } finally {
    qpBusy.value = false
  }
}

async function loadStats() {
  statsError.value = ''
  try {
    statsResult.value = await api.get('/api/prospects/tag-stats')
  } catch (e) {
    statsResult.value = null
    statsError.value = errText(e)
  }
}

const tiers = computed(() => Array.from(new Set(items.value.map((c) => c.tier).filter(Boolean))) as string[])
const owners = computed(() => Array.from(new Set(items.value.map((c) => c.owner).filter(Boolean))) as string[])

async function load() {
  loading.value = true
  error.value = ''
  try {
    const params = q.value ? `?q=${encodeURIComponent(q.value)}` : ''
    const resp = await api.get<{ total: number; items: CustomerBrief[] }>(`/api/customers${params}`)
    items.value = resp.items
    total.value = resp.total
  } catch (e) {
    error.value = errText(e)
  } finally {
    loading.value = false
  }
}
onMounted(() => {
  load()
  loadStats()
})

const filtered = computed(() =>
  items.value.filter(
    (c) =>
      (!tierFilter.value || c.tier === tierFilter.value) && (!ownerFilter.value || c.owner === ownerFilter.value)
  )
)

function freshness(c: CustomerBrief): { cls: string; text: string } {
  // 新鲜度按数据日期距今判定，不只看非空——非空但过期同样不新鲜
  if (!c.aum_data_date) return { cls: 'pending', text: '待重算' }
  const ts = Date.parse(c.aum_data_date)
  if (Number.isNaN(ts)) return { cls: 'pending', text: '日期无效' }
  const days = Math.floor((Date.now() - ts) / 86400_000)
  if (days <= 30) return { cls: 'ok', text: `新鲜（${days}天前）` }
  if (days <= 90) return { cls: 'pending', text: `${days}天前` }
  return { cls: 'revoked', text: `过期（${days}天前）` }
}

function masked(v: string | null): string {
  // 金额脱敏由服务器决定（合规审计员返回 ***）；此处仅展示返回值
  return v ?? '—'
}

// 主框架内跳转（不再路由到独立页）——选中客户并切 360 Tab
const emit = defineEmits(['open-c360'])

function open(id: string) {
  customerStore.select(id)
  emit('open-c360')
}
</script>

<template>
  <div class="row spread" style="margin-bottom: 16px">
    <h2 style="margin: 0">客户列表</h2>
    <span class="small muted">可见客户 {{ total }} 户（已按当前角色与归属裁剪）</span>
  </div>

  <!-- 工作台名单 Tab（检索/圈选/标签统计） -->
  <div class="card" style="margin-bottom: 12px">
    <div class="row" style="gap: 8px; align-items: center; margin-bottom: 8px">
      <button :class="listTab === 'list' ? 'primary' : ''" @click="listTab = 'list'">客户列表</button>
      <button :class="listTab === 'plan' ? 'primary' : ''" @click="listTab = 'plan'">受控圈选</button>
      <button :class="listTab === 'stats' ? 'primary' : ''" @click="listTab = 'stats'">标签统计</button>
    </div>

    <!-- 受控圈选 -->
    <div v-if="listTab === 'plan'" class="plan-panel">
      <div class="row">
        <input v-model="qpCity" placeholder="城市（如 杭州）" style="width: 140px" />
        <select v-model="qpIntent">
          <option value="">当前有效意图（不限）</option>
          <option v-for="i in intentOptions" :key="i.value" :value="i.value">{{ i.label }}</option>
        </select>
        <input v-model="qpMinAum" placeholder="AUM 下限（如 1000000）" style="width: 180px" />
        <button class="primary" :disabled="qpBusy" @click="runQueryPlan">执行圈选</button>
      </div>
      <p v-if="qpError" class="error small">{{ qpError }}</p>
      <template v-if="qpResult">
        <p class="small muted">
          范围内 {{ qpResult.total_in_scope }} 户 · 命中 {{ qpResult.matched }} 户 · 返回 {{ qpResult.returned }} 户（计划版本
          {{ qpResult.plan_version }}，服务端白名单校验+确定性查询）
        </p>
        <table v-if="qpResult.items.length" style="margin-top: 6px">
          <thead>
            <tr><th>客户</th><th>城市</th><th>分层</th><th>AUM</th><th>入选原因</th></tr>
          </thead>
          <tbody>
            <tr v-for="i in qpResult.items" :key="i.id" class="clickable" @click="open(i.id)">
              <td><b>{{ i.name }}</b></td>
              <td>{{ i.city ?? '—' }}</td>
              <td>{{ i.tier ?? '—' }}</td>
              <td>{{ i.aum ?? '—' }} {{ i.aum_currency ?? '' }}</td>
              <td class="small muted">
                <div v-for="(r, idx) in i.matched_reasons" :key="idx">· {{ r }}</div>
              </td>
            </tr>
          </tbody>
        </table>
        <p v-else class="small muted" style="margin-top: 6px">无命中客户（无结果 ≠ 服务失败）</p>
        <p v-if="qpResult.excluded_examples?.length" class="small muted" style="margin-top: 4px">
          排除示例：{{ qpResult.excluded_examples.join('；') }}
        </p>
      </template>
    </div>

    <!-- 标签统计 -->
    <div v-else-if="listTab === 'stats'" class="plan-panel">
      <p v-if="statsError" class="error small">{{ statsError }}</p>
      <template v-if="statsResult">
        <p class="small muted">{{ statsResult.note }}</p>
        <div class="stats-grid">
          <div>
            <div class="tg-label">意图标签命中（当前有效）</div>
            <div v-for="g in statsResult.intent" :key="g.state_key" class="small" style="margin: 3px 0">
              <span class="badge blue">{{ g.label }}</span> × {{ g.customers }}
            </div>
            <p v-if="!statsResult.intent.length" class="small muted">暂无意图命中</p>
          </div>
          <div>
            <div class="tg-label">行为标签命中（当前有效）</div>
            <div v-for="g in statsResult.behavior" :key="g.state_key" class="small" style="margin: 3px 0">
              <span class="badge">{{ g.label }}</span> × {{ g.customers }}
            </div>
            <p v-if="!statsResult.behavior.length" class="small muted">暂无行为命中</p>
          </div>
        </div>
      </template>
    </div>
  </div>

  <!-- 客户列表（默认） -->
  <div v-show="listTab === 'list'">
    <div class="card">
      <div class="row">
        <input v-model="q" placeholder="搜索客户姓名 / 客户编号" style="width: 240px" @keyup.enter="load" />
        <button class="primary" @click="load">搜索客户</button>
        <select v-model="tierFilter">
          <option value="">全部分层</option>
          <option v-for="t in tiers" :key="t" :value="t">{{ t }}</option>
        </select>
        <select v-model="ownerFilter">
          <option value="">全部归属</option>
          <option v-for="o in owners" :key="o" :value="o">{{ o }}</option>
        </select>
        <button @click="load">刷新</button>
      </div>
    </div>

    <p v-if="error" class="error">{{ error }}</p>
    <p v-if="loading" class="muted">加载中…</p>

    <div v-else-if="filtered.length === 0" class="empty">暂无符合条件的客户</div>

    <div v-else class="card" style="padding: 0; overflow: hidden">
      <table>
        <thead>
          <tr>
            <th>客户姓名</th><th>客户编号</th><th>客户分层</th><th>本人 AUM</th><th>数据日期</th><th>风险等级</th><th>归属机构 / 客户经理</th><th>新鲜度</th><th></th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="c in filtered" :key="c.id" class="clickable" @click="open(c.id)">
            <td><b>{{ c.name }}</b></td>
            <td class="small muted">{{ c.id }}</td>
            <td><span v-if="c.tier" class="badge blue">{{ c.tier }}</span><span v-else>—</span></td>
            <td>{{ masked(c.aum) }} <span class="small muted">{{ c.aum_currency ?? '' }}</span></td>
            <td class="small">{{ c.aum_data_date ?? '—' }}</td>
            <td><span v-if="c.risk_level" class="badge" :class="c.risk_level === 'high' ? 'revoked' : 'ok'">{{ c.risk_level }}</span><span v-else>—</span></td>
            <td class="small">{{ c.owner }}</td>
            <td><span class="badge" :class="freshness(c).cls">{{ freshness(c).text }}</span></td>
            <td><span class="small">查看 360 →</span></td>
          </tr>
        </tbody>
      </table>
    </div>
    <p class="small muted" style="margin-top: 10px">点击任意客户行进入客户 360 详情；金额与字段按当前角色权限由服务器裁剪。</p>
  </div>
</template>

<style scoped>
.plan-panel { padding: 8px 0; }
.stats-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; margin-top: 8px; }
@media (max-width: 800px) { .stats-grid { grid-template-columns: 1fr; } }
</style>
