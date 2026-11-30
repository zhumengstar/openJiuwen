<script setup>
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useWorkbenchStore } from '../stores/workbench'
import { postCreateUser } from '../api/client'
import { customerRules } from '../utils/validate'
import { OCCUPATIONS, CUSTOMER_LIFECYCLE_STAGES, CUSTOMER_RISK_LEVELS, RISK_LABEL } from '../constants/options'
import ClientList from '../components/ClientList.vue'
import InsightPanel from '../components/InsightPanel.vue'
import RequirementInput from '../components/RequirementInput.vue'
import RecommendList from '../components/RecommendList.vue'
import ReportAction from '../components/ReportAction.vue'
import OneRecDemo from './OneRecDemo.vue'

const store = useWorkbenchStore()
const router = useRouter()

// 视图模式：principle = 原理视图（默认），user = 用户视图
const viewMode = ref('principle')

// 新增用户弹窗
const userDialog = ref(false)
const userSaving = ref(false)
const userFormRef = ref(null)
const nuForm = ref({ name: '', age: 40, gender: '未填写', asset_tier: '核心私银(1000万-5000万)',
  risk_level: 'C3', lifecycle_stage: '财富积累期', annual_income: 0, occupation: '' })
async function saveNewUser() {
  try {
    await userFormRef.value.validate()
  } catch (e) {
    return
  }
  userSaving.value = true
  try {
    const u = await postCreateUser(nuForm.value)
    ElMessage.success(`已创建客户 ${u.name}（${u.customer_id}）`)
    userDialog.value = false
    userFormRef.value.resetFields()
    await store.loadUsers()
    if (u.customer_id) store.selectUser(u.customer_id)
  } catch (e) {
    ElMessage.error('新增客户失败，请重试')
  } finally {
    userSaving.value = false
  }
}

onMounted(async () => {
  await store.loadUsers()
  // 刷新页面后恢复上次的客户上下文（selectUser 在用户未切换时保留推荐结果）
  if (store.currentUserId) {
    store.selectUser(store.currentUserId)
  }
})
</script>

