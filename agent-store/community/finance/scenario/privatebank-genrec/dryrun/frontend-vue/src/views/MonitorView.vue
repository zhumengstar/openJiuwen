<script setup>
import { useRouter } from 'vue-router'
import MetricsPanel from '../components/MetricsPanel.vue'
const router = useRouter()
</script>

<template>
  <div class="monitor">
    <header class="top-bar">
      <span class="logo">技术监控</span>
      <el-button text @click="router.push('/')" size="small">返回工作台</el-button>
    </header>
    <div class="monitor-body">
      <MetricsPanel />
      <el-card shadow="never" style="margin-top:20px">
        <template #header><span>系统架构</span></template>
        <div style="font-size:13px;line-height:1.8;color:#606266">
          <p>私银生成式推荐 Demo 系统调用链路：</p>
          <p>① 用户切换 → GET /user/current + /session/context</p>
          <p>② 需求输入 → POST /recommend → MaaS平台 → TOP5 结果</p>
          <p>③ 缓存（Redis result_cache）同请求二次命中 &lt;100ms</p>
          <p>④ 降级兜底：MaaS 超时/失败 → 规则引擎 fallback</p>
          <p>⑤ 报告生成 → POST /report/asset-allocation → 配置建议</p>
        </div>
      </el-card>
    </div>
  </div>
</template>

<style scoped>
.monitor { min-height: 100vh; background: #f5f7fa; }
.top-bar {
  display: flex; align-items: center; justify-content: space-between;
  padding: 0 24px; height: 48px; background: #fff;
  border-bottom: 1px solid #e4e7ed;
}
.logo { font-size: 16px; font-weight: 700; color: #303133; }
.monitor-body { max-width: 800px; margin: 24px auto; padding: 0 16px; }
</style>
