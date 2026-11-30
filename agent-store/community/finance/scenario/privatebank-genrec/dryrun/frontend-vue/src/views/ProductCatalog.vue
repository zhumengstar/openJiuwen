<script setup>
import { ref, computed, onMounted, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchProducts, postCreateProduct, deleteProduct } from '../api/client'
import { productRules } from '../utils/validate'
import { CATEGORIES, MATURITY_OPTIONS, ISSUER_TYPES, RISK_LEVELS, RISK_LABEL,
         PRODUCT_FEATURES, LIFE_STAGE_TAGS } from '../constants/options'

const products = ref([])
const loading = ref(true)
const error = ref('')
const activeTab = ref('全部')
const drawerVisible = ref(false)
const currentProduct = ref(null)
const colPopover = ref(false)

// ── 新增产品弹窗 ──
const prodDialog = ref(false)
const prodSaving = ref(false)
const prodFormRef = ref(null)
const npForm = ref({
  name: '', category: '固收理财', asset_class: '固定收益', risk_level: 'R3',
  maturity: '1年', expected_return: '', min_amount: 0, issuer_name: '', issuer_type: '理财子',
  capital_protection: '否', complexity: '中', liquidity: '中', min_risk_level: 'C3',
  features: [], life_stage_tags: [],
})
// 产品特点「其它」补充文本（与勾选项合并后以分号分隔提交）
const npFeatureExtra = ref('')
// 产品风险 → 适配客户自动联动：R1→C1 … R5→C5
watch(() => npForm.value.risk_level, (v) => {
  const n = (v || 'R3')[1]
  if (n >= '1' && n <= '5') npForm.value.min_risk_level = 'C' + n
})
// 勾选项 + 「其它」自定义文本 → 分号分隔字符串（自定义文本里写分号也能正确拆分）
function mergeFeatures(tags, extra) {
  return [...tags, ...String(extra || '').split(/[;；]/)]
    .map(s => s.trim()).filter(Boolean).join(';')
}
async function saveNewProduct() {
  try {
    await prodFormRef.value.validate()
  } catch (e) {
    return
  }
  prodSaving.value = true
  try {
    const p = await postCreateProduct({
      ...npForm.value,
      min_amount: (npForm.value.min_amount || 0) * 10000,
      features: mergeFeatures(npForm.value.features, npFeatureExtra.value),
      life_stage_tags: npForm.value.life_stage_tags.join(';'),
    })
    ElMessage.success(`已创建产品 ${p.name}（${p.product_id}）语义 SID：${p.semantic_id || p.sid}`)
    prodDialog.value = false
    prodFormRef.value.resetFields()
    npFeatureExtra.value = ''
    products.value = await fetchProducts()
  } catch (e) {
    ElMessage.error('新增产品失败，请重试')
  } finally {
    prodSaving.value = false
  }
}

// ── 大类映射 ──
const assetClass = (cat) => ({
  '存款类': '存款', '固收理财': '理财', '固收+': '理财',
  '混合基金': '基金', '权益基金': '基金', '保险类': '保险',
  '信托/私募': '私募', '结构化产品': '结构化',
})[cat] || cat || '—'
const classTagType = (cls) => ({
  '存款': 'success', '理财': 'primary', '基金': 'warning',
  '保险': 'info', '私募': 'danger', '结构化': 'danger',
})[cls] || 'info'

// ── Sheet 页：按大类分 tab ──
const TABS = [
  { label: '全部', cats: null },
  { label: '存款', cats: ['存款类'] },
  { label: '理财', cats: ['固收理财', '固收+'] },
  { label: '基金', cats: ['混合基金', '权益基金'] },
  { label: '保险', cats: ['保险类'] },
  { label: '私募', cats: ['信托/私募'] },
  { label: '结构化', cats: ['结构化产品'] },
]
const tabProducts = computed(() => {
  const t = TABS.find(t => t.label === activeTab.value)
  if (!t || !t.cats) return products.value
  return products.value.filter(p => t.cats.includes(p.category))
})

