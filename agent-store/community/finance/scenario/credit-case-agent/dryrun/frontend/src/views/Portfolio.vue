<template>
  <div class="tab-page">
    <div class="dash-row">
      <div class="stat-card">
        <div class="stat-value">{{ fmtAmount(totalExposure) }}</div>
        <div class="stat-label">在库敞口总额</div>
      </div>
      <div class="stat-card">
        <div class="stat-value" style="color: #f56c6c">{{ fmtAmount(highRiskExposure) }}</div>
        <div class="stat-label">高风险敞口</div>
      </div>
      <div class="stat-card">
        <div class="stat-value">{{ pct(highRiskExposure) }}</div>
        <div class="stat-label">高风险占比</div>
      </div>
      <div class="stat-card">
        <div class="stat-value">{{ totalCases }}</div>
        <div class="stat-label">在库案件</div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">行业大类敞口分布</div>
      <div class="panel-body">
        <div v-if="!industries.length" class="empty-hint">暂无数据</div>
        <div v-for="g in industries" :key="g.name" class="pf-row">
          <span class="pf-name">{{ g.name }}</span>
          <div class="pf-bar">
            <div class="pf-fill" :class="levelClass(g.level)" :style="{ width: pct(g.amountYuan) }">
              <span class="pf-inner">{{ fmtAmount(g.amountYuan) }}</span>
            </div>
          </div>
          <span class="pf-count">{{ g.caseCount }} 案 · {{ pct(g.amountYuan) }}</span>
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">区域敞口分布</div>
      <div class="panel-body">
        <div v-if="!regions.length" class="empty-hint">暂无数据</div>
        <div v-for="g in regions" :key="g.name" class="pf-row">
          <span class="pf-name">{{ g.name }}</span>
          <div class="pf-bar">
            <div class="pf-fill region" :class="levelClass(g.level)" :style="{ width: pct(g.amountYuan) }">
              <span class="pf-inner">{{ fmtAmount(g.amountYuan) }}</span>
            </div>
          </div>
          <span class="pf-count">{{ g.caseCount }} 案 · {{ pct(g.amountYuan) }}</span>
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">产品敞口分布</div>
      <div class="panel-body">
        <div v-if="!products.length" class="empty-hint">暂无数据</div>
        <div v-for="g in products" :key="g.name" class="pf-row">
          <span class="pf-name">{{ g.name }}</span>
          <div class="pf-bar">
            <div class="pf-fill product" :class="levelClass(g.level)" :style="{ width: pct(g.amountYuan) }">
              <span class="pf-inner">{{ fmtAmount(g.amountYuan) }}</span>
            </div>
          </div>
          <span class="pf-count">{{ g.caseCount }} 案 · {{ pct(g.amountYuan) }}</span>
        </div>
      </div>
    </div>

    <div class="panel-card" style="margin-top: 12px">
      <div class="panel-title">集中度预警（后端统一口径：≥2 案且 60% 高阈值 / 35% 中阈值）</div>
      <div class="panel-body">
        <div v-if="!alerts.length" class="empty-hint">暂无集中度预警</div>
        <el-alert
          v-for="(a, i) in alerts"
          :key="i"
          :title="a.message"
          :type="a.level === 'high' ? 'error' : 'warning'"
          :closable="false"
          style="margin-bottom: 8px"
        />
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { api } from '@/api'
import { fmtAmount } from '@/composables'

/** G12：组合风险统一消费后端 /api/portfolio 三维口径（行业大类/区域/产品，
 * 集中度阈值 60%/35% 且 ≥2 案），不再前端自行分组计算 */
const pf = ref(null)
let timer = null

const totalExposure = computed(() => pf.value?.totalExposure || 0)
const highRiskExposure = computed(() => pf.value?.highRiskExposure || 0)
const totalCases = computed(() => pf.value?.totalCases || 0)
const industries = computed(() => pf.value?.industries || [])
const regions = computed(() => pf.value?.regions || [])
const products = computed(() => pf.value?.products || [])
const alerts = computed(() => pf.value?.concentrationAlerts || [])

function pct(v) {
  const total = pf.value?.totalExposure || 0
  if (!total) return '0%'
  return `${((v / total) * 100).toFixed(1)}%`
}
function levelClass(level) {
  return { high: 'lvl-high', medium: 'lvl-medium' }[level] || ''
}

async function load() {
  try {
    pf.value = await api.get('/api/portfolio')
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
.dash-row {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
}
.stat-card {
  flex: 1;
  min-width: 150px;
  background: #fff;
  border: 1px solid #e4e7ed;
  border-radius: 8px;
  padding: 14px 16px;
  text-align: center;
}
.stat-value {
  font-size: 22px;
  font-weight: 700;
  color: #303133;
}
.stat-label {
  margin-top: 4px;
  font-size: 12px;
  color: #909399;
}
.pf-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 10px;
}
.pf-name {
  width: 160px;
  font-size: 13px;
  color: #303133;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.pf-bar {
  flex: 1;
  height: 22px;
  background: #f0f2f5;
  border-radius: 4px;
  overflow: hidden;
}
.pf-fill {
  height: 100%;
  background: linear-gradient(90deg, #409eff, #79bbff);
  border-radius: 4px;
  min-width: 60px;
  display: flex;
  align-items: center;
  padding-left: 8px;
}
.pf-fill.region {
  background: linear-gradient(90deg, #337ecc, #53a8ff);
}
.pf-fill.product {
  background: linear-gradient(90deg, #529b2e, #95d475);
}
.pf-fill.lvl-high {
  background: linear-gradient(90deg, #c45656, #f89898);
}
.pf-fill.lvl-medium {
  background: linear-gradient(90deg, #b88230, #ebb863);
}
.pf-inner {
  font-size: 12px;
  color: #fff;
  white-space: nowrap;
}
.pf-count {
  width: 50px;
  font-size: 12px;
  color: #909399;
  text-align: right;
}
</style>
