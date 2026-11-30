<script setup>
import { ref, watch } from 'vue'
import { fetchOneProduct } from '../api/client'

const props = defineProps({
  productId: { type: String, required: true },
  visible: { type: Boolean, default: false },
})
const emit = defineEmits(['update:visible'])

const detail = ref(null)
const loading = ref(false)
const drawerVisible = ref(props.visible)

watch(() => props.visible, (v) => { drawerVisible.value = v })

function onClosed() { emit('update:visible', false) }

// 打开时拉取最新产品数据
watch(drawerVisible, async (v) => {
  if (v && !detail.value) {
    loading.value = true
    try {
      detail.value = await fetchOneProduct(props.productId)
    } catch (e) {
      detail.value = null
    } finally {
      loading.value = false
    }
  }
})

// 切换产品时重置缓存并重新拉取
watch(() => props.productId, async () => {
  detail.value = null
  if (drawerVisible.value) {
    loading.value = true
    try {
      detail.value = await fetchOneProduct(props.productId)
    } catch (e) {
      detail.value = null
    } finally {
      loading.value = false
    }
  }
})

const riskTagType = (rl) => ({ R1:'info',R2:'success',R3:'warning',R4:'danger',R5:'danger',
                               C1:'info',C2:'success',C3:'warning',C4:'danger',C5:'danger' })[rl] || 'info'
const riskLabel = (rl) => ({ R1:'保守',R2:'稳健',R3:'平衡',R4:'成长',R5:'进取',
                             C1:'保守',C2:'稳健',C3:'平衡',C4:'成长',C5:'进取' })[rl] || ''
const assetClass = (cat) => ({ '存款类':'存款','固收理财':'理财','固收+':'理财','混合基金':'基金',
  '权益基金':'基金','保险类':'保险','信托/私募':'私募','结构化产品':'结构化' })[cat] || cat || '—'
const assetClassTagType = (cls) => ({ '存款':'success','理财':'primary','基金':'warning',
  '保险':'info','私募':'danger','结构化':'danger' })[cls] || 'info'
const liquidityType = (l) => ({ '高':'success','中':'warning','低':'danger' })[l] || 'info'
const complexityType = (l) => ({ '低':'success','中':'warning','高':'danger' })[l] || 'info'
const fmtMinAmount = (v) => v ? (v / 10000).toFixed(0) + '万' : '—'
</script>

<template>
  <el-drawer v-model="drawerVisible" :title="detail?.name || '产品详情'" size="480px" @closed="onClosed">
    <div v-if="loading" class="detail-loading">加载中…</div>
    <template v-else-if="detail">
      <div class="detail-head">
        <el-tag :type="assetClassTagType(assetClass(detail.category))" size="small" effect="dark">
          {{ assetClass(detail.category) }}
        </el-tag>
        <el-tag :type="riskTagType(detail.risk_level)" size="small" effect="dark" style="font-weight:600">
          {{ detail.risk_level }} {{ riskLabel(detail.risk_level) }}
        </el-tag>
        <el-tag :type="riskTagType(detail.min_risk_level)" size="small" effect="plain">
          适配 {{ detail.min_risk_level }} 起
        </el-tag>
      </div>

      <el-descriptions :column="2" border size="small" style="margin-top:12px">
        <el-descriptions-item label="产品 ID">{{ detail.product_id }}</el-descriptions-item>
        <el-descriptions-item label="细分类">{{ detail.category }}</el-descriptions-item>
        <el-descriptions-item label="资产类别">{{ detail.asset_class || '—' }}</el-descriptions-item>
        <el-descriptions-item label="投资策略">{{ detail.strategy || '—' }}</el-descriptions-item>
        <el-descriptions-item label="币种">{{ detail.currency || '—' }}</el-descriptions-item>
        <el-descriptions-item label="投资区域">{{ detail.geography || '—' }}</el-descriptions-item>
        <el-descriptions-item label="发行机构">{{ detail.issuer_name || '—' }}</el-descriptions-item>
        <el-descriptions-item label="机构类型">{{ detail.issuer_type || '—' }}</el-descriptions-item>
        <el-descriptions-item label="目标客户">{{ detail.target_client_type || '—' }}</el-descriptions-item>
        <el-descriptions-item label="最短持有">{{ detail.min_investment_horizon || '—' }}</el-descriptions-item>
        <el-descriptions-item label="保本">{{ detail.capital_protection || '否' }}</el-descriptions-item>
        <el-descriptions-item label="复杂度">{{ detail.complexity || '—' }}</el-descriptions-item>
        <el-descriptions-item label="流动性">{{ detail.liquidity || '—' }}</el-descriptions-item>
        <el-descriptions-item label="期限">{{ detail.maturity || '—' }}</el-descriptions-item>
        <el-descriptions-item label="预期收益">{{ detail.expected_return || '—' }}</el-descriptions-item>
        <el-descriptions-item label="起购金额">{{ fmtMinAmount(detail.min_amount) }}</el-descriptions-item>
        <el-descriptions-item label="认购费">{{ detail.subscription_fee || '0' }}</el-descriptions-item>
        <el-descriptions-item label="管理费">{{ detail.management_fee || '0' }}</el-descriptions-item>
        <el-descriptions-item label="赎回费">{{ detail.redemption_fee || '0' }}</el-descriptions-item>
        <el-descriptions-item label="SID 编码" :span="2">
          <code class="sid-code">{{ detail.sid || '—' }}</code>
        </el-descriptions-item>
      </el-descriptions>

      <div class="detail-section">
        <div class="detail-section-title">产品特点</div>
        <div class="detail-text">{{ detail.features || '—' }}</div>
      </div>
      <div class="detail-section" v-if="detail.attributes_text">
        <div class="detail-section-title">完整属性</div>
        <div class="detail-text">{{ detail.attributes_text }}</div>
      </div>
    </template>
    <div v-else style="color:#909399;text-align:center;padding:40px">产品信息加载失败</div>
  </el-drawer>
</template>

<style scoped>
.detail-loading { padding: 40px; text-align: center; color: #909399; }
.detail-head { display: flex; align-items: center; gap: 8px; }
.detail-section { margin-top: 16px; }
.detail-section-title {
  font-size: 13px; font-weight: 600; color: #303133;
  border-left: 3px solid #409eff; padding-left: 8px; margin-bottom: 8px;
}
.detail-text { font-size: 13px; color: #606266; line-height: 1.6; }
.sid-code { font-size: 12px; background: #f5f7fa; padding: 2px 6px; border-radius: 3px; }
</style>