// ── 列设置（localStorage 持久化） ──
const columnDefs = [
  { key: 'product_id', label: 'ID', always: true },
  { key: 'name', label: '产品名称', always: true },
  { key: 'category', label: '细分类' },
  { key: 'asset_class', label: '资产类别' },
  { key: 'issuer', label: '发行机构' },
  { key: 'risk_level', label: '产品风险' },
  { key: 'min_risk_level', label: '适配客户' },
  { key: 'capital_protection', label: '保本' },
  { key: 'liquidity', label: '流动性' },
  { key: 'complexity', label: '复杂度' },
  { key: 'maturity', label: '期限' },
  { key: 'horizon', label: '最短持有' },
  { key: 'expected_return', label: '预期收益' },
  { key: 'min_amount', label: '起购' },
  { key: 'subscription_fee', label: '认购费' },
  { key: 'management_fee', label: '管理费' },
  { key: 'redemption_fee', label: '赎回费' },
  { key: 'sid', label: 'SID 编码' },
  { key: 'action', label: '操作', always: true },
]
const visibleCols = ref(new Set(['product_id', 'name', 'category', 'asset_class', 'issuer',
  'risk_level', 'min_risk_level', 'liquidity', 'maturity', 'expected_return', 'sid', 'action']))
function isColVisible(key) { return visibleCols.value.has(key) }
function toggleCol(key) {
  const s = new Set(visibleCols.value)
  if (s.has(key)) s.delete(key); else s.add(key)
  visibleCols.value = s
  localStorage.setItem('prod_catalog_cols', JSON.stringify([...s]))
}
// 加载本地列配置
const saved = localStorage.getItem('prod_catalog_cols')
if (saved) {
  try { visibleCols.value = new Set(JSON.parse(saved).filter(k => columnDefs.some(c => c.key === k))) } catch (e) { /* ignore */ }
}

// ── 标签映射 ──
const riskTagType = (rl) => ({ R1:'info',R2:'success',R3:'warning',R4:'danger',R5:'danger',
                               C1:'info',C2:'success',C3:'warning',C4:'danger',C5:'danger' })[rl] || 'info'
const riskLabel = (rl) => ({ R1:'保守',R2:'稳健',R3:'平衡',R4:'成长',R5:'进取',
                             C1:'保守',C2:'稳健',C3:'平衡',C4:'成长',C5:'进取' })[rl] || ''
const liquidityType = (l) => ({ '高':'success', '中':'warning', '低':'danger' })[l] || 'info'
const complexityType = (l) => ({ '低':'success', '中':'warning', '高':'danger' })[l] || 'info'
const fmtMinAmount = (v) => v ? (v / 10000).toFixed(0) + '万' : '—'

// ── 详情抽屉 ──
function showDetail(row) { currentProduct.value = row; drawerVisible.value = true }

