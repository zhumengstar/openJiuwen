<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { api, errText } from '@/api/client'
import { useCustomer } from '@/stores/customer'
import { useSession } from '@/stores/session'
import type { CustomerBrief } from '@/api/types'

const customer = useCustomer()
const session = useSession()
const keyword = ref('')

// ＋ 新增客户建档（对齐原版：action_manage 权限 + el-dialog；REQ 客户建档走 subject.create）
const canCreate = computed(() => session.roles.includes('rm') || session.roles.includes('lead') || session.roles.includes('admin'))
const createVisible = ref(false)
const createBusy = ref(false)
const createError = ref('')
const createForm = ref({ name: '', owner: '' })

function openCreate() {
  createForm.value = { name: '', owner: session.actor }
  createError.value = ''
  createVisible.value = true
}

async function submitCreate() {
  if (!createForm.value.name.trim()) {
    createError.value = '姓名不能为空'
    return
  }
  createBusy.value = true
  createError.value = ''
  try {
    const resp = await api.post<Record<string, any>>('/api/v2/subjects', {
      subject_type: 'PERSON',
      display_name: createForm.value.name.trim(),
      owner: createForm.value.owner.trim()
    })
    createVisible.value = false
    await customer.load()
    if (resp.id) customer.select(String(resp.id))
  } catch (e) {
    createError.value = errText(e)
  } finally {
    createBusy.value = false
  }
}

onMounted(() => {
  customer.load()
})

const filtered = computed(() => {
  const q = keyword.value.trim()
  if (!q) return customer.list
  return customer.list.filter(
    (c) => c.name.includes(q) || (c.city ?? '').includes(q) || c.id.includes(q) || c.owner.includes(q)
  )
})

// 星级 tag 色（对齐原版：私行 danger/白金 warning/金卡 primary/大众 info）
function tierType(tier: string | null): 'danger' | 'warning' | 'primary' | 'info' {
  return ({ 私行: 'danger', 白金: 'warning', 金卡: 'primary', 大众: 'info' } as const)[tier ?? ''] ?? 'info'
}

// AUM 由服务器裁剪；null=脱敏，undefined=数据不可用
function aumText(c: CustomerBrief): string {
  if (c.aum === null) return '资产信息已脱敏'
  if (c.aum === undefined || !Number.isFinite(Number(c.aum))) return '数据不可用'
  return `AUM ${Math.round(Number(c.aum) / 1e4)}万`
}
</script>

<template>
  <div class="customer-list">
    <div class="cl-head">
      <h3 class="cl-title">客户总览</h3>
      <div class="flex-row" style="gap: 6px">
        <el-tag size="small" type="info">{{ filtered.length }} 位</el-tag>
        <el-button v-if="canCreate" size="small" text type="primary" @click="openCreate">＋ 新增</el-button>
      </div>
    </div>
    <div class="cl-search">
      <el-input v-model="keyword" size="small" placeholder="搜索姓名/城市/编号" clearable />
    </div>
    <div v-if="customer.loadError" class="cl-empty">客户列表加载失败：{{ customer.loadError }}</div>
    <el-empty v-else-if="!filtered.length" description="暂无客户" :image-size="60" />
    <div v-else class="cl-scroll" role="listbox" aria-label="客户列表">
      <div
        v-for="c in filtered"
        :key="c.id"
        class="cl-item"
        :class="{ active: c.id === customer.selectedId }"
        role="option"
        :aria-selected="c.id === customer.selectedId"
        @click="customer.select(c.id)"
      >
        <div class="cl-name">
          {{ c.name }}
          <el-tag v-if="c.tier" size="small" :type="tierType(c.tier)" effect="light">{{ c.tier }}</el-tag>
        </div>
        <div class="cl-meta">{{ c.city ?? '—' }} · {{ c.owner }}<template v-if="c.risk_level"> · 风险 {{ c.risk_level }}</template></div>
        <div class="cl-meta2">{{ aumText(c) }}<template v-if="c.aum_data_date"> · 数据 {{ String(c.aum_data_date).slice(0, 10) }}</template></div>
      </div>
    </div>

    <!-- 新增客户建档（对齐原版 el-dialog） -->
    <el-dialog v-model="createVisible" title="新增客户建档" width="420px" :close-on-click-modal="false">
      <div class="form-col">
        <div class="form-item">
          <label>姓名</label>
          <el-input v-model="createForm.name" placeholder="客户姓名" maxlength="50" />
        </div>
        <div class="form-item">
          <label>归属（客户经理）</label>
          <el-input v-model="createForm.owner" placeholder="归属 RM" maxlength="64" />
        </div>
      </div>
      <p v-if="createError" class="small" style="color: #f56c6c">{{ createError }}</p>
      <p class="small muted" style="margin: 4px 0 0">
        建档仅登记主体事实（subject.create 留痕）；AUM/风险分层由官方数据通道另行写入，不在本表单录入。
      </p>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="createBusy" @click="submitCreate">建档</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.form-col { display: flex; flex-direction: column; gap: 12px; }
.form-item { display: flex; flex-direction: column; gap: 4px; }
.form-item label { font-size: 12px; color: #606266; }
</style>
