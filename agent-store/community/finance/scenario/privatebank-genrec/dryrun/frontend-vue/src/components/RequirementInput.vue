<script setup>
import { ref } from 'vue'
import { useWorkbenchStore } from '../stores/workbench'
const store = useWorkbenchStore()

const instruction = ref('')
const quickScenes = [
  { label: '进取', text: '想要进取型配置，追求较高收益' },
  { label: '稳健', text: '偏好稳健保本，重视资金安全' },
  { label: '平衡', text: '平衡型配置，兼顾收益与安全' },
  { label: '传承', text: '注重长期财富传承，兼顾稳健增值' },
]

function applyScene(text) { instruction.value = text; generate() }
function generate() {
  store.generateRecommendation(instruction.value || '想要进取型配置，追求较高收益')
}
</script>

<template>
  <div class="req-input">
    <div class="input-row">
      <el-input
        v-model="instruction"
        placeholder="输入客户需求，如：想要进取型配置，追求较高收益"
        clearable
        :disabled="store.recommending"
      />
      <el-button type="primary" @click="generate" :loading="store.recommending" style="margin-left:12px">
        {{ store.recommending ? '生成中…' : '生成推荐' }}
      </el-button>
    </div>
    <div class="scene-row">
      <span class="scene-label">快捷场景：</span>
      <el-button
        v-for="s in quickScenes" :key="s.label"
        size="small" @click="applyScene(s.text)" :disabled="store.recommending"
      >{{ s.label }}</el-button>
    </div>
  </div>
</template>

<style scoped>
.req-input { padding: 16px 0; }
.input-row { display: flex; align-items: center; }
.scene-row { margin-top: 8px; display: flex; align-items: center; }
.scene-label { font-size: 13px; color: #909399; margin-right: 8px; white-space: nowrap; }
</style>