// ── 删除产品 ──
async function removeProduct(row) {
  try {
    await ElMessageBox.confirm(
      `确定删除产品「${row.name}」（${row.product_id}）？将同时删除其语义 SID 编码。`,
      '删除产品', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch (e) { return }
  try {
    await deleteProduct(row.product_id)
    ElMessage.success(`已删除产品 ${row.name}`)
    products.value = await fetchProducts()
  } catch (e) {
    ElMessage.error('删除产品失败，请重试')
  }
}

onMounted(async () => {
  try {
    products.value = await fetchProducts()
  } catch (e) {
    error.value = '加载产品列表失败'
  } finally {
    loading.value = false
  }
})
</script>

<template>
  <div class="page">
    <header class="page-header">
      <div class="header-left">
        <span class="logo">GenRec · 产品目录</span>
      </div>
      <div class="header-right">
        <el-button text size="small" style="color: rgba(255,255,255,0.7)" @click="$router.push('/')">
          返回工作台
        </el-button>
      </div>
    </header>

    <div class="page-body">
      <!-- 统计栏 -->
      <el-card shadow="never" class="summary-card">
        <div class="summary-row">
          <span class="summary-title">全量产品</span>
          <el-tag size="small" type="info" effect="plain">{{ products.length }} 只</el-tag>
          <el-tag size="small" type="info" effect="plain">产品风险 R1-R5 · 适配客户 C1-C5</el-tag>
          <el-tag size="small" type="info" effect="plain" v-if="!loading">{{ products.filter(p => p.sid).length }} 只有 SID 编码</el-tag>
          <div style="flex:1"></div>
          <!-- 新增产品按钮 -->
          <el-button size="small" type="primary" plain @click="prodDialog = true">＋ 新增产品</el-button>
          <!-- 列设置按钮 -->
          <el-popover v-model:visible="colPopover" placement="bottom-end" :width="240" trigger="click">
            <template #reference>
              <el-button size="small">列设置</el-button>
            </template>
            <div class="col-settings">
              <div v-for="c in columnDefs.filter(c => !c.always)" :key="c.key" class="col-item">
                <el-checkbox :model-value="isColVisible(c.key)" @change="toggleCol(c.key)">{{ c.label }}</el-checkbox>
              </div>
            </div>
          </el-popover>
        </div>
      </el-card>

      <div v-if="loading" class="loading-hint">加载中…</div>
      <el-alert v-else-if="error" :title="error" type="error" show-icon />

      <!-- Sheet 页 -->
      <el-card v-else shadow="never">
        <el-tabs v-model="activeTab">
          <el-tab-pane v-for="t in TABS" :key="t.label" :name="t.label">
            <template #label>
              {{ t.label }}<span class="tab-count">{{ (t.cats ? products.filter(p => t.cats.includes(p.category)).length : products.length) }}</span>
            </template>
          </el-tab-pane>
        </el-tabs>

        <el-table :data="tabProducts" stripe size="small" style="width:100%">
          <el-table-column v-if="isColVisible('product_id')" label="ID" prop="product_id" width="85" fixed="left" />
          <el-table-column v-if="isColVisible('name')" label="产品名称" prop="name" min-width="150" fixed="left" />
          <el-table-column v-if="isColVisible('category')" label="细分类" prop="category" width="90" />
          <el-table-column v-if="isColVisible('asset_class')" label="资产类别" width="90">
            <template #default="{ row }">{{ row.asset_class || '—' }}</template>
          </el-table-column>
          <el-table-column v-if="isColVisible('issuer')" label="发行机构" min-width="120">
            <template #default="{ row }">
              {{ row.issuer_name || '—' }}
              <span v-if="row.issuer_type" style="color:#909399;font-size:12px">（{{ row.issuer_type }}）</span>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('risk_level')" label="产品风险" width="95">
            <template #default="{ row }">
              <el-tag :type="riskTagType(row.risk_level)" size="small" effect="dark" style="font-weight:600">
                {{ row.risk_level }} {{ riskLabel(row.risk_level) }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('min_risk_level')" label="适配客户" width="85">
            <template #default="{ row }">
              <el-tag :type="riskTagType(row.min_risk_level)" size="small" effect="plain">{{ row.min_risk_level }} 起</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('capital_protection')" label="保本" width="60">
            <template #default="{ row }">
              <el-tag :type="row.capital_protection === '是' ? 'success' : 'danger'" size="small" effect="plain">
                {{ row.capital_protection || '否' }}
              </el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('liquidity')" label="流动性" width="70">
            <template #default="{ row }">
              <el-tag :type="liquidityType(row.liquidity)" size="small" effect="plain">{{ row.liquidity || '—' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('complexity')" label="复杂度" width="70">
            <template #default="{ row }">
              <el-tag :type="complexityType(row.complexity)" size="small" effect="plain">{{ row.complexity || '—' }}</el-tag>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('maturity')" label="期限" prop="maturity" width="70" />
          <el-table-column v-if="isColVisible('horizon')" label="最短持有" width="80">
            <template #default="{ row }">{{ row.min_investment_horizon || row.maturity || '—' }}</template>
          </el-table-column>
          <el-table-column v-if="isColVisible('expected_return')" label="预期收益" prop="expected_return" width="100" />
          <el-table-column v-if="isColVisible('min_amount')" label="起购" width="80">
            <template #default="{ row }">{{ fmtMinAmount(row.min_amount) }}</template>
          </el-table-column>
          <el-table-column v-if="isColVisible('subscription_fee')" label="认购费" prop="subscription_fee" width="70" />
          <el-table-column v-if="isColVisible('management_fee')" label="管理费" prop="management_fee" width="70" />
          <el-table-column v-if="isColVisible('redemption_fee')" label="赎回费" prop="redemption_fee" width="70" />
          <el-table-column v-if="isColVisible('sid')" label="SID 编码" min-width="190" fixed="right">
            <template #default="{ row }">
              <code v-if="row.sid" class="sid-code">{{ row.sid }}</code>
              <span v-else style="color:#c0c4cc">—</span>
            </template>
          </el-table-column>
          <el-table-column v-if="isColVisible('action')" label="操作" width="120" fixed="right">
            <template #default="{ row }">
              <el-button link type="primary" size="small" @click="showDetail(row)">详情</el-button>
              <el-button link type="danger" size="small" @click="removeProduct(row)">删除</el-button>
            </template>
          </el-table-column>
        </el-table>
      </el-card>
    </div>

    <!-- 产品详情抽屉 -->
    <el-drawer v-model="drawerVisible" :title="currentProduct?.name || '产品详情'" size="480px">
      <template v-if="currentProduct">
        <div class="detail-head">
          <el-tag :type="classTagType(assetClass(currentProduct.category))" size="small" effect="dark">
            {{ assetClass(currentProduct.category) }}
          </el-tag>
          <el-tag :type="riskTagType(currentProduct.risk_level)" size="small" effect="dark" style="font-weight:600">
            {{ currentProduct.risk_level }} {{ riskLabel(currentProduct.risk_level) }}
          </el-tag>
          <el-tag :type="riskTagType(currentProduct.min_risk_level)" size="small" effect="plain">
            适配 {{ currentProduct.min_risk_level }} 起
          </el-tag>
        </div>

        <el-descriptions :column="2" border size="small" style="margin-top:12px">
          <el-descriptions-item label="产品 ID">{{ currentProduct.product_id }}</el-descriptions-item>
          <el-descriptions-item label="细分类">{{ currentProduct.category }}</el-descriptions-item>
          <el-descriptions-item label="资产类别">{{ currentProduct.asset_class || '—' }}</el-descriptions-item>
          <el-descriptions-item label="投资策略">{{ currentProduct.strategy || '—' }}</el-descriptions-item>
          <el-descriptions-item label="币种">{{ currentProduct.currency || '—' }}</el-descriptions-item>
          <el-descriptions-item label="投资区域">{{ currentProduct.geography || '—' }}</el-descriptions-item>
          <el-descriptions-item label="发行机构">{{ currentProduct.issuer_name || '—' }}</el-descriptions-item>
          <el-descriptions-item label="机构类型">{{ currentProduct.issuer_type || '—' }}</el-descriptions-item>
          <el-descriptions-item label="目标客户">{{ currentProduct.target_client_type || '—' }}</el-descriptions-item>
          <el-descriptions-item label="最短持有">{{ currentProduct.min_investment_horizon || '—' }}</el-descriptions-item>
          <el-descriptions-item label="保本">{{ currentProduct.capital_protection || '否' }}</el-descriptions-item>
          <el-descriptions-item label="复杂度">{{ currentProduct.complexity || '—' }}</el-descriptions-item>
          <el-descriptions-item label="流动性">{{ currentProduct.liquidity || '—' }}</el-descriptions-item>
          <el-descriptions-item label="期限">{{ currentProduct.maturity || '—' }}</el-descriptions-item>
          <el-descriptions-item label="预期收益">{{ currentProduct.expected_return || '—' }}</el-descriptions-item>
          <el-descriptions-item label="起购金额">{{ fmtMinAmount(currentProduct.min_amount) }}</el-descriptions-item>
          <el-descriptions-item label="认购费">{{ currentProduct.subscription_fee || '0' }}</el-descriptions-item>
          <el-descriptions-item label="管理费">{{ currentProduct.management_fee || '0' }}</el-descriptions-item>
          <el-descriptions-item label="赎回费">{{ currentProduct.redemption_fee || '0' }}</el-descriptions-item>
          <el-descriptions-item label="SID 编码" :span="2">
            <code class="sid-code">{{ currentProduct.sid || '—' }}</code>
          </el-descriptions-item>
        </el-descriptions>

        <div class="detail-section">
          <div class="detail-section-title">产品特点</div>
          <div class="detail-text">{{ currentProduct.features || '—' }}</div>
        </div>
        <div class="detail-section" v-if="currentProduct.attributes_text">
          <div class="detail-section-title">完整属性</div>
          <div class="detail-text">{{ currentProduct.attributes_text }}</div>
        </div>
      </template>
    </el-drawer>

    <!-- 新增产品弹窗 -->
    <el-dialog v-model="prodDialog" title="新增产品（自动生成语义 SID）" width="560px">
      <el-form ref="prodFormRef" :model="npForm" :rules="productRules" label-width="92px">
        <el-form-item label="产品名称" prop="name">
          <el-input v-model="npForm.name" placeholder="如：示例固收理财A" />
        </el-form-item>
        <el-form-item label="细分类">
          <el-select v-model="npForm.category" style="width: 100%">
            <el-option v-for="c in CATEGORIES" :key="c" :value="c" :label="c" />
          </el-select>
        </el-form-item>
        <el-form-item label="资产类别">
          <el-input v-model="npForm.asset_class" placeholder="如：固定收益 / 混合 / 权益" />
        </el-form-item>
        <el-form-item label="产品风险">
          <el-select v-model="npForm.risk_level" style="width: 100%">
            <el-option v-for="r in RISK_LEVELS" :key="r" :value="r" :label="`${r}（${RISK_LABEL[r]}）`" />
          </el-select>
        </el-form-item>
        <el-form-item label="期限">
          <el-select v-model="npForm.maturity" style="width: 100%">
            <el-option v-for="m in MATURITY_OPTIONS" :key="m" :value="m" :label="m" />
          </el-select>
        </el-form-item>
        <el-form-item label="预期收益" prop="expected_return">
          <el-input v-model="npForm.expected_return" placeholder="如：2.8-3.6%" />
        </el-form-item>
        <el-form-item label="起购(万元)" prop="min_amount">
          <el-input-number v-model="npForm.min_amount" :min="0.01" :precision="2" />
        </el-form-item>
        <el-form-item label="发行机构" prop="issuer_name">
          <el-input v-model="npForm.issuer_name" placeholder="如：某理财子 / 某基金公司" />
        </el-form-item>
        <el-form-item label="机构类型">
          <el-select v-model="npForm.issuer_type" style="width: 100%">
            <el-option v-for="t in ISSUER_TYPES" :key="t" :value="t" :label="t" />
          </el-select>
        </el-form-item>
        <el-form-item label="保本">
          <el-radio-group v-model="npForm.capital_protection">
            <el-radio value="是">是</el-radio>
            <el-radio value="否">否</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="流动性">
          <el-radio-group v-model="npForm.liquidity">
            <el-radio v-for="l in ['高','中','低']" :key="l" :value="l">{{ l }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="复杂度">
          <el-radio-group v-model="npForm.complexity">
            <el-radio v-for="c in ['低','中','高']" :key="c" :value="c">{{ c }}</el-radio>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="适配客户">
          <el-select v-model="npForm.min_risk_level" style="width: 100%">
            <el-option v-for="c in ['C1','C2','C3','C4','C5']" :key="c" :value="c" :label="`${c} 起`" />
          </el-select>
          <span style="font-size:12px;color:#909399;line-height:1.4">随产品风险自动联动（R1→C1 … R5→C5），可手动调整</span>
        </el-form-item>
        <el-form-item label="产品特点" prop="features">
          <el-checkbox-group v-model="npForm.features">
            <el-checkbox v-for="f in PRODUCT_FEATURES" :key="f" :value="f">{{ f }}</el-checkbox>
          </el-checkbox-group>
          <el-input v-model="npFeatureExtra" class="feat-extra" placeholder="可补充自定义特点，多项用分号分隔" />
        </el-form-item>
        <el-form-item label="生命周期标签" prop="life_stage_tags">
          <el-checkbox-group v-model="npForm.life_stage_tags">
            <el-checkbox v-for="t in LIFE_STAGE_TAGS" :key="t" :value="t">{{ t }}</el-checkbox>
          </el-checkbox-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="prodDialog = false">取消</el-button>
        <el-button type="primary" :loading="prodSaving" @click="saveNewProduct">创建并编码 SID</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.page { height: 100vh; display: flex; flex-direction: column; background: #f0f2f5; }
.page-header {
  display: flex; align-items: center; justify-content: space-between;
  padding: 0 24px; height: 48px;
  background: linear-gradient(135deg, #001529 0%, #003a70 100%);
  flex-shrink: 0;
}
.logo { font-size: 16px; font-weight: 700; color: #fff; letter-spacing: 1px; }
.page-body { flex: 1; padding: 20px 32px; overflow-y: auto; }

.summary-card { margin-bottom: 16px; }
.summary-row { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.summary-title { font-size: 15px; font-weight: 600; color: #303133; }

.tab-count { font-size: 12px; color: #909399; margin-left: 4px; }

.col-settings { display: flex; flex-wrap: wrap; gap: 4px 12px; max-height: 260px; overflow-y: auto; }
.col-item { width: 48%; }

.loading-hint { padding: 40px; text-align: center; color: #909399; }
.sid-code { font-size: 12px; background: #f5f7fa; padding: 2px 6px; border-radius: 3px; }
/* 产品特点「其它」补充输入框：与上方复选框组留出间距 */
.feat-extra { margin-top: 6px; }

.detail-head { display: flex; align-items: center; gap: 8px; }
.detail-section { margin-top: 16px; }
.detail-section-title {
  font-size: 13px; font-weight: 600; color: #303133;
  border-left: 3px solid #409eff; padding-left: 8px; margin-bottom: 8px;
}
.detail-text { font-size: 13px; color: #606266; line-height: 1.6; }
</style>