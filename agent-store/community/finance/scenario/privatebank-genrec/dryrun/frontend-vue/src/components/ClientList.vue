<script setup>
import { useWorkbenchStore } from '../stores/workbench'
import { ElMessage, ElMessageBox } from 'element-plus'
import { deleteUser } from '../api/client'
const store = useWorkbenchStore()

const riskTagType = (rl) => {
  return { C1: 'info', C2: 'success', C3: 'warning', C4: 'danger', C5: 'danger' }[rl] || 'info'
}

// 从 asset_tier 提取层级名（如 "核心私银(1000万-5000万)" → "核心私银"）
const tierShort = (t) => {
  if (!t) return ''
  return t.split('(')[0].trim()
}

async function removeUser(u) {
  try {
    await ElMessageBox.confirm(
      `确定删除客户「${u.name}」（${u.customer_id}）？将同时清理其持仓、行为与测评记录。`,
      '删除客户', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }
    )
  } catch (e) { return }  // 用户取消
  try {
    await deleteUser(u.customer_id)
    ElMessage.success(`已删除客户 ${u.name}`)
    if (store.currentUserId === u.customer_id) {
      store.currentUserId = null
      sessionStorage.removeItem('wb_currentUserId')
      store.profile = null
      store.recommendations = []
      store.source = ''
      store.trace = []
    }
    await store.loadUsers()
  } catch (e) {
    ElMessage.error('删除客户失败，请重试')
  }
}
</script>

<template>
  <div class="client-list">
    <div
      v-for="u in store.users"
      :key="u.customer_id"
      class="client-item"
      :class="{ active: u.customer_id === store.currentUserId }"
      @click="store.selectUser(u.customer_id)"
    >
      <div class="client-main">
        <div class="client-name">{{ u.name }}</div>
        <div class="client-sub">
          <span v-if="tierShort(u.asset_tier)" class="client-tier">{{ tierShort(u.asset_tier) }}</span>
          <span v-if="u.occupation" class="client-occupation">{{ u.occupation }}</span>
        </div>
      </div>
      <div class="client-right">
        <el-tag :type="riskTagType(u.risk_level)" size="small">{{ u.risk_level }}</el-tag>
        <button class="del-btn" title="删除客户" @click.stop="removeUser(u)">✕</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.client-list { padding: 16px; }
.list-title { font-size: 14px; color: #909399; margin-bottom: 12px; letter-spacing: 1px; }
.client-item {
  display: flex; align-items: center; justify-content: space-between;
  padding: 12px 16px; border-radius: 8px; cursor: pointer;
  margin-bottom: 4px; transition: background 0.2s;
}
.client-item:hover { background: #f5f7fa; }
.client-item.active { background: #ecf5ff; font-weight: 600; }
.client-main { min-width: 0; }
.client-name { font-size: 15px; }
.client-sub { display: flex; gap: 8px; margin-top: 2px; font-weight: 400; }
.client-tier { font-size: 12px; color: #409eff; }
.client-occupation { font-size: 12px; color: #c0c4cc; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.client-right { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.del-btn {
  width: 20px; height: 20px; border-radius: 50%; border: none; cursor: pointer;
  background: transparent; color: #c0c4cc; font-size: 12px; line-height: 1;
  display: none; align-items: center; justify-content: center; transition: all .2s; padding: 0;
}
.client-item:hover .del-btn { display: flex; }
.del-btn:hover { background: #f56c6c; color: #fff; }
</style>