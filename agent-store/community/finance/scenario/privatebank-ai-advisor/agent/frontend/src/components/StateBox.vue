<script setup>
// FEAT-05 F6：一致状态组件（loading/empty/pending/partial/stale/error/forbidden/unavailable/not_established）
// FEAT-20261023-24（REQ-0039@r2）：九态语义不变，视觉对齐品牌 Token（深墨绿/暖白/金色系）。
const props = defineProps({
  state: { type: String, required: true },
  title: { type: String, default: '' },
  detail: { type: String, default: '' },
})
const META = {
  loading: { icon: '…', cls: 'st-loading', label: '加载中' },
  empty: { icon: '∅', cls: 'st-empty', label: '暂无数据' },
  pending: { icon: '⏳', cls: 'st-pending', label: '待处理' },
  partial: { icon: '◐', cls: 'st-partial', label: '部分数据（其余不可用）' },
  stale: { icon: '◴', cls: 'st-stale', label: '数据非最新' },
  error: { icon: '✕', cls: 'st-error', label: '加载失败' },
  forbidden: { icon: '⛔', cls: 'st-forbidden', label: '无权限访问' },
  unavailable: { icon: '⊘', cls: 'st-unavailable', label: '服务不可用' },
  not_established: { icon: '◇', cls: 'st-not-established', label: '未建立（数据尚未具备）' },
  // R12 §6.1：无可行解——资料已齐、约束冲突；与"数据尚未具备"的 not_established 区分
  infeasible: { icon: '⊘', cls: 'st-infeasible', label: '不可行（约束冲突，资料已齐备）' },
}
</script>

<template>
  <div :class="['state-box', (META[state] || META.empty).cls]" :data-state="state">
    <span class="icon">{{ (META[state] || META.empty).icon }}</span>
    <div class="text">
      <div class="label">{{ (META[state] || META.empty).label }}<template v-if="title"> · {{ title }}</template></div>
      <div v-if="detail" class="detail">{{ detail }}</div>
      <slot />
    </div>
  </div>
</template>

<style scoped>
/* 品牌化九态（REQ-0039@r2）：状态语义与 r1 完全一致，仅视觉 Token 替换 */
.state-box {
  display: flex; gap: 12px; padding: 20px;
  border: 1px solid var(--pba-line, #DFE5E1); border-radius: var(--pba-radius-sm, 10px);
  background: var(--pba-panel, #fff); align-items: flex-start;
}
.icon { font-size: 22px; line-height: 1.2; }
.label { font-weight: 600; color: var(--pba-ink, #15221F); font-size: 14px; }
.detail { margin-top: 4px; font-size: 13px; color: var(--pba-muted, #68736F); }

.st-loading { border-color: #9FC7BA; } .st-pending { border-color: var(--pba-gold, #C79A45); }
.st-empty { border-color: var(--pba-line, #CBD3DD); } .st-partial { border-color: var(--pba-purple, #C9B8E8); }
.st-stale { border-color: var(--pba-orange, #A96928); } .st-error { border-color: var(--pba-red, #B84E43); background: var(--pba-red-soft, #FBE9E6); }
.st-forbidden { border-color: var(--pba-red, #B84E43); } .st-unavailable { border-color: #9098A8; }
.st-not-established { border-style: dashed; border-color: var(--pba-blue, #397B94); }
.st-infeasible { border-style: solid; border-color: var(--pba-red, #B84E43); background: var(--pba-red-soft, #FBE9E6); }
</style>
