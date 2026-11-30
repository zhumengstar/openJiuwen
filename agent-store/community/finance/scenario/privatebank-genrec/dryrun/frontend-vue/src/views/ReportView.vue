<script setup>
import { ref, onMounted, computed } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { fetchReport, fetchCurrentUser } from '../api/client'
import VChart from 'vue-echarts'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { PieChart } from 'echarts/charts'
import { TitleComponent, TooltipComponent } from 'echarts/components'

use([CanvasRenderer, PieChart, TitleComponent, TooltipComponent])

const route = useRoute()
const router = useRouter()
const customerId = route.params.customerId

const report = ref(null)
const customerName = ref('')
const loading = ref(true)
const error = ref('')

onMounted(async () => {
  try {
    const [user, rpt] = await Promise.all([
      fetchCurrentUser(customerId),
      fetchReport(customerId),
    ])
    customerName.value = user?.name || ''
    report.value = rpt
  } catch (e) {
    error.value = '报告生成失败'
  } finally {
    loading.value = false
  }
})

const COLORS = ['#5470c6', '#91cc75', '#fac858', '#ee6666', '#73c0de', '#3ba272', '#fc8452', '#9a60b4']

// 当前 vs 建议配置 双环图
const comparisonOption = computed(() => {
  const rows = report.value?.allocation_comparison || []
  return {
    tooltip: { trigger: 'item', formatter: '{b}: {c}%' },
    title: [
      { text: '建议配置', left: '31%', top: '46%', textAlign: 'center', textStyle: { fontSize: 12, color: '#909399' } },
      { text: '当前配置', left: '4%', top: '46%', textAlign: 'center', textStyle: { fontSize: 12, color: '#909399' } },
    ],
    series: [
      {
        name: '当前配置', type: 'pie', radius: ['30%', '45%'], center: ['18%', '50%'],
        label: { show: false },
        data: rows.map((r, i) => ({
          name: r.asset_class, value: r.current_ratio,
          itemStyle: { color: COLORS[i % COLORS.length] },
        })),
      },
      {
        name: '建议配置', type: 'pie', radius: ['55%', '72%'], center: ['58%', '50%'],
        label: { show: false },
        data: rows.map((r, i) => ({
          name: r.asset_class, value: r.target_ratio,
          itemStyle: { color: COLORS[i % COLORS.length] },
        })),
      },
    ],
  }
})

// 产品按资产桶组织（对齐 strategic 类别）
const buckets = computed(() => {
  const recs = report.value?.recommendations || []
  const rows = report.value?.allocation_comparison || []
  return rows.map(r => ({
    ...r,
    products: recs.filter(x => (x.category || '') === r.asset_class),
  })).filter(b => b.products.length)
})

function fmtWan(v) {
  const n = Number(v)
  if (isNaN(n)) return '—'
  return n.toLocaleString('zh-CN', { maximumFractionDigits: 1 })
}

function print() { window.print() }
</script>

