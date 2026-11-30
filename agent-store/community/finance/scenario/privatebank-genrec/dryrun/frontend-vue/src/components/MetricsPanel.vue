<script setup>
import { ref, onMounted, onUnmounted } from 'vue'
import { fetchMetrics } from '../api/client'

const metrics = ref(null)
let timer = null

onMounted(() => {
  load()
  timer = setInterval(load, 10000)
})
onUnmounted(() => { clearInterval(timer) })

async function load() {
  try { metrics.value = await fetchMetrics() } catch {}
}
</script>

<template>
  <div v-if="metrics" class="metrics-grid">
    <el-card shadow="never">
      <div class="metric-value">{{ metrics.qps?.toFixed(2) || 0 }}</div>
      <div class="metric-label">QPS</div>
    </el-card>
    <el-card shadow="never">
      <div class="metric-value">{{ metrics.p50_latency_ms || 0 }}ms</div>
      <div class="metric-label">P50 延迟</div>
    </el-card>
    <el-card shadow="never">
      <div class="metric-value">{{ metrics.p95_latency_ms || 0 }}ms</div>
      <div class="metric-label">P95 延迟</div>
    </el-card>
    <el-card shadow="never">
      <div class="metric-value">{{ (metrics.cache_hit_rate * 100 || 0).toFixed(1) }}%</div>
      <div class="metric-label">缓存命中率</div>
    </el-card>
    <el-card shadow="never">
      <div class="metric-value">{{ metrics.fallback_count }}</div>
      <div class="metric-label">降级次数</div>
    </el-card>
    <el-card shadow="never">
      <div class="metric-value">{{ (metrics.maas_error_rate * 100 || 0).toFixed(1) }}%</div>
      <div class="metric-label">MaaS 错误率</div>
    </el-card>
  </div>
</template>

<style scoped>
.metrics-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 16px; }
.metric-value { font-size: 28px; font-weight: 700; color: #303133; }
.metric-label { font-size: 13px; color: #909399; margin-top: 4px; }
</style>
