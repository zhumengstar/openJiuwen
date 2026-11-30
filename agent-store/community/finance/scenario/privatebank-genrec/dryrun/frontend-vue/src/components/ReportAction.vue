<script setup>
import { useRouter } from 'vue-router'
import { useWorkbenchStore } from '../stores/workbench'
const store = useWorkbenchStore()
const router = useRouter()

function goReport() {
  if (store.currentUserId) {
    const url = router.resolve(`/report/${store.currentUserId}`).href
    window.open(url, '_blank')
  }
}
</script>

<template>
  <div class="report-action">
    <el-button v-if="store.recommendations.length > 0" type="primary" size="large" @click="goReport">
      生成配置报告
    </el-button>
    <span v-if="store.recommendations.length > 0" class="hint">
      确认推荐结果无误后，点击生成完整资产配置建议报告
    </span>
  </div>
</template>

<style scoped>
.report-action { padding: 16px 0; display: flex; align-items: center; gap: 16px; }
.hint { font-size: 12px; color: #c0c4cc; }
</style>
