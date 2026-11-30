<script setup>
import { ref, computed } from 'vue'
import { useWorkbenchStore } from '../stores/workbench'
import ProductDetailDrawer from './ProductDetailDrawer.vue'
const store = useWorkbenchStore()

const drawerPid = ref('')
const detailVisible = ref(false)

function showDetail(pid) {
  drawerPid.value = pid
  detailVisible.value = true
}

const riskTagType = (rl) => ({ R1:'info',R2:'success',R3:'warning',R4:'danger',R5:'danger' })[rl] || 'info'
const riskLabel = (rl) => ({ R1:'保守',R2:'稳健',R3:'平衡',R4:'成长',R5:'进取' })[rl] || ''
const assetClass = (cat) => ({ '存款类':'存款','固收理财':'理财','固收+':'理财','混合基金':'基金',
  '权益基金':'基金','保险类':'保险','信托/私募':'私募','结构化产品':'结构化' })[cat] || cat || '—'
const assetClassTagType = (cls) => ({ '存款':'success','理财':'primary','基金':'warning',
  '保险':'info','私募':'danger','结构化':'danger' })[cls] || 'info'

const sourceLabel = computed(() => {
  if (store.source === 'cache') return { text: '缓存命中', type: 'success' }
  if (store.source === 'generative') return { text: '生成式推荐', type: 'primary' }
  if (store.source === 'maas') return { text: 'LLM 生成', type: 'primary' }
  if (store.source === 'maas_fallback') return { text: '降级（规则引擎）', type: 'warning' }
  return { text: '', type: 'info' }
})

// 语义 SID 分段：codes [512, 3328, 1025] → ['a_0512','b_3328','c_1025']
const SID_LEVEL = ['a', 'b', 'c']
const fmtTok = (lv, code) => `${SID_LEVEL[lv] || ('l' + lv)}_${String(Number(code)).padStart(4, '0')}`
</script>

<template>
  <div class="rec-list">
    <div v-if="store.recommending" class="loading-hint">
      <span>正在生成推荐…（约 15-20 秒）</span>
    </div>
    <el-alert v-else-if="store.error" :title="store.error" type="error" show-icon />
    <div v-else-if="store.recommendations.length === 0" class="empty-hint">
      <template v-if="store.source">已分析，暂无满足条件（风险匹配/起购金额等）的合适产品</template>
      <template v-else>请在上方输入需求后点击"生成推荐"</template>
    </div>

    <template v-else>
      <!-- 结果来源 -->
      <div class="source-bar">
        <el-tag v-if="sourceLabel.text" :type="sourceLabel.type" size="small">{{ sourceLabel.text }}</el-tag>
        <span class="latency-text">{{ store.latencyMs }}ms</span>
      </div>

      <!-- 推荐结果 -->
      <el-table :data="store.recommendations" stripe size="small" style="width:100%">
        <el-table-column label="#" type="index" width="40" />
        <el-table-column label="产品" min-width="140">
          <template #default="{ row }">
            <el-button link type="primary" size="small" @click="showDetail(row.product_id)">
              {{ row.name }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column label="大类" width="70">
          <template #default="{ row }">
            <el-tag :type="assetClassTagType(assetClass(row.category))" size="small" effect="dark">
              {{ assetClass(row.category) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="风险" width="90">
          <template #default="{ row }">
            <el-tag :type="riskTagType(row.risk_level)" size="small" effect="dark" style="font-weight:600">
              {{ row.risk_level }} {{ riskLabel(row.risk_level) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="期限" prop="maturity" width="70" />
        <el-table-column label="预期收益" prop="expected_return" width="100" />
        <el-table-column label="匹配度" width="130">
          <template #default="{ row }">
            <el-progress :percentage="Math.round(row.match_score || 0)" :stroke-width="8" />
          </template>
        </el-table-column>
        <el-table-column label="语义 ID" width="200">
          <template #default="{ row }">
            <span v-if="row.codes?.length" class="sid-chips">
              <span v-for="(cd, i) in row.codes" :key="i" class="sid-chip-mini">{{ fmtTok(i, cd) }}</span>
            </span>
            <code v-else-if="row.sid" class="sid-text">{{ row.sid }}</code>
            <span v-else style="color:#c0c4cc">—</span>
          </template>
        </el-table-column>
        <el-table-column label="推荐理由" min-width="240" show-overflow-tooltip>
          <template #default="{ row }">{{ row.reason || '—' }}</template>
        </el-table-column>
      </el-table>
    </template>

    <ProductDetailDrawer v-model:visible="detailVisible" :product-id="drawerPid || 'PROD-00001'" />
  </div>
</template>

<style scoped>
.rec-list { padding-top: 8px; }
.loading-hint { padding: 32px; text-align: center; color: #909399; }
.empty-hint { padding: 40px; text-align: center; color: #c0c4cc; }
.source-bar { display: flex; align-items: center; gap: 8px; margin-bottom: 12px; }
.latency-text { font-size: 12px; color: #909399; }

/* SID 展示 */
.sid-text {
  font-size: 11px; background: #f0f5ff; color: #409eff;
  padding: 1px 5px; border-radius: 3px; font-family: monospace;
}
/* 语义 SID 分段 chip（与原理页一致：a_/b_/c_ 三段） */
.sid-chips { display: inline-flex; gap: 3px; }
.sid-chip-mini {
  font-size: 10px; font-family: Consolas, monospace; color: #1f6feb;
  background: #eef4ff; border: 1px solid #c7dafc; border-radius: 3px;
  padding: 0 4px; line-height: 18px; white-space: nowrap;
}
</style>