<template>
  <div class="workbench">
    <!-- 深色顶栏 -->
    <header class="top-bar">
      <div class="top-left">
        <span class="logo">GenRec · 私银智能推荐工作台</span>
        <div class="view-switch">
          <button class="view-btn" :class="{ active: viewMode === 'user' }" @click="viewMode = 'user'">用户视图</button>
          <button class="view-btn" :class="{ active: viewMode === 'principle' }" @click="viewMode = 'principle'">原理视图</button>
        </div>
      </div>
      <div class="top-right">
        <el-button text @click="router.push('/products')" size="small" style="color: rgba(255,255,255,0.7);">
          产品目录
        </el-button>
      </div>
    </header>

    <!-- 原理视图：内嵌 OneRec 原理页 -->
    <OneRecDemo v-if="viewMode === 'principle'" class="principle-view" />

    <!-- 用户视图：默认 -->
    <div v-else class="main-area">
      <!-- 左栏：客户列表 -->
      <aside class="left-panel">
        <div class="left-header">
          <span>客户列表</span>
          <button class="add-btn" title="新增用户" @click="userDialog = true">＋</button>
        </div>
        <ClientList />
      </aside>

      <!-- 右栏：两大分区 -->
      <section class="right-panel">

        <!-- ─── 第一区：客户洞察 ─── -->
        <div class="section">
          <div class="section-header">
            <span class="section-title">客户洞察</span>
            <span class="section-desc">画像 · KYC · 持仓 · 行为</span>
          </div>
          <div class="section-body">
            <InsightPanel />
          </div>
        </div>

        <!-- ─── 第二区：智能推荐 ─── -->
        <div class="section">
          <div class="section-header">
            <span class="section-title">智能推荐</span>
            <span class="section-desc">需求 → 推荐 → 报告</span>
          </div>
          <div class="section-body">
            <RequirementInput />
            <RecommendList />
            <ReportAction />
          </div>
        </div>

      </section>
    </div>

    <!-- 新增用户弹窗 -->
    <el-dialog v-model="userDialog" title="新增用户" width="460px">
      <el-form ref="userFormRef" :model="nuForm" :rules="customerRules" label-width="92px">
        <el-form-item label="客户姓名" prop="name">
          <el-input v-model="nuForm.name" placeholder="如：客户甲" />
        </el-form-item>
        <el-form-item label="年龄">
          <el-input-number v-model="nuForm.age" :min="18" :max="90" />
        </el-form-item>
        <el-form-item label="风险等级">
          <el-select v-model="nuForm.risk_level" style="width: 100%">
            <el-option v-for="r in CUSTOMER_RISK_LEVELS" :key="r" :value="r" :label="`${r}（${RISK_LABEL[r]}）`" />
          </el-select>
        </el-form-item>
        <el-form-item label="资产层级">
          <el-select v-model="nuForm.asset_tier" style="width: 100%">
            <el-option value="大众私银(600万-1000万)" label="大众私银(600万-1000万)" />
            <el-option value="核心私银(1000万-5000万)" label="核心私银(1000万-5000万)" />
            <el-option value="高净值私银(5000万-1亿)" label="高净值私银(5000万-1亿)" />
            <el-option value="超高净值(1亿以上)" label="超高净值(1亿以上)" />
          </el-select>
        </el-form-item>
        <el-form-item label="生命周期">
          <el-select v-model="nuForm.lifecycle_stage" style="width: 100%">
            <el-option v-for="s in CUSTOMER_LIFECYCLE_STAGES" :key="s" :value="s" :label="s" />
          </el-select>
        </el-form-item>
        <el-form-item label="年收入(万)" prop="annual_income">
          <el-input-number v-model="nuForm.annual_income" :min="0.01" :precision="2" />
        </el-form-item>
        <el-form-item label="职业" prop="occupation">
          <el-select v-model="nuForm.occupation" placeholder="请选择职业" style="width: 100%">
            <el-option v-for="o in OCCUPATIONS" :key="o" :value="o" :label="o" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="userDialog = false">取消</el-button>
        <el-button type="primary" :loading="userSaving" @click="saveNewUser">创建</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.workbench { height: 100vh; display: flex; flex-direction: column; background: #f0f2f5; }

/* 深色顶栏 */
.top-bar {
  display: flex; align-items: center; justify-content: space-between;
  padding: 0 24px; height: 48px;
  background: linear-gradient(135deg, #001529 0%, #003a70 100%);
  flex-shrink: 0;
}
.logo { font-size: 16px; font-weight: 700; color: #fff; letter-spacing: 1px; }
.top-left { display: flex; align-items: center; gap: 18px; min-width: 0; }

/* 视图切换按钮 */
.view-switch {
  display: flex; padding: 2px; border-radius: 6px;
  background: rgba(255, 255, 255, 0.12);
}
.view-btn {
  border: none; background: transparent; cursor: pointer;
  font-size: 12px; color: rgba(255, 255, 255, 0.75);
  padding: 4px 14px; border-radius: 4px; transition: all .2s;
  white-space: nowrap;
}
.view-btn:hover { color: #fff; }
.view-btn.active { background: #fff; color: #001529; font-weight: 600; }

/* 原理视图容器：占满顶栏以下高度，内部滚动 */
.principle-view {
  flex: 1; min-height: 0;
  height: calc(100vh - 48px) !important;
  min-height: 0 !important;
  overflow-y: auto;
}

/* 主区域 */
.main-area { display: flex; flex: 1; overflow: hidden; }

/* 左栏 */
.left-panel {
  width: 260px; background: #f7f9fc;
  border-right: 1px solid #e4e7ed;
  overflow-y: auto; flex-shrink: 0;
}
.left-header {
  font-size: 13px; font-weight: 600; color: #409eff;
  padding: 16px 16px 0 16px; letter-spacing: 1px;
  display: flex; align-items: center; justify-content: space-between;
}
.add-btn {
  width: 22px; height: 22px; border-radius: 6px; border: 1px solid #c0c4cc;
  background: #fff; color: #409eff; font-size: 15px; line-height: 1;
  cursor: pointer; display: flex; align-items: center; justify-content: center;
  transition: all .2s; padding: 0;
}
.add-btn:hover { border-color: #409eff; background: #ecf5ff; }

/* 右栏 */
.right-panel {
  flex: 1; padding: 20px 32px; overflow-y: auto;
  min-height: 0;
}

/* 分区容器 */
.section {
  background: #fff;
  border-radius: 8px;
  box-shadow: 0 1px 4px rgba(0,0,0,0.06);
  overflow: hidden;
  margin-bottom: 24px;
}
.section-header {
  display: flex; align-items: center;
  padding: 14px 20px;
  border-bottom: 1px solid #f0f0f0;
  background: #fafbfc;
}
.section-title {
  font-size: 14px; font-weight: 600; color: #303133;
  border-left: 3px solid #409eff; padding-left: 10px;
}
.section-desc {
  font-size: 12px; color: #c0c4cc; margin-left: 12px;
}
.section-body {
  padding: 16px 20px 20px;
}
</style>