<template>
  <div class="report-page" v-loading="loading">
    <div v-if="error" style="padding:40px;text-align:center;color:#f56c6c">{{ error }}</div>

    <el-card v-else-if="report" class="report-card">
      <template #header>
        <div class="report-header">
          <span>资产配置建议报告</span>
          <el-button type="primary" @click="print">打印 / 导出 PDF</el-button>
        </div>
      </template>

      <!-- 客户信息 -->
      <el-descriptions title="客户信息" :column="3" border>
        <el-descriptions-item label="客户名称">{{ report.customer?.name || customerName || '—' }}</el-descriptions-item>
        <el-descriptions-item label="风险等级">
          <template #default>
            <el-tag size="small" :type="{
              C1:'info',C2:'success',C3:'warning',C4:'danger',C5:'danger'
            }[report.customer?.risk_level] || 'info'">
              {{ report.customer?.risk_level || '—' }}
            </el-tag>
          </template>
        </el-descriptions-item>
        <el-descriptions-item label="生命周期">{{ report.customer?.lifecycle || '—' }}</el-descriptions-item>
        <el-descriptions-item label="年龄">{{ report.customer?.age || '—' }}</el-descriptions-item>
        <el-descriptions-item label="职业">{{ report.customer?.occupation || '—' }}</el-descriptions-item>
        <el-descriptions-item label="年收入(万)">{{ report.customer?.annual_income_wan ?? '—' }}</el-descriptions-item>
      </el-descriptions>

      <!-- 组合核心指标（第一页视觉主角） -->
      <div class="metric-row">
        <div class="metric-card">
          <div class="metric-value">{{ report.risk_assessment?.expected_return || '—' }}</div>
          <div class="metric-label">预期年化收益</div>
        </div>
        <div class="metric-card">
          <div class="metric-value">{{ report.risk_assessment?.max_drawdown || '—' }}</div>
          <div class="metric-label">预期最大回撤</div>
        </div>
        <div class="metric-card">
          <div class="metric-value" style="font-size:20px">{{ report.allocation_plan?.risk_profile || '—' }}</div>
          <div class="metric-label">组合风险等级</div>
        </div>
      </div>
      <p class="disclaimer">* 以上收益及回撤指标为模型测算结果，不代表未来实际表现。</p>

      <!-- 当前配置 vs 建议配置 -->
      <el-card shadow="never" class="section">
        <template #header>
          <div class="card-header">
            <span>当前配置 vs 建议配置</span>
            <el-tag size="small" type="warning">合计资产 {{ fmtWan(report.portfolio?.total_assets_wan) }} 万元</el-tag>
          </div>
        </template>
        <el-row :gutter="16" :align="'middle'">
          <el-col :span="11">
            <div style="height: 260px;">
              <v-chart :option="comparisonOption" autoresize />
            </div>
          </el-col>
          <el-col :span="13">
            <el-table :data="report.allocation_comparison || []" size="small">
              <el-table-column prop="asset_class" label="资产类别" width="110" />
              <el-table-column label="当前" width="120">
                <template #default="{ row }">{{ row.current_ratio }}% · {{ fmtWan(row.current_amount_wan) }}万</template>
              </el-table-column>
              <el-table-column label="建议" width="120">
                <template #default="{ row }">{{ row.target_ratio }}% · {{ fmtWan(row.target_amount_wan) }}万</template>
              </el-table-column>
              <el-table-column label="变化" width="90">
                <template #default="{ row }">
                  <span :class="row.change > 0 ? 'up' : row.change < 0 ? 'down' : 'flat'">
                    {{ row.change > 0 ? '+' : '' }}{{ row.change }}%
                  </span>
                </template>
              </el-table-column>
            </el-table>
          </el-col>
        </el-row>
      </el-card>

      <!-- 客户概况分析 -->
      <el-card v-if="report.customer_summary?.overview" shadow="never" class="section">
        <template #header>客户概况分析</template>
        <p class="para">{{ report.customer_summary.overview }}</p>
        <el-row :gutter="16">
          <el-col :span="12">
            <div class="sub-title">配置目标</div>
            <ul class="bullet-list">
              <li v-for="(o, i) in report.customer_summary.objectives || []" :key="i">{{ o }}</li>
            </ul>
          </el-col>
          <el-col :span="12">
            <div class="sub-title">约束条件</div>
            <ul class="bullet-list">
              <li v-for="(c, i) in report.customer_summary.constraints || []" :key="i">{{ c }}</li>
            </ul>
          </el-col>
        </el-row>
      </el-card>

      <!-- 持仓现状 -->
      <el-card shadow="never" class="section">
        <template #header>持仓现状</template>
        <el-table :data="report.portfolio?.holdings || []" size="small">
          <el-table-column prop="name" label="产品" width="180" show-overflow-tooltip />
          <el-table-column prop="category" label="品类" width="100" />
          <el-table-column prop="risk_level" label="风险" width="70" />
          <el-table-column label="金额(万)" width="110">
            <template #default="{ row }">{{ fmtWan(row.amount / 10000) }}</template>
          </el-table-column>
          <el-table-column prop="open_date" label="购买日期" show-overflow-tooltip />
        </el-table>
        <p v-if="report.portfolio?.concentration_risk" class="tip">{{ report.portfolio.concentration_risk }}</p>
      </el-card>

      <!-- 资产配置方案：为什么这样配 -->
      <el-card shadow="never" class="section">
        <template #header>资产配置方案</template>
        <p v-if="report.allocation_plan?.rationale" class="para rationale">{{ report.allocation_plan.rationale }}</p>
        <el-row :gutter="16" v-for="(s, i) in report.allocation_plan?.strategic || []" :key="i" class="alloc-item">
          <el-col :span="4" class="alloc-name">
            <b>{{ s.asset_class }}</b>
          </el-col>
          <el-col :span="4" class="alloc-target">
            <span class="pct">{{ s.target }}%</span>
            <span class="amt">{{ fmtWan((report.portfolio?.total_assets_wan || 0) * s.target / 100) }}万</span>
          </el-col>
          <el-col :span="16" class="alloc-reason">
            {{ s.reason }}
          </el-col>
        </el-row>
      </el-card>

      <!-- 推荐产品：按资产桶组织 -->
      <el-card shadow="never" class="section">
        <template #header>推荐产品</template>
        <template v-if="buckets.length">
          <div v-for="(b, i) in buckets" :key="i" class="bucket">
            <div class="bucket-header">
              <span class="bucket-name">{{ b.asset_class }}</span>
              <el-tag size="small" type="warning">{{ b.target_ratio }}% · {{ fmtWan(b.target_amount_wan) }}万</el-tag>
            </div>
            <el-table :data="b.products" size="small">
              <el-table-column prop="name" label="产品" width="170" show-overflow-tooltip />
              <el-table-column label="来源" width="100">
                <template #default="{ row }">
                  <el-tag size="small" :type="row.source_label === '生成式推荐' ? 'success' : 'info'">
                    {{ row.source_label || 'LLM推荐' }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="risk_level" label="风险" width="60" />
              <el-table-column prop="expected_return" label="预期收益" width="105" />
              <el-table-column label="配置金额(万)" width="105">
                <template #default="{ row }">{{ fmtWan(row.amount_wan) }}</template>
              </el-table-column>
              <el-table-column label="匹配度" width="120">
                <template #default="{ row }">
                  <el-progress :percentage="Math.round(row.match_score)" :stroke-width="8" />
                </template>
              </el-table-column>
              <el-table-column prop="reason" label="推荐理由" min-width="240" show-overflow-tooltip />
            </el-table>
          </div>
        </template>
        <el-empty v-else description="暂无推荐产品" />
      </el-card>

      <!-- 风险评估 -->
      <el-card v-if="report.risk_assessment" shadow="never" class="section">
        <template #header>风险评估</template>
        <el-descriptions :column="2" border>
          <el-descriptions-item label="预期年化收益">{{ report.risk_assessment.expected_return || '—' }}</el-descriptions-item>
          <el-descriptions-item label="最大回撤">{{ report.risk_assessment.max_drawdown || '—' }}</el-descriptions-item>
          <el-descriptions-item label="适配性" :span="2">{{ report.risk_assessment.suitability || '—' }}</el-descriptions-item>
          <el-descriptions-item label="集中度风险" :span="2">{{ report.risk_assessment.concentration_risk || '—' }}</el-descriptions-item>
          <el-descriptions-item label="投资建议" :span="2">{{ report.risk_assessment.advice || '—' }}</el-descriptions-item>
        </el-descriptions>
      </el-card>

      <!-- 调仓建议：调仓前 → 调仓后 -->
      <el-card v-if="(report.adjustment_suggestions || []).length" shadow="never" class="section">
        <template #header>调仓建议</template>
        <el-table :data="report.adjustment_suggestions" stripe>
          <el-table-column prop="item" label="对象" width="160" show-overflow-tooltip />
          <el-table-column label="当前金额(万)" width="110">
            <template #default="{ row }">{{ fmtWan(row.current_amount_wan) }}</template>
          </el-table-column>
          <el-table-column label="建议金额(万)" width="110">
            <template #default="{ row }">{{ fmtWan(row.suggested_amount_wan) }}</template>
          </el-table-column>
          <el-table-column label="操作" width="80">
            <template #default="{ row }">
              <el-tag size="small" :type="{
                保留:'info',增配:'success',减配:'warning',清仓:'danger'
              }[row.action] || 'info'">{{ row.action }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column prop="suggestion" label="建议" show-overflow-tooltip />
          <el-table-column prop="reason" label="依据" width="170" show-overflow-tooltip />
        </el-table>
      </el-card>

      <div style="margin-top: 16px">
        <el-button @click="router.push('/')">返回工作台</el-button>
      </div>
    </el-card>
  </div>
