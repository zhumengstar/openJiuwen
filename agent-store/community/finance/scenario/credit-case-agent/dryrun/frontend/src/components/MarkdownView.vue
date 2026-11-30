<template>
  <div class="md-view" v-html="html"></div>
</template>

<script setup>
import { computed } from 'vue'
import { renderMarkdown } from '@/utils/markdown'

const props = defineProps({
  source: { type: String, default: '' },
  // R56/A1：技术代码块默认折叠（业务阅读区只留摘要/依据/结论）
  collapseCode: { type: Boolean, default: true },
})

const html = computed(() => renderMarkdown(props.source, {
  collapseCode: props.collapseCode,
}))
</script>

<style scoped>
.md-view {
  white-space: normal;
  word-break: break-word;
  line-height: 1.75;
  font-size: 14px;
  color: #303133;
}
.md-view :deep(h1),
.md-view :deep(h2),
.md-view :deep(h3),
.md-view :deep(h4) {
  margin: 12px 0 6px;
  line-height: 1.4;
  font-weight: 600;
  color: #303133;
}
.md-view :deep(h1) { font-size: 18px; }
.md-view :deep(h2) { font-size: 16px; }
.md-view :deep(h3) { font-size: 15px; }
.md-view :deep(h4) { font-size: 14px; }
.md-view :deep(p) { margin: 6px 0; }
.md-view :deep(ul),
.md-view :deep(ol) {
  margin: 6px 0;
  padding-left: 22px;
}
.md-view :deep(li) { margin: 2px 0; }
.md-view :deep(strong) { font-weight: 600; color: #1f2d3d; }
.md-view :deep(em) { font-style: italic; }
.md-view :deep(a) { color: #409eff; text-decoration: none; }
.md-view :deep(code) {
  background: #f0f2f5;
  border-radius: 3px;
  padding: 1px 5px;
  font-family: Consolas, 'Courier New', monospace;
  font-size: 12.5px;
  color: #c7254e;
}
.md-view :deep(pre) {
  background: #f6f8fa;
  border: 1px solid #ebeef5;
  border-radius: 6px;
  padding: 10px 12px;
  overflow-x: auto;
  margin: 8px 0;
}
.md-view :deep(pre code) {
  background: transparent;
  padding: 0;
  color: #303133;
}
.md-view :deep(table) {
  border-collapse: collapse;
  margin: 8px 0;
  width: 100%;
  font-size: 13px;
}
.md-view :deep(th),
.md-view :deep(td) {
  border: 1px solid #e4e7ed;
  padding: 5px 8px;
  text-align: left;
  vertical-align: top;
}
.md-view :deep(th) {
  background: #fafbfc;
  font-weight: 600;
}
.md-view :deep(blockquote) {
  margin: 8px 0;
  padding: 4px 12px;
  border-left: 3px solid #d9ecff;
  background: #f5f9ff;
  color: #606266;
}
.md-view :deep(hr) {
  border: none;
  border-top: 1px dashed #e4e7ed;
  margin: 12px 0;
}
/* R56/A1：技术原文折叠区（默认收起，可按需展开核对） */
.md-view :deep(.md-tech) {
  margin: 8px 0;
  border: 1px dashed #dcdfe6;
  border-radius: 6px;
  background: #fafbfc;
  padding: 4px 10px;
}
.md-view :deep(.md-tech > summary) {
  cursor: pointer;
  font-size: 12px;
  color: #909399;
  line-height: 1.8;
  outline: none;
}
.md-view :deep(.md-tech-pre) {
  margin: 4px 0 6px;
  padding: 8px 10px;
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 4px;
  max-height: 240px;
  overflow: auto;
  font-size: 12px;
  color: #606266;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