</template>

<style scoped>
.report-page { max-width: 1100px; margin: 0 auto; padding: 24px; }
.report-header { display: flex; justify-content: space-between; align-items: center; }
.section { margin-top: 16px; }
.card-header { display: flex; justify-content: space-between; align-items: center; }

/* 组合核心指标 */
.metric-row { display: flex; gap: 16px; margin-top: 20px; }
.metric-card {
  flex: 1; text-align: center; padding: 20px 12px;
  background: linear-gradient(135deg, #1f3b6b 0%, #2a5298 100%);
  border-radius: 8px; color: #fff;
}
.metric-value { font-size: 30px; font-weight: 700; }
.metric-label { margin-top: 6px; font-size: 13px; opacity: 0.85; }
.disclaimer { margin-top: 8px; color: #909399; font-size: 12px; text-align: center; }

.para { line-height: 1.8; color: #333; margin: 8px 0; }
.rationale { background: #f5f7fa; border-left: 3px solid #2a5298; padding: 10px 14px; border-radius: 4px; }
.sub-title { font-weight: 600; color: #555; margin: 8px 0 4px; }
.bullet-list { margin: 4px 0; padding-left: 18px; color: #555; line-height: 1.8; }
.tip { margin-top: 8px; color: #e6a23c; font-size: 13px; line-height: 1.6; }

.up { color: #67c23a; font-weight: 600; }
.down { color: #f56c6c; font-weight: 600; }
.flat { color: #909399; }

/* 配置方案行 */
.alloc-item {
  padding: 12px 0; border-bottom: 1px dashed #ebeef5;
  display: flex; align-items: center;
}
.alloc-name { font-weight: 600; }
.alloc-target { text-align: left; }
.alloc-target .pct { font-size: 18px; font-weight: 700; color: #2a5298; }
.alloc-target .amt { display: block; color: #909399; font-size: 12px; }
.alloc-reason { color: #555; line-height: 1.6; }

/* 资产桶 */
.bucket { margin-bottom: 18px; }
.bucket-header {
  display: flex; justify-content: space-between; align-items: center;
  background: #f5f7fa; padding: 8px 12px; border-radius: 4px; margin-bottom: 6px;
}
.bucket-name { font-weight: 600; color: #2a5298; }
</style>
