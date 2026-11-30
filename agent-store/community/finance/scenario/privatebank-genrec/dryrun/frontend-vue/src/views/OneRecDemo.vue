<script setup>
import { ref, reactive, computed, onMounted, onBeforeUnmount } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchOneRecDemo, postOneRecRecommend, postOneRecVsLlm, fetchUsers,
         postCreateUser, postCreateProduct, postRebuildSids } from '../api/client'
import { customerRules, productRules } from '../utils/validate'
import { OCCUPATIONS, PRODUCT_FEATURES, LIFE_STAGE_TAGS, CUSTOMER_LIFECYCLE_STAGES,
         CUSTOMER_RISK_LEVELS, RISK_LEVELS, RISK_LABEL, CATEGORIES, MATURITY_OPTIONS } from '../constants/options'

const router = useRouter()

// ---------- CSS 3D 聚类散点图（自绘，不依赖 echarts-gl） ----------
const rotX = ref(24)        // 场景绕 X 轴角度
const rotY = ref(-35)       // 场景绕 Y 轴角度
let dragState = null        // 拖拽状态
let autoTimer = null        // 自动旋转定时器
const sceneStyle = computed(() => ({
  transform: `rotateX(${rotX.value}deg) rotateY(${rotY.value}deg)`,
}))

// ---------- 状态 ----------
const demo = ref(null)
const products = ref([])
const selected = ref(null)          // 当前选中的产品
const loading = ref(true)
const sidRebuilding = ref(false)
const error = ref('')
const showLevel = ref(0)            // 语义ID 逐层揭示（0/1/2）

// Step 3 生成演示
const users = ref([])
const customerId = ref('CUST-00001')
const instruction = ref('希望稳健增值，兼顾长期收益，避免高风险波动')
const generating = ref(false)
const genResult = ref(null)
const revealed = ref([])            // 已揭示的候选数
const typedTokens = ref([])         // 打字机 token 序列
const genError = ref('')
const lastCreated = ref('')         // 新增用户/产品成功提示

// 03 生成 · 三个 sheet：客户推荐 / 新增用户 / 新增产品
const genTab = ref('client')
// 新增用户表单
const nuFormRef = ref(null)
const nuModel = reactive({
  name: '', age: 40, risk_level: 'C3', asset_tier: '核心私银(1000万-5000万)',
  lifecycle_stage: '财富积累期', annual_income: 0, occupation: '',
})
// 新增产品表单
const npFormRef = ref(null)
const npModel = reactive({
  name: '', category: '固收理财', asset_class: '固定收益', risk_level: 'R3',
  maturity: '1年', expected_return: '', min_amount: 0, issuer_name: '',
  features: [], life_stage_tags: [],
})
// 产品特点「其它」补充文本（与勾选项合并后以分号分隔提交）
const npFeatureExtra = ref('')
// 新产品推荐使用独立指令（默认教育金场景），与其它两个 sheet 解耦
const npInstruction = ref('我孩子还有 5 年上小学，我想提前存一笔教育金。听说教育类基金收益比存款高不少，有没有那种收益特别高的教育基金？我想多赚点。')

// 勾选项 + 「其它」自定义文本 → 分号分隔字符串（自定义文本里写分号也能正确拆分）
function mergeFeatures(tags, extra) {
  return [...tags, ...String(extra || '').split(/[;；]/)]
    .map(s => s.trim()).filter(Boolean).join(';')
}

// 创建用户并触发生成式推荐
async function createUserAndRecommend() {
  if (generating.value) return
  try {
    await nuFormRef.value.validate()
  } catch (e) {
    return
  }
  try {
    const u = await postCreateUser({
      name: nuModel.name, age: Number(nuModel.age) || 40, gender: '未填写',
      asset_tier: nuModel.asset_tier, risk_level: nuModel.risk_level,
      lifecycle_stage: nuModel.lifecycle_stage, annual_income: Number(nuModel.annual_income) || 0,
      occupation: nuModel.occupation,
    })
    users.value = await fetchUsers()
    customerId.value = u.customer_id
    nuFormRef.value.resetFields()
    lastCreated.value = `✓ 已创建用户 ${u.name}（${u.customer_id} · ${u.risk_level}），正在进行生成式推荐`
    await generate()
  } catch (e) {
    genError.value = '新增用户失败，请重试'
  }
}

// 创建产品（自动语义编码 + 增量分配 SID）并触发生成式推荐
async function createProductAndRecommend() {
  if (generating.value) return
  try {
    await npFormRef.value.validate()
  } catch (e) {
    return
  }
  try {
    const p = await postCreateProduct({
      name: npModel.name, category: npModel.category, asset_class: npModel.asset_class,
      risk_level: npModel.risk_level, maturity: npModel.maturity, expected_return: npModel.expected_return,
      min_amount: (Number(npModel.min_amount) || 0) * 10000,
      features: mergeFeatures(npModel.features, npFeatureExtra.value),
      life_stage_tags: npModel.life_stage_tags.join(';'), issuer_name: npModel.issuer_name,
    })
    // 刷新原理页产品数据（01 编码 / 3D 散点 / 候选池均含新产品）
    const d = await fetchOneRecDemo()
    demo.value = d
    products.value = d.products || []
    npFormRef.value.resetFields()
    npFeatureExtra.value = ''
    lastCreated.value = `✓ 已创建产品 ${p.name}（${p.product_id}）语义 SID：${p.semantic_id || p.sid}，正在进行生成式推荐`
    await generate(npInstruction.value)
  } catch (e) {
    genError.value = '新增产品失败，请重试'
  }
}

// VS LLM 推荐（提示词长度对比）
const vsLoading = ref(false)
const vsResult = ref(null)
const showGenPrompt = ref(false)
const showLlmPrompt = ref(false)
const vsWidth = computed(() =>
  vsResult.value ? Math.min(100, vsResult.value.compare.llm.chars / 90) : 0
)
async function vsLlm() {
  if (vsLoading.value) return
  vsLoading.value = true
  try {
    vsResult.value = await postOneRecVsLlm(instruction.value, customerId.value, 4)
  } catch (e) {
    vsResult.value = null
  } finally {
    vsLoading.value = false
  }
}

// 语义码补零 4 位显示：512 → 0512（对齐 OneRec-V1 8192 码本标准形态）
function fmtCode(c) {
  return String(Number(c)).padStart(4, '0')
}
// 标准 token 形态：层级前缀 a_/b_/c_ + 码值，如 a_03
const LEVEL_PREFIX = ['a', 'b', 'c']
function fmtToken(idx, c) {
  const p = LEVEL_PREFIX[idx] || `l${idx}`
  return `${p}_${fmtCode(c)}`
}

async function rebuildSids() {
  try {
    await ElMessageBox.confirm('将清空 product_sid 表并重新生成全部产品的语义 SID，是否继续？',
                              '重新生成 SID', { type: 'warning' })
  } catch {
    return
  }
  sidRebuilding.value = true
  try {
    const r = await postRebuildSids()
    if (!r.ok) {
      ElMessage.error(r.error || '重新生成失败')
      return
    }
    ElMessage.success(`已重新生成 ${r.count} 个语义 SID（耗时 ${r.duration_ms} ms）`)
    const d = await fetchOneRecDemo()
    demo.value = d
    products.value = d.products || []
    if (d?.error) error.value = d.error
  } catch (e) {
    ElMessage.error('重新生成失败：' + (e?.message || e))
  } finally {
    sidRebuilding.value = false
  }
}

onMounted(async () => {
  try {
    const [d, us] = await Promise.all([fetchOneRecDemo(), fetchUsers()])
    demo.value = d
    if (d?.error) {
      error.value = d.error
    }
    products.value = d.products || []
    users.value = us || []
    if (users.value.length) customerId.value = users.value[0].customer_id
    if (products.value.length) {
      selected.value = products.value[0]
      showLevel.value = 0
      setTimeout(() => (showLevel.value = 1), 500)   // 语义码 L1 点亮
      setTimeout(() => (showLevel.value = 2), 1000)  // 语义码 L2 点亮
      setTimeout(() => (showLevel.value = 3), 1500)  // 消歧码 L3 + 完整 SID 点亮
    }
  } catch (e) {
    error.value = '演示数据加载失败'
  } finally {
    loading.value = false
  }
  startAutoRotate()
})

// ---------- CSS 3D 散点：三层聚类 + 交互 ----------
const layerNames = ['L1 语义码', 'L2 语义码', 'L3 消歧码']
// 每层独立配色：按该层码值分组着色（L1/L2 为 RQ-Kmeans 学习语义码；L3 为消歧码编号）
const points3d = computed(() => {
  const list = products.value || []
  if (!list.length) return []
  // 归一化坐标到 [-RANGE, RANGE] 展示空间
  const RANGE = 44
  let maxAbs = 1e-8
  list.forEach(p => p.pca3d.forEach(v => { maxAbs = Math.max(maxAbs, Math.abs(v)) }))
  const s = RANGE / maxAbs
  // 每层颜色映射：均按该层码值着色（L1/L2 语义码、L3 消歧码编号，L3 仅 2 个颜色）
  const colorOf = (lv, idx) => {
    const uniq = [...new Set(list.map(p => p.codes[lv]))].sort((a, b) => a - b)
    const rank = new Map(uniq.map((v, i) => [v, i]))
    return `hsl(${Math.round((rank.get(list[idx].codes[lv]) / uniq.length) * 360)}, 82%, 62%)`
  }
  return list.map((p, idx) => {
    const [x, y, z] = p.pca3d
    return {
      product_id: p.product_id,
      name: p.name,
      x: x * s, y: y * s, z: z * s,
      c0: colorOf(0, idx), c1: colorOf(1, idx), c2: colorOf(2, idx),
    }
  })
})
// 每层实际非空值数：L1/L2 为 RQ-Kmeans 学习到的语义码组数；L3 为消歧码 c 段编号数（非聚类层）
const groups3d = computed(() => {
  const list = products.value || []
  if (!list.length) return [0, 0, 0]
  return [0, 1, 2].map(lv => new Set(list.map(p => p.codes[lv])).size)
})
// L3 消歧码 c 段真实取值（组内唯一编号，如 [61, 1085]，即 0/1 两个编号）
const l3Codes = computed(() => {
  const list = products.value || []
  return [...new Set(list.map(p => p.codes[2]))].sort((a, b) => a - b)
})
// 标题文案：如实展示「码本容量（超参） · 实际非空组数/编号数」
const capText = (lv) => {
  const cap = demo.value?.quantizer?.levels?.[lv]?.capacity
  if (lv === 2) return `码本 ${cap ?? '—'} · 实际 ${groups3d.value[2]} 个编号`
  return `码本 ${cap ?? '—'} · 实际 ${groups3d.value[lv]} 组`
}
// 平面图数据：按该层码值分组（组中心 + 组内产品数）。L1/L2 为语义组，L3 为消歧码编号组
const plainGroups = (lv) => {
  const list = products.value || []
  if (!list.length) return []
  const RANGE = 44
  let maxAbs = 1e-8
  list.forEach(p => p.pca3d.forEach(v => { maxAbs = Math.max(maxAbs, Math.abs(v)) }))
  const s = RANGE / maxAbs
  const map = {}
  list.forEach(p => {
    const c = p.codes[lv]
    if (!map[c]) map[c] = { code: c, n: 0, x: 0, y: 0, pid: p.product_id, name: p.name }
    map[c].n++
    map[c].x += p.pca3d[0]; map[c].y += p.pca3d[1]
  })
  const uniq = Object.keys(map).map(Number).sort((a, b) => a - b)
  const rank = new Map(uniq.map((v, i) => [v, i]))
  return Object.values(map).map(g => ({
    code: g.code, n: g.n, x: (g.x / g.n) * s, y: (g.y / g.n) * s,
    pid: g.pid, name: g.name,
    color: `hsl(${Math.round((rank.get(g.code) / uniq.length) * 360)}, 68%, 55%)`,
  }))
}
// 平面图高亮：各层圆点均为「码值组」，选中产品该层码值相同即高亮
function isGroupSel(lv, g) {
  if (!selected.value) return false
  return selected.value.codes?.[lv] === g.code
}

// 左右结构展示：左侧 3D 全景的着色层级（0/1/2）
const curLayer = ref(0)
// 平面图坐标映射：x/y ∈ [-44, 44] → 容器 5%-95%
const p2dX = (x) => (50 + (x / 44) * 45).toFixed(1)
const p2dY = (y) => (50 - (y / 44) * 45).toFixed(1)

function startAutoRotate() {
  stopAutoRotate()
  autoTimer = setInterval(() => { rotY.value = (rotY.value + 0.25) % 360 }, 30)
}
function stopAutoRotate() {
  if (autoTimer) { clearInterval(autoTimer); autoTimer = null }
}
// 拖拽旋转（mousedown 暂停自动旋转，drag 更新视角）
function onSceneDown(e) {
  stopAutoRotate()
  dragState = { startX: e.clientX, startY: e.clientY, rx: rotX.value, ry: rotY.value }
  window.addEventListener('mousemove', onSceneMove)
  window.addEventListener('mouseup', onSceneUp)
}
function onSceneMove(e) {
  if (!dragState) return
  rotY.value = (dragState.ry + (e.clientX - dragState.startX) * 0.4) % 360
  rotX.value = Math.min(85, Math.max(-85, dragState.rx - (e.clientY - dragState.startY) * 0.4))
}
function onSceneUp() {
  dragState = null
  window.removeEventListener('mousemove', onSceneMove)
  window.removeEventListener('mouseup', onSceneUp)
}
onBeforeUnmount(() => {
  stopAutoRotate()
  window.removeEventListener('mousemove', onSceneMove)
  window.removeEventListener('mouseup', onSceneUp)
})

function pickProduct(p) {
  selected.value = p
  showLevel.value = 0
  setTimeout(() => (showLevel.value = 1), 300)
  setTimeout(() => (showLevel.value = 2), 700)
  setTimeout(() => (showLevel.value = 3), 1100)
}

// ---------- 向量条形图 ----------
const vecBars = computed(() => {
  if (!selected.value) return []
  const vals = selected.value.vec_top || []
  // 4096 维 L2 归一化向量分量都很小，用相对缩放：以本片段最大绝对值为基准拉满
  const maxAbs = Math.max(...vals.map(v => Math.abs(v)), 1e-8)
  return vals.map((v, i) => {
    const h = Math.min(100, (Math.abs(v) / maxAbs) * 95)
    return { i, v, h, pos: v >= 0 }
  })
})

// ---------- Step 3：生成演示 ----------
async function generate(instr) {
  if (generating.value) return
  generating.value = true
  genError.value = ''
  genResult.value = null
  revealed.value = []
  typedTokens.value = []
  try {
    const res = await postOneRecRecommend(instr || instruction.value, customerId.value, 4)
    genResult.value = res
    // 打字机回放：按「begin → 语义码 L1 → 语义码 L2 → 消歧码 L3 → end」逐 token 揭示每个候选的生成轨迹
    const streams = res.token_streams || []
    const PER_CAND = 5
    const flat = streams.flat()
    const delay = 340
    for (let i = 0; i < flat.length; i++) {
      typedTokens.value.push(flat[i])
      await new Promise(r => setTimeout(r, delay))
      // 一个候选生成完毕（出现 end 标记）→ 立刻揭示该候选
      if ((i + 1) % PER_CAND === 0) revealed.value.push((i + 1) / PER_CAND - 1)
    }
  } catch (e) {
    genError.value = '生成失败，请重试'
  } finally {
    generating.value = false
  }
}

function visibleCandidates() {
  if (!genResult.value) return []
  return genResult.value.candidates.slice(0, revealed.value.length)
}
const typedIdx = computed(() => typedTokens.value.length)
const queryBars = computed(() => (genResult.value?.query_vec_top || []).map((v, i) => ({
  i, v, h: Math.min(100, Math.abs(v) * 60), pos: v >= 0,
})))
</script>

<template>
  <div class="onerec-page">
    <!-- 顶栏 -->
    <header class="top-nav">
      <div class="brand" @click="router.push('/')">
        <span class="brand-mark">OpenOneRec</span>
        <span class="brand-sub">生成式推荐 · 私银场景</span>
      </div>
      <nav class="nav-links">
        <a href="#encode">01 编码</a>
        <a href="#train">02 训练</a>
        <a href="#generate">03 生成</a>
        <a href="#compare">04 对比</a>
      </nav>
    </header>

    <!-- Hero -->
    <section class="hero">
      <div class="hero-glow"></div>
      <p class="hero-eyebrow">OpenOneRec · Technical Principle</p>
      <h1 class="hero-title">
        把产品推荐，<br/>变成<em>一段自回归生成</em>
      </h1>
      <p class="hero-sub">
        不经过 召回 → 排序 的级联漏斗，而是像写句子一样——
        给定「客户上下文 + 诉求」，直接生成目标产品的语义离散 ID 与推荐理由。
      </p>
      <div class="hero-cta">
        <a class="cta-primary" href="#encode">开始演示 ↓</a>
        <span class="cta-note">数据：Qwen3-Embedding-8B × RQ-Kmeans × 60 款私银产品</span>
      </div>

      <!-- OneRec 生成式推荐 · 三阶段 -->
      <div class="paradigm">
        <div class="para-head new">OpenOneRec 生成式推荐 · 三阶段</div>
        <div class="para-steps">
          <div class="pstep">
            <div class="pstep-num">01</div>
            <h4>物品编码</h4>
            <p>Qwen3-Embedding-8B 向量 → RQ-Kmeans 分层量化 → 三层语义离散 SID</p>
          </div>
          <i class="flow-arrow">→</i>
          <div class="pstep">
            <div class="pstep-num">02</div>
            <h4>模型后训练</h4>
            <p>微调（LoRA / 全参二选一）→ 离线偏好对齐</p>
          </div>
          <i class="flow-arrow">→</i>
          <div class="pstep">
            <div class="pstep-num">03</div>
            <h4>生成式推荐</h4>
            <p>画像 + 诉求 → 自回归逐 token 生成产品 SID 序列与推荐理由</p>
          </div>
        </div>
        <p class="para-note">端到端 · 上下文感知 · 可解释 · 无级联信息瓶颈</p>
      </div>
    </section>

    <!-- ========== 01 编码 ========== -->
    <section id="encode" class="stage">
      <div class="stage-head">
        <span class="stage-num">01</span>
        <div>
          <h2>物品 → 语义离散 ID</h2>
          <p class="stage-sub">Qwen3-Embedding-8B 生成向量 → RQ-Kmeans 学习语义码 + 消歧码</p>
        </div>
        <button class="gen-btn sid-rebuild-btn" :disabled="sidRebuilding" @click="rebuildSids">
          {{ sidRebuilding ? '重新生成中…' : '重新生成 SID' }}
        </button>
      </div>

      <div class="std-note">
        <b>OneRec-V1 标准设计</b>：3 层 × 8192 码本，理论容量 8192³ ≈ <em>5.5 × 10¹¹</em>（约 5500 亿物品）；
        本演示将真实量化结果按 <b>8192 码本标准形态展示</b>。<br>
        <b>编码文本构成</b>：产品名称 · 细分类 · 资产类别 · 生命周期标签 · 产品特点 · 发行机构 ·
        期限 · 预期收益 · 风险等级（含<b>期限 / 预期收益 / 风险档</b>，共同参与语义向量化）。<br>
        <b>码本容量 ≠ 实际组数</b>：真实 RQ 码本容量为 L1=16 / L2=12 / L3 消歧（超参），
        实际<b>非空</b>语义组随产品数据而定（存在空组）。<br>
        <b>前两层（L1/L2）</b>为 RQ-Kmeans <b>学习得到的语义码</b>：L1 是语义粗分组，共享前缀代表语义相近；
        L2 在各自 L1 组内继续细分。本演示产品量较小，L2 容量已足以把组内产品逐一分开，
        故<b>前两段组合即已唯一</b>；<b>第三层（L3）为消歧码</b>（组内唯一编号，等同哈希/ID 消歧，不承载语义），
        因此无需再消歧、恒为 0（页面第三段显示同一码值）。完整三段组合唯一标识一个产品。
      </div>

      <div v-if="loading" class="stage-loading">正在加载产品向量 …</div>
      <div v-else-if="error" class="stage-loading">{{ error }}</div>

      <div v-else class="encode-grid">
        <!-- 产品列表 -->
        <div class="prod-list">
          <div class="list-title">产品库 · {{ products.length }}</div>
          <button v-for="p in products" :key="p.product_id"
                  class="prod-item" :class="{ active: selected?.product_id === p.product_id }"
                  @click="pickProduct(p)">
            <span class="prod-top">
              <span class="prod-name">{{ p.name }}</span>
              <span class="prod-meta">{{ p.category }} · {{ p.risk_level }}</span>
            </span>
            <span class="prod-sid">{{ p.semantic_id }}</span>
          </button>
        </div>

        <!-- 展示面板 -->
        <div class="encode-panel" v-if="selected">
          <div class="panel-info">
            <h3 class="pname">{{ selected.name }}</h3>
            <div class="ptags">
              <span class="tag">{{ selected.category }}</span>
              <span class="tag">{{ selected.risk_level }}</span>
              <span class="tag">预期 {{ selected.expected_return }}</span>
              <span class="tag">期限 {{ selected.maturity }}</span>
            </div>
          </div>

          <!-- 编码文本：送入 embedding 的原始产品文本 -->
          <div class="ptext-box">
            <div class="box-title">编码文本 · Product Text
              <span class="dim">拼接后送入 Qwen3-Embedding-8B 编码</span>
            </div>
            <div class="ptext-body">{{ selected.product_text || '—' }}</div>
            <p class="vec-note">
              由「产品名称 · 细分类 · 资产类别 · 生命周期标签 · 产品特点 · 发行机构 · 期限 · 预期收益 · 风险等级」
              按序拼接而成（见本页「编码文本构成」）；该文本编码得到下方 ① 的语义向量，再经 RQ-Kmeans 量化为 ③ 的语义离散 ID
            </p>
          </div>

          <!-- 第一步：产品语义向量 -->
          <div class="vec-box">
              <div class="box-title">① 产品语义向量 · Qwen3-Embedding-8B
                <span class="dim">截取前 {{ demo?.embedding?.vec_show_dim }} / {{ demo?.embedding?.dim }} 维</span>
              </div>
              <div class="vec-bars">
                <div v-for="b in vecBars" :key="b.i" class="vec-col">
                  <div class="vec-bar" :class="b.pos ? 'pos' : 'neg'"
                       :style="{ height: b.h + '%' }"
                       :title="`维度 ${b.i} · 值 ${b.v}`"></div>
                </div>
              </div>
              <p class="vec-note">
                每一根柱 = 该产品语义向量中的 1 个维度分量（共 {{ demo?.embedding?.dim }} 维，此处截取前 24 维展示）；
                青色为正、深色为负，完整向量用于 RQ-Kmeans 聚类生成语义 ID
              </p>
            </div>

          <!-- 第二步：RQ-Kmeans 三层码展示（左 3D 全景 + 右三层平面投影） -->
          <p class="scatter-note">
            左：全部产品在 <b>PCA 3D 空间</b>的分布（可拖拽旋转，切换按钮选择着色层级）；<br>
            右：同一坐标的<b>平面投影</b>，三张图<b>风格统一</b>（彩色圆点，每个圆点 = 该层一个码值，hover 查看组内产品数）——
            L1 实际 {{ groups3d[0] }} 组、L2 实际 {{ groups3d[1] }} 组、L3 编号 {{ groups3d[2] }} 个
            （{{ l3Codes.map(c => fmtToken(2, c)).join(' / ') }}，组内唯一编号，跨组复用）。
            与左侧 3D 图选中的层级联动，非选中层自动弱化。
          </p>
          <div class="rq-layout">
            <!-- 左：3D 全景 -->
            <div class="scatter-big">
              <div class="box-title">② RQ-Kmeans · 3D 全景
                <span class="dim">{{ products.length }} 个产品 · 可拖拽旋转</span>
              </div>
              <div class="layer-switch">
                <button v-for="(nm, i) in layerNames" :key="i" class="lv-btn"
                        :class="{ active: curLayer === i }" @click="curLayer = i">{{ nm }}</button>
              </div>
              <div class="scatter3d big" @mousedown="onSceneDown">
                <div class="s3d-scene" :style="sceneStyle">
                  <div class="s3d-axis ax-x"></div>
                  <div class="s3d-axis ax-y"></div>
                  <div class="s3d-axis ax-z"></div>
                  <div v-for="p in points3d" :key="p.product_id" class="s3d-point"
                       :class="{ sel: selected?.product_id === p.product_id }"
                       :style="{ transform: `translate3d(${p.x}px, ${p.y}px, ${p.z}px)`, background: p['c' + curLayer] }"
                       :title="p.name"></div>
                </div>
              </div>
            </div>

            <!-- 右：三层平面图 -->
            <div class="scatter-plains">
              <div v-for="lv in [0, 1, 2]" :key="lv" class="plain-box"
                   :class="{ muted: lv !== curLayer }">
                <div class="box-title">{{ layerNames[lv] }}
                  <span class="dim">{{ capText(lv) }} · 平面投影</span>
                </div>
                <div class="scatter2d">
                  <!-- 三张图风格统一：均为按码值分组的彩色圆点（hover 看组内产品数） -->
                  <div v-for="g in plainGroups(lv)" :key="'g' + lv + '-' + g.pid" class="p2d"
                       :class="{ sel: isGroupSel(lv, g) }"
                       :style="{ left: p2dX(g.x) + '%', top: p2dY(g.y) + '%', background: g.color }"
                       :title="lv < 2 ? `语义组 ${fmtToken(lv, g.code)} · ${g.n} 个产品` : `编号 ${fmtToken(2, g.code)} · ${g.n} 个产品`"></div>
                </div>
              </div>
            </div>
          </div>

          <!-- 第三步：语义离散 ID（RQ-Kmeans 量化结果） -->
          <div class="sid-box">
            <div class="sid-label">③ 语义离散 ID · Itemic Tokens</div>
            <div class="sid-codes">
              <div class="sid-code" :class="{ lit: showLevel >= 1 }">
                <span class="code-val">{{ fmtToken(0, selected.codes[0]) }}</span>
                <span class="code-name">语义码 L1 · a_</span>
              </div>
              <div class="sid-code" :class="{ lit: showLevel >= 2 }">
                <span class="code-val">{{ fmtToken(1, selected.codes[1]) }}</span>
                <span class="code-name">语义码 L2 · b_</span>
              </div>
              <div class="sid-code" :class="{ lit: showLevel >= 3 }">
                <span class="code-val">{{ fmtToken(2, selected.codes[2]) }}</span>
                <span class="code-name">消歧码 L3 · c_</span>
              </div>
            </div>
            <div class="sid-full" :class="{ lit: showLevel >= 3 }">
              <div class="sid-seq">{{ selected.token_seq }}</div>
            </div>
          </div>
        </div>
      </div>
    </section>

    <!-- ========== 02 训练 ========== -->
    <section id="train" class="stage stage-dark">
      <div class="stage-head">
        <span class="stage-num">02</span>
        <div>
          <h2>OpenOneRec 模型后训练</h2>
          <p class="stage-sub">微调（LoRA / 全参，二选一）→ 离线偏好对齐（可选）</p>
        </div>
      </div>
      <div class="train-flow">
        <div class="train-group">
          <span class="train-group-label">微调 · SFT · 必选（二选一）</span>
          <div class="train-step">
            <div class="ts-index">A</div>
            <h4>LoRA 微调</h4>
            <p>冻结主干、只训练低秩旁路（LoRA），显存占用低、通用能力不易退化；适合资源有限或先跑通流程的场景</p>
            <span class="ts-tag">轻量 · 显存友好</span>
          </div>
          <i class="alt-arrow">或</i>
          <div class="train-step step-core">
            <span class="ts-badge">推荐</span>
            <div class="ts-index">B</div>
            <h4>全参微调</h4>
            <p>即多任务 SFT：用私银多类任务的指令样本混训，样本形如「客户画像 + 行为序列 + 诉求 → 标准答案 SID 序列」。数据要求——任务覆盖全（推荐 / 配置 / 风险 / KYC / 解读等）、指令表达多样、正样本须来自真实成交或专家标注，并掺入通用语料防止通用能力退化</p>
            <span class="ts-tag">多任务样本混训（数据是成败关键）</span>
          </div>
        </div>
        <i class="flow-arrow">→</i>
        <div class="train-step">
          <span class="ts-badge opt">可选</span>
          <div class="ts-index">C</div>
          <h4>离线偏好对齐 + 合规约束</h4>
          <p>用历史偏好对做离线 DPO/GRPO：成交、收藏为正，曝光未互动为负；奖励中加入合规惩罚（越级推荐、KYC / 适当性违规重扣）。私银样本稀疏、容错低，以离线对齐 + 规则硬约束替代在线试错</p>
          <span class="ts-tag">离线 DPO/GRPO + 合规惩罚</span>
          <span class="ts-note">进阶增强 · 不做在线试错</span>
        </div>
      </div>
    </section>

    <!-- ========== 03 生成 ========== -->
    <section id="generate" class="stage">
      <div class="stage-head">
        <span class="stage-num">03</span>
        <div>
          <h2>生成式推荐</h2>
          <p class="stage-sub">用户上下文 + 诉求 → 自回归输出产品 SID 序列与推荐理由</p>
        </div>
      </div>

      <!-- 上：场景页签 + 客户诉求 → 创建并推荐 -->
      <div class="gen-layout">
        <div class="gen-left">
      <el-tabs v-model="genTab" class="gen-tabs">
        <!-- Sheet 1：直接推荐 -->
        <el-tab-pane label="直接推荐" name="client">
          <div class="sheet-form">
            <div class="form-grid cols-2">
              <div class="field">
                <label class="field-label">选择客户（画像上下文）</label>
                <el-select v-model="customerId" filterable placeholder="选择客户">
                  <el-option v-for="u in users" :key="u.customer_id" :value="u.customer_id"
                           :label="`${u.name} · ${u.risk_level || ''} · ${u.asset_tier || ''}`" />
                </el-select>
              </div>
              <div class="field">
                <label class="field-label">客户诉求（指令）</label>
                <textarea v-model="instruction" rows="2" class="instr"
                          placeholder="例：希望稳健增值，兼顾长期收益，避免高风险波动"></textarea>
              </div>
            </div>
            <button class="gen-btn" :disabled="generating" @click="generate()">
              {{ generating ? '生成中 …' : '▶ 开始生成推荐' }}
            </button>
          </div>
        </el-tab-pane>

        <!-- Sheet 2：新客户推荐 -->
        <el-tab-pane label="新客户推荐" name="newuser">
          <el-form ref="nuFormRef" :model="nuModel" :rules="customerRules" label-width="0" class="sheet-form">
            <div class="form-grid">
              <div class="field">
                <label class="field-label">客户姓名</label>
                <el-form-item prop="name" label-width="0">
                  <el-input v-model="nuModel.name" placeholder="如：客户甲" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">风险等级</label>
                <el-form-item prop="risk_level" label-width="0">
                  <el-select v-model="nuModel.risk_level">
                    <el-option v-for="r in CUSTOMER_RISK_LEVELS" :key="r" :value="r"
                             :label="`${r}（${RISK_LABEL[r]}）`" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">资产层级</label>
                <el-form-item prop="asset_tier" label-width="0">
                  <el-select v-model="nuModel.asset_tier">
                    <el-option value="大众私银(600万-1000万)" label="大众私银(600万-1000万)" />
                    <el-option value="核心私银(1000万-5000万)" label="核心私银(1000万-5000万)" />
                    <el-option value="高净值私银(5000万-1亿)" label="高净值私银(5000万-1亿)" />
                    <el-option value="超高净值(1亿以上)" label="超高净值(1亿以上)" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">生命周期</label>
                <el-form-item prop="lifecycle_stage" label-width="0">
                  <el-select v-model="nuModel.lifecycle_stage">
                    <el-option v-for="s in CUSTOMER_LIFECYCLE_STAGES" :key="s" :value="s" :label="s" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">年龄</label>
                <el-form-item prop="age" label-width="0">
                  <el-input-number v-model="nuModel.age" :min="18" :max="90" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">年收入(万)</label>
                <el-form-item prop="annual_income" label-width="0">
                  <el-input-number v-model="nuModel.annual_income" :min="0.01" :precision="2" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">职业</label>
                <el-form-item prop="occupation" label-width="0">
                  <el-select v-model="nuModel.occupation" placeholder="请选择职业">
                    <el-option v-for="o in OCCUPATIONS" :key="o" :value="o" :label="o" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field field-2">
                <label class="field-label">客户诉求（指令）</label>
                <textarea v-model="instruction" rows="2" class="instr"
                          placeholder="例：希望稳健增值，兼顾长期收益，避免高风险波动"></textarea>
              </div>
            </div>
              <button type="button" class="gen-btn" :disabled="generating" @click="createUserAndRecommend">
                {{ generating ? '生成中 …' : '＋ 创建用户并推荐' }}
              </button>
          </el-form>
          </el-tab-pane>

        <!-- Sheet 3：新产品推荐 -->
        <el-tab-pane label="新产品推荐" name="newproduct">
          <el-form ref="npFormRef" :model="npModel" :rules="productRules" label-width="0" class="sheet-form">
            <div class="np-warning">
              <b>⚠ 工程提示</b>：生成式推荐擅长推<b>熟品</b>（已在码本中的产品）。
              想推<b>新品</b>，需在模型生成 SID 后，额外加一层<b>"近似度查找"</b>的工程化实现——
              将新品向量化并编入码本后，通过向量近邻检索找到与之最接近的已有 SID，再做候选回填。
            </div>
            <div class="form-grid">
              <div class="field">
                <label class="field-label">选择客户（为谁推荐）</label>
                <el-select v-model="customerId" filterable placeholder="选择客户">
                  <el-option v-for="u in users" :key="u.customer_id" :value="u.customer_id"
                           :label="`${u.name} · ${u.risk_level || ''} · ${u.asset_tier || ''}`" />
                </el-select>
              </div>
              <div class="field field-2">
                <label class="field-label">客户诉求（指令）</label>
                <textarea v-model="npInstruction" rows="3" class="instr"
                          placeholder="例：我孩子还有 5 年上小学，我想提前存一笔教育金…"></textarea>
              </div>
              <div class="field">
                <label class="field-label">产品名称</label>
                <el-form-item prop="name" label-width="0">
                  <el-input v-model="npModel.name" placeholder="如：示例固收理财A" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">细分类</label>
                <el-form-item prop="category" label-width="0">
                  <el-select v-model="npModel.category">
                    <el-option v-for="c in CATEGORIES" :key="c" :value="c" :label="c" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">资产类别</label>
                <el-form-item prop="asset_class" label-width="0">
                  <el-input v-model="npModel.asset_class" placeholder="固定收益/混合/权益" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">产品风险</label>
                <el-form-item prop="risk_level" label-width="0">
                  <el-select v-model="npModel.risk_level">
                    <el-option v-for="r in RISK_LEVELS" :key="r" :value="r" :label="`${r}（${RISK_LABEL[r]}）`" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">期限</label>
                <el-form-item prop="maturity" label-width="0">
                  <el-select v-model="npModel.maturity" placeholder="期限">
                    <el-option v-for="m in MATURITY_OPTIONS" :key="m" :value="m" :label="m" />
                  </el-select>
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">预期收益</label>
                <el-form-item prop="expected_return" label-width="0">
                  <el-input v-model="npModel.expected_return" placeholder="如 2.8-3.6%" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">起购(万元)</label>
                <el-form-item prop="min_amount" label-width="0">
                  <el-input-number v-model="npModel.min_amount" :min="0.01" :precision="2" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">发行机构</label>
                <el-form-item prop="issuer_name" label-width="0">
                  <el-input v-model="npModel.issuer_name" placeholder="如：某理财子 / 某基金公司" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">产品特点</label>
                <el-form-item prop="features" label-width="0">
                  <el-checkbox-group v-model="npModel.features" class="feat-group">
                    <el-checkbox v-for="f in PRODUCT_FEATURES" :key="f" :value="f">{{ f }}</el-checkbox>
                  </el-checkbox-group>
                  <el-input v-model="npFeatureExtra" class="feat-extra"
                            placeholder="可补充自定义特点，多项用分号分隔" />
                </el-form-item>
              </div>
              <div class="field">
                <label class="field-label">生命周期标签</label>
                <el-form-item prop="life_stage_tags" label-width="0">
                  <el-checkbox-group v-model="npModel.life_stage_tags" class="feat-group">
                    <el-checkbox v-for="t in LIFE_STAGE_TAGS" :key="t" :value="t">{{ t }}</el-checkbox>
                  </el-checkbox-group>
                </el-form-item>
              </div>
            </div>
              <button type="button" class="gen-btn" :disabled="generating" @click="createProductAndRecommend">
                {{ generating ? '生成中 …' : '＋ 创建产品并推荐' }}
              </button>
          </el-form>
          </el-tab-pane>
        </el-tabs>

        <div v-if="genError" class="gen-error">{{ genError }}</div>
        <div v-if="lastCreated" class="created-note">{{ lastCreated }}</div>
        </div>

        <!-- 下：模型输入用户画像 → 自回归 token 流 → 推荐结果 -->
        <div class="gen-right">
          <div class="gen-input">
            <!-- 未生成前：占位卡片，保持结构稳定 -->
            <div v-if="!genResult?.customer" class="ctx-placeholder">
              <div class="box-title">模型输入 · 用户画像</div>
              <p class="ph-line">点击上方「开始生成推荐」后，此处展示模型读取到的用户画像与持仓上下文。</p>
              <p class="ctx-note">画像 + 诉求共同作为模型输入上下文，驱动自回归逐 token 生成推荐 SID</p>
            </div>
            <div v-else class="ctx-box">
              <div class="box-title">模型输入 · 用户画像</div>
              <p class="ctx-line">{{ genResult.customer.name }} · 风险 {{ genResult.customer.risk_level }}
                · {{ genResult.customer.lifecycle }} · {{ genResult.customer.asset_tier }}</p>
              <p class="ctx-line dim">当前持仓 {{ genResult.customer.holdings_count }} 笔
                <span v-if="genResult.customer.holdings?.length">（前 {{ genResult.customer.holdings.length }} 笔）</span>
              </p>
              <ul class="holdings" v-if="genResult.customer.holdings?.length">
                <li v-for="(h, i) in genResult.customer.holdings" :key="i">
                  <span class="h-name">{{ h.name }}</span>
                  <span class="dim">{{ h.category }} · {{ h.amount }}</span>
                </li>
              </ul>
              <div v-if="genResult.behavior?.summary_text" class="beh-box">
                <p class="ctx-line">
                  <span class="beh-tag">行为摘要</span>{{ genResult.behavior.summary_text }}
                </p>
                <p class="ctx-line dim">
                  行为修正权重 β = {{ genResult.behavior.beta }}
                  <span v-if="!genResult.behavior.confident" class="beh-hint">（置信度不足，风险档不收紧）</span>
                </p>
              </div>
              <p class="ctx-note">画像 + 诉求共同作为模型输入上下文，驱动自回归逐 token 生成推荐 SID</p>
            </div>
          </div>

          <div class="gen-output">
          <!-- 生成 token 流 -->
          <div class="token-stream">
            <div class="box-title">自回归生成 token 流</div>
            <div class="tokens">
              <span class="tok" :class="{ dim: !typedTokens.length }" v-if="!typedTokens.length">等待生成 …</span>
              <template v-for="(t, i) in typedTokens" :key="i">
                <span class="tok lit" :class="{ ctl: t.startsWith('<|') }">{{ t }}</span>
              </template>
            </div>
          </div>

          <!-- 候选结果 -->
          <div class="cands">
            <div v-if="!visibleCandidates().length" class="cands-empty">
              点击「开始生成推荐」，观察模型逐 token 输出产品语义 ID 与推荐理由。
            </div>
            <div v-for="(c, idx) in visibleCandidates()" :key="c.product_id" class="cand">
              <div class="cand-left">
                <div class="cand-name">{{ c.name }}</div>
                <div class="cand-meta">{{ c.category }} · {{ c.risk_level }} · 预期 {{ c.expected_return }}</div>
                <div class="cand-sid">
                  <span v-for="(cd, i) in c.codes" :key="i" class="sid-chip">{{ fmtToken(i, cd) }}</span>
                  <span class="sid-str">{{ c.semantic_id }}</span>
                </div>
              </div>
              <div class="cand-right">
                <div class="score-row">
                  <span class="score-label">语义相似度</span>
                  <div class="score-bar"><i :style="{ width: (c.score * 100).toFixed(1) + '%' }"></i></div>
                  <span class="score-val">{{ (c.score * 100).toFixed(1) }}%</span>
                </div>
                <p class="cand-reason">{{ c.reason }}</p>
              </div>
            </div>
          </div>
          </div>
        </div>
      </div>
    </section>

    <!-- ========== 04 对比 ========== -->
    <section id="compare" class="stage stage-dark">
      <div class="stage-head">
        <span class="stage-num">04</span>
        <div>
          <h2>生成式 vs LLM 推荐对比</h2>
          <p class="stage-sub">提示词输入规模对比 · 双方推荐产品对照</p>
        </div>
      </div>

      <div class="vs-box" v-if="genResult">
        <button class="vs-btn" :disabled="vsLoading" @click="vsLlm">
          <template v-if="vsLoading">LLM 推荐生成中 …</template>
          <template v-else-if="vsResult">重新对比 · VS LLM 推荐</template>
          <template v-else>VS LLM 推荐</template>
        </button>
        <div v-if="vsResult" class="vs-panel">
          <div class="box-title">提示词长度对比</div>
          <div class="vs-bars">
            <div class="vs-row">
              <span class="vs-label">生成式推荐</span>
              <div class="vs-track"><i class="gen" style="width: 1%"></i></div>
              <span class="vs-val">{{ vsResult.compare.generative.chars.toLocaleString() }} 字符<br><small>诉求+画像文本</small></span>
            </div>
            <div class="vs-row">
              <span class="vs-label">LLM 文本推荐</span>
              <div class="vs-track"><i class="llm" :style="{ width: vsWidth + '%' }"></i></div>
              <span class="vs-val">{{ vsResult.compare.llm.chars.toLocaleString() }} 字符</span>
            </div>
          </div>
          <p class="vs-note">
            生成式：{{ vsResult.compare.generative.input_desc }}；<br>
            LLM：{{ vsResult.compare.llm.input_desc }}
          </p>

          <div class="vs-actions">
            <button class="prompt-btn" @click="showGenPrompt = !showGenPrompt">
              {{ showGenPrompt ? '收起生成式提示词' : '显示生成式提示词' }}
            </button>
            <button class="prompt-btn" @click="showLlmPrompt = !showLlmPrompt">
              {{ showLlmPrompt ? '收起 LLM 提示词' : '显示 LLM 提示词' }}
            </button>
          </div>
          <pre v-if="showGenPrompt" class="vs-prompt">{{ vsResult.compare.generative.prompt }}</pre>
          <pre v-if="showLlmPrompt" class="vs-prompt">{{ vsResult.compare.llm.prompt }}</pre>

          <!-- LLM 推荐产品 -->
          <div class="box-title" style="margin-top: 18px">LLM 文本推荐产品</div>
          <div class="cands" v-if="vsResult.llm.candidates.length">
            <div v-for="(c, idx) in vsResult.llm.candidates" :key="'llm' + idx" class="cand">
              <div class="cand-left">
                <div class="cand-name">{{ c.name }}</div>
                <div class="cand-meta">{{ c.category }} · {{ c.risk_level }} · 预期 {{ c.expected_return }}</div>
                <div class="cand-sid">
                  <span class="sid-str">{{ c.semantic_id }}</span>
                </div>
              </div>
              <div class="cand-right">
                <p class="cand-reason">{{ c.reason }}</p>
              </div>
            </div>
          </div>
          <div v-else class="cands-empty">LLM 未能返回有效产品</div>
        </div>
      </div>
      <div v-else class="stage-loading">
        先在「03 生成式推荐」点击「开始生成推荐」，即可在此与 LLM 文本推荐做提示词与产品对比。
      </div>
    </section>

    <!-- 结尾 -->
    <footer class="foot">
      <p>OpenOneRec 生成式推荐 · 私银产品推荐场景原理演示</p>
      <p class="foot-sub">数据：Qwen3-Embedding-8B 真实编码 · 产品语义 ID 由 RQ-Kmeans 实时量化</p>
    </footer>
  </div>
</template>

<style scoped>
.onerec-page {
  min-height: 100vh;
  background: #070b12;
  color: #dbe6ff;
  font-family: -apple-system, 'PingFang SC', 'Microsoft YaHei', sans-serif;
  --acc: #53d9ff;
  --line: rgba(255, 255, 255, 0.08);
  overflow-x: hidden;
}
em { font-style: normal; color: var(--acc); }
b { color: var(--acc); font-weight: 600; }

/* ---------- 顶栏 ---------- */
.top-nav {
  position: sticky; top: 0; z-index: 50;
  display: flex; align-items: center; justify-content: space-between;
  padding: 0 40px; height: 56px;
  background: rgba(7, 11, 18, 0.82);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid var(--line);
}
.brand { display: flex; align-items: baseline; gap: 12px; cursor: pointer; }
.brand-mark { font-size: 18px; font-weight: 700; letter-spacing: 1px; color: #fff; }
.brand-mark::before { content: '◆ '; color: var(--acc); }
.brand-sub { font-size: 12px; color: #71809e; }
.nav-links { display: flex; align-items: center; gap: 26px; }
.nav-links a { color: #8fa1c4; font-size: 13px; text-decoration: none; transition: color .2s; }
.nav-links a:hover { color: var(--acc); }
.back-btn {
  background: transparent; border: 1px solid #2a3a5c; color: #c9d6f2;
  padding: 6px 14px; border-radius: 6px; font-size: 13px; cursor: pointer; transition: all .2s;
}
.back-btn:hover { border-color: var(--acc); color: var(--acc); }
.back-btn.solid { background: var(--acc); border-color: var(--acc); color: #06121f; font-weight: 600; }

/* ---------- Hero ---------- */
.hero {
  position: relative;
  padding: 110px 40px 70px;
  max-width: 1080px; margin: 0 auto;
}
.hero-glow {
  position: absolute; inset: -60px -20% auto;
  height: 520px;
  background: radial-gradient(ellipse at 50% 0%, rgba(83, 217, 255, 0.16), transparent 65%);
  pointer-events: none;
}
.hero-eyebrow {
  font-size: 13px; letter-spacing: 3px; color: var(--acc);
  text-transform: uppercase; margin-bottom: 22px;
  animation: rise .8s ease both;
}
.hero-title {
  font-size: 54px; line-height: 1.14; font-weight: 700; color: #f4f8ff;
  margin: 0 0 24px; letter-spacing: 1px;
  animation: rise .8s .1s ease both;
}
.hero-sub {
  max-width: 620px; font-size: 16px; line-height: 1.8; color: #93a5c8;
  margin: 0 0 32px; animation: rise .8s .2s ease both;
}
.hero-cta { display: flex; align-items: center; gap: 20px; animation: rise .8s .3s ease both; }
.cta-primary {
  background: var(--acc); color: #06121f; font-weight: 700;
  padding: 12px 28px; border-radius: 8px; text-decoration: none; font-size: 15px;
  transition: transform .2s, box-shadow .2s;
}
.cta-primary:hover { transform: translateY(-2px); box-shadow: 0 8px 30px rgba(83, 217, 255, 0.3); }
.cta-note { font-size: 12px; color: #5f6f8f; }

/* OneRec 生成式推荐 · 三阶段 */
.paradigm {
  margin-top: 70px; animation: rise .9s .4s ease both;
}
.para-head { font-size: 15px; font-weight: 600; margin-bottom: 18px; }
.para-head.new { color: var(--acc); }
.para-head::before { content: '▸ '; }
.para-steps { display: flex; align-items: stretch; gap: 14px; }
.pstep {
  flex: 1; border: 1px solid var(--line); border-radius: 12px; padding: 20px 22px;
  background: rgba(255, 255, 255, 0.02); transition: border-color .2s, transform .2s;
}
.pstep:hover { border-color: rgba(83, 217, 255, 0.45); transform: translateY(-3px); }
.pstep-num {
  display: inline-flex; align-items: center; justify-content: center;
  width: 30px; height: 30px; border-radius: 50%; margin-bottom: 12px;
  background: rgba(83, 217, 255, 0.12); color: var(--acc); font-weight: 700; font-size: 14px;
}
.pstep h4 { margin: 0 0 8px; font-size: 15px; color: #f4f8ff; }
.pstep p { margin: 0; font-size: 12px; line-height: 1.8; color: #8fa1c4; }
.para-note { margin-top: 16px; font-size: 12px; color: #5f6f8f; }

/* ---------- 区块通用 ---------- */
.stage { padding: 84px 40px; max-width: 1080px; margin: 0 auto; }
.stage-dark { border-top: 1px solid var(--line); border-bottom: 1px solid var(--line); }
.stage-head { display: flex; align-items: flex-start; gap: 18px; margin-bottom: 38px; }
.stage-num {
  font-size: 26px; font-weight: 800; color: transparent;
  -webkit-text-stroke: 1px var(--acc); opacity: .9;
}
.stage-head h2 { font-size: 28px; margin: 0 0 8px; color: #f4f8ff; }
.stage-sub { margin: 0; color: #71809e; font-size: 14px; }
.stage-loading { padding: 60px; text-align: center; color: #5f6f8f; }
.std-note {
  display: inline-block; margin: -14px 0 26px;
  font-size: 12.5px; line-height: 1.8; color: #8fa1c4;
  background: rgba(83, 217, 255, 0.05); border: 1px solid rgba(83, 217, 255, 0.18);
  border-radius: 8px; padding: 10px 16px;
}
.std-note b { color: #c9d6f2; font-weight: 600; }
.std-note em { color: var(--acc); font-style: normal; font-family: Consolas, monospace; }

/* ---------- 01 编码 ---------- */
.encode-grid {
  position: relative;
  display: grid;
  grid-template-columns: 320px 1fr;
  gap: 24px;
  align-items: stretch;
}
/* 产品列表贴合右侧面板高度：脱离流式布局、按面板高度撑满整列，超高时内部滚动，
   避免 60+ 个产品把整行撑到数千像素、右侧面板被拉伸出大片空白 */
.prod-list {
  position: absolute; top: 0; bottom: 0; left: 0;
  width: 320px;
  overflow-y: auto;
  border: 1px solid var(--line); border-radius: 12px;
  background: rgba(255, 255, 255, 0.02);
}
.list-title { padding: 12px 16px; font-size: 12px; color: #71809e; border-bottom: 1px solid var(--line); }
.prod-item {
  display: flex; flex-direction: column; align-items: stretch; gap: 4px;
  width: 100%; padding: 11px 16px; background: transparent; border: 0; border-bottom: 1px solid rgba(255,255,255,0.04);
  color: #c9d6f2; cursor: pointer; text-align: left; transition: background .15s;
}
.prod-item:hover { background: rgba(83, 217, 255, 0.06); }
.prod-item.active { background: rgba(83, 217, 255, 0.1); }
.prod-top { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.prod-name { font-size: 13px; flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.prod-meta { font-size: 11px; color: #5f6f8f; flex-shrink: 0; }
.prod-sid { font-family: Consolas, monospace; font-size: 10.5px; color: var(--acc); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

.encode-panel {
  grid-column: 2;
  border: 1px solid var(--line); border-radius: 12px; padding: 24px;
  background: rgba(255, 255, 255, 0.02);
  display: flex; flex-direction: column; gap: 24px;
}
.pname { margin: 0 0 10px; font-size: 20px; color: #f4f8ff; }
.ptags { display: flex; gap: 8px; flex-wrap: wrap; }
.tag { font-size: 11px; padding: 3px 10px; border-radius: 4px; background: #131c30; color: #9db0d4; }
.panel-info { width: 100%; }
.vec-box { width: 100%; }
.ptext-box { width: 100%; }
.ptext-body {
  font-family: Consolas, monospace; font-size: 12px; line-height: 1.9;
  color: #c9d6f2; word-break: break-all;
  border: 1px solid var(--line); border-radius: 8px;
  background: #0d1424; padding: 12px 14px;
}

.sid-box { width: 100%; }
.sid-label { font-size: 12px; color: #71809e; margin-bottom: 10px; }
.sid-codes { display: flex; gap: 12px; margin-bottom: 12px; max-width: 780px; }
.sid-code {
  flex: 1; text-align: center; padding: 14px 0; border-radius: 8px;
  border: 1px solid #22314f; background: #0d1424; opacity: .35;
  transform: translateY(8px); transition: all .45s ease;
}
.sid-code.lit { opacity: 1; transform: translateY(0); border-color: var(--acc); box-shadow: 0 0 18px rgba(83,217,255,0.25); }
.code-val { display: block; font-size: 15px; font-weight: 700; color: var(--acc); font-family: Consolas, monospace; }
.code-name { display: block; font-size: 11px; color: #8fa1c4; margin-top: 4px; }
.sid-full { font-size: 13px; color: #c9d6f2; opacity: .35; transition: opacity .5s; }
.sid-full.lit { opacity: 1; }
.sid-seq {
  font-family: Consolas, monospace; font-size: 12px; color: var(--acc);
  word-break: break-all; line-height: 1.7; margin-bottom: 6px;
}

.box-title { font-size: 12px; color: #8fa1c4; margin-bottom: 12px; }
.box-title .dim { color: #5f6f8f; margin-left: 8px; }

.vec-bars { display: flex; align-items: flex-end; gap: 3px; height: 130px; padding-top: 10px; }
.vec-col { flex: 1; display: flex; align-items: flex-end; height: 100%; }
.vec-bar { width: 100%; border-radius: 2px 2px 0 0; transition: height .5s ease; }
.vec-bar.pos { background: linear-gradient(180deg, var(--acc), rgba(83,217,255,0.35)); }
.vec-bar.neg { background: linear-gradient(180deg, #2a3a5c, #16203a); }
.vec-note { margin: 10px 0 0; font-size: 11.5px; line-height: 1.8; color: #5f6f8f; }

/* CSS 3D 聚类散点（自绘）：左右结构（左 3D 全景 + 右三层平面投影） */
.rq-layout { display: grid; grid-template-columns: 1.15fr 1fr; gap: 16px; align-items: start; }
.scatter-big {
  border: 1px solid var(--line); border-radius: 12px; padding: 12px 14px;
  background: rgba(255, 255, 255, 0.02);
}
.scatter3d {
  position: relative; height: 240px; width: 100%;
  perspective: 950px; cursor: grab; overflow: hidden;
  background: radial-gradient(circle at 50% 45%, rgba(83,217,255,0.07), transparent 70%);
}
.scatter3d.big { height: 420px; }
.scatter3d:active { cursor: grabbing; }
.layer-switch { display: flex; gap: 6px; margin: 10px 0; flex-wrap: wrap; }
.lv-btn {
  border: 1px solid #2a3a5c; background: transparent; color: #8fa1c4;
  font-size: 12px; padding: 3px 12px; border-radius: 5px; cursor: pointer; transition: all .2s;
}
.lv-btn:hover { border-color: var(--acc); color: var(--acc); }
.lv-btn.active { background: var(--acc); border-color: var(--acc); color: #06121f; font-weight: 600; }
.scatter-plains { display: flex; flex-direction: column; gap: 12px; }
.plain-box {
  border: 1px solid var(--line); border-radius: 10px; padding: 10px 12px;
  background: rgba(255, 255, 255, 0.02);
  transition: opacity .25s, filter .25s, border-color .25s;
}
/* 非当前着色层：弱化（灰度 + 降透明），突出 3D 图选中的层级 */
.plain-box.muted { opacity: .38; filter: grayscale(.55); border-color: rgba(255, 255, 255, 0.04); }
.scatter2d {
  position: relative; height: 118px; border-radius: 8px; overflow: hidden;
  background: radial-gradient(circle at 50% 45%, rgba(83, 217, 255, 0.07), transparent 70%);
  border: 1px solid var(--line);
}
.p2d {
  position: absolute; width: 7px; height: 7px; margin: -3.5px 0 0 -3.5px;
  border-radius: 50%; opacity: .9;
}
.p2d.sel {
  width: 13px; height: 13px; margin: -6.5px 0 0 -6.5px;
  background: #fff !important; box-shadow: 0 0 10px rgba(83, 217, 255, 0.9);
}
.s3d-scene {
  position: absolute; inset: 0;
  transform-style: preserve-3d;
}
.s3d-axis { position: absolute; left: 50%; top: 50%; height: 1px; width: 120px; background: linear-gradient(90deg, transparent, #3a4f75, transparent); opacity: .5; }
.ax-x { transform: translateX(-60px) rotateY(90deg); }
.ax-y { transform: translateX(-60px) rotateX(90deg); }
.ax-z { transform: translateX(-60px); }
.s3d-point {
  position: absolute; left: 50%; top: 50%;
  width: 8px; height: 8px; margin: -4px 0 0 -4px;
  border-radius: 50%; opacity: .85;
  transition: width .18s, height .18s, margin .18s, box-shadow .18s;
}
.s3d-point.sel {
  width: 17px; height: 17px; margin: -8.5px 0 0 -8.5px;
  background: #fff !important; opacity: 1;
  box-shadow: 0 0 14px rgba(83, 217, 255, 0.9);
}
.scatter-note { font-size: 11.5px; color: #5f6f8f; line-height: 1.7; margin: 0 0 10px; }
.scatter-note b { color: #8fa1c4; }

/* ---------- 02 训练 ---------- */
.train-flow { display: flex; align-items: stretch; gap: 14px; }
.train-group {
  flex: 2; display: flex; align-items: stretch; gap: 12px;
  border: 1px dashed rgba(83, 217, 255, 0.4); border-radius: 14px;
  padding: 16px 14px 14px; position: relative;
}
.train-group-label {
  position: absolute; top: -9px; left: 16px;
  font-size: 10px; padding: 2px 10px; border-radius: 10px; font-weight: 600;
  background: #101a2e; color: var(--acc); border: 1px solid rgba(83, 217, 255, 0.4);
}
.alt-arrow { align-self: center; color: #5f6f8f; font-size: 12px; font-style: normal; flex-shrink: 0; }
.train-step {
  flex: 1; border: 1px solid var(--line); border-radius: 12px; padding: 22px;
  background: rgba(255, 255, 255, 0.02); transition: border-color .2s, transform .2s;
  position: relative;
}
.train-step:hover { border-color: rgba(83, 217, 255, 0.45); transform: translateY(-3px); }
.train-step.step-core {
  position: relative;
  border-color: rgba(83, 217, 255, 0.55);
  box-shadow: 0 0 22px rgba(83, 217, 255, 0.12);
}
.ts-badge {
  position: absolute; top: -9px; right: 14px;
  font-size: 10px; padding: 2px 8px; border-radius: 10px;
  background: var(--acc); color: #06121f; font-weight: 700;
}
.ts-badge.opt {
  background: #1b2740; color: #8fa1c4; border: 1px solid #2a3a5c; font-weight: 600;
}
.ts-note { display: block; margin-top: 10px; font-size: 11px; color: #5f6f8f; }
.ts-index {
  display: inline-flex; align-items: center; justify-content: center;
  width: 30px; height: 30px; border-radius: 50%; margin-bottom: 14px;
  background: rgba(83, 217, 255, 0.12); color: var(--acc); font-weight: 700; font-size: 14px;
}
.train-step h4 { margin: 0 0 8px; font-size: 15px; color: #f4f8ff; }
.train-step p { margin: 0 0 14px; font-size: 12.5px; line-height: 1.7; color: #8fa1c4; }
.ts-tag { font-size: 11px; color: #5f6f8f; background: #101a2e; padding: 4px 10px; border-radius: 4px; }
.flow-arrow { align-self: center; color: #3d4f73; font-style: normal; flex-shrink: 0; }

/* ---------- 03 生成 ---------- */
/* 上下结构：上为场景页签 + 表单，下为 用户画像 → token 流 → 推荐结果 */
.gen-layout { display: grid; grid-template-columns: 1fr; gap: 24px; align-items: start; }
.gen-left { display: flex; flex-direction: column; }
.gen-right { display: flex; flex-direction: column; gap: 16px; }
.gen-input { display: flex; flex-direction: column; gap: 12px; }
/* 未生成前的占位卡片 */
.ctx-placeholder {
  border: 1px dashed #2a3a5c; border-radius: 8px; padding: 12px 14px;
}
.ph-line { margin: 4px 0; font-size: 12px; line-height: 1.7; color: #5f6f8f; }
.field-label { display: block; font-size: 12px; color: #8fa1c4; }
.instr {
  background: #0d1424; border: 1px solid #22314f; border-radius: 8px; color: #dbe6ff;
  padding: 12px; font-size: 13px; line-height: 1.6; resize: vertical; font-family: inherit;
}
.instr:focus { outline: none; border-color: var(--acc); }
.gen-btn {
  background: var(--acc); color: #06121f; border: 0; border-radius: 8px;
  padding: 13px 0; font-size: 15px; font-weight: 700; cursor: pointer;
  transition: transform .15s, box-shadow .2s;
}
.gen-btn:hover:not(:disabled) { transform: translateY(-1px); box-shadow: 0 6px 24px rgba(83,217,255,0.3); }
.gen-btn:disabled { opacity: .5; cursor: not-allowed; }
.sid-rebuild-btn { margin-left: auto; padding: 10px 18px; font-size: 13px; white-space: nowrap; }
.gen-error { color: #ff7a7a; font-size: 13px; }
.created-note {
  color: #5ee6a8; font-size: 12px; line-height: 1.6;
  border: 1px solid rgba(94, 230, 168, 0.3); background: rgba(94, 230, 168, 0.08);
  border-radius: 8px; padding: 8px 12px; word-break: break-all;
}

/* 03 生成 · 三个场景 sheet tabs */
.gen-tabs { margin-top: 2px; }
.sheet-form { display: flex; flex-direction: column; gap: 12px; padding-top: 6px; }
/* 新产品推荐 · 工程化提示 */
.np-warning {
  font-size: 12px; line-height: 1.8; color: #c9b872;
  background: rgba(255, 201, 77, 0.08); border: 1px solid rgba(255, 201, 77, 0.3);
  border-radius: 8px; padding: 10px 14px; margin-bottom: 6px;
}
.np-warning b { color: #ffc94d; font-weight: 600; }
.gen-tabs :deep(.el-tabs__nav-wrap::after) { background: var(--line); }
.gen-tabs :deep(.el-tabs__item) { color: #8fa1c4; font-size: 13px; }
.gen-tabs :deep(.el-tabs__item.is-active) { color: var(--acc); }
.gen-tabs :deep(.el-tabs__active-bar) { background: var(--acc); }
.gen-tabs :deep(.el-tabs__content) { overflow: visible; }
.gen-tabs :deep(.el-tabs__item) { height: 40px; line-height: 40px; }
/* 表单控件暗色适配 */
.gen-tabs :deep(.el-input__wrapper), .gen-tabs :deep(.el-select__wrapper),
.gen-tabs :deep(.el-input-number) {
  background: #0d1424; border-radius: 8px; box-shadow: 0 0 0 1px #22314f inset;
}
.gen-tabs :deep(.el-input__inner), .gen-tabs :deep(.el-select__placeholder),
.gen-tabs :deep(.el-select__selected-item), .gen-tabs :deep(.el-input-number__inner) {
  color: #dbe6ff; font-size: 12.5px;
}
/* 表单多列网格：默认一行 3 列；.cols-2 一行 2 列；.field-2 跨两列 */
.form-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px 14px; align-items: start; }
.form-grid.cols-2 { grid-template-columns: repeat(2, 1fr); }
.field { display: flex; flex-direction: column; gap: 4px; min-width: 0; }
.field-2 { grid-column: span 2; }
/* 数字输入框默认 150px，拉满所在列宽 */
.sheet-form :deep(.el-input-number) { width: 100%; }
/* el-form 化后的 sheet：抹平 form-item 默认外边距，错误信息纳入文档流，避免破坏网格间距 */
.sheet-form :deep(.el-form-item) { margin-bottom: 0; }
.sheet-form :deep(.el-form-item__error) { position: static; padding-top: 2px; line-height: 1.4; }
/* 复选框组（产品特点 / 生命周期标签）暗色适配 */
.sheet-form :deep(.el-checkbox-group) { display: flex; flex-wrap: wrap; gap: 2px 12px; }
.sheet-form :deep(.el-checkbox) { margin-right: 0; height: 24px; }
.sheet-form :deep(.el-checkbox__label) { color: #dbe6ff; font-size: 12.5px; }
.sheet-form :deep(.el-checkbox__inner) { background: #0d1424; border-color: #22314f; }
.sheet-form :deep(.el-checkbox__input.is-checked .el-checkbox__inner) { background: var(--acc); border-color: var(--acc); }
.sheet-form :deep(.el-checkbox__input.is-checked + .el-checkbox__label) { color: var(--acc); }
.sheet-form :deep(.feat-extra) { margin-top: 6px; }
.gen-tabs :deep(.el-textarea__inner) { background: #0d1424; color: #dbe6ff; font-size: 12.5px; }
.ctx-box { border: 1px solid var(--line); border-radius: 8px; padding: 12px 14px; margin-top: 4px; }
.ctx-line { margin: 4px 0; font-size: 12px; color: #c9d6f2; }
.ctx-line.dim { color: #5f6f8f; }
.holdings { list-style: none; margin: 8px 0 0; padding: 0; display: flex; flex-direction: column; gap: 5px; }
.holdings li { display: flex; justify-content: space-between; gap: 10px; font-size: 11.5px; color: #c9d6f2; }
.holdings .h-name { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.holdings .dim { color: #5f6f8f; flex-shrink: 0; }
.beh-box { margin-top: 10px; padding-top: 8px; border-top: 1px dashed rgba(255,255,255,0.08); }
.beh-tag {
  display: inline-block; margin-right: 6px; padding: 1px 7px; border-radius: 4px;
  font-size: 10.5px; color: #06121f; background: var(--acc); font-weight: 600;
}
.beh-hint { color: #7a6a3a; }
.ctx-note { margin: 10px 0 0; padding-top: 8px; border-top: 1px dashed rgba(255,255,255,0.08); font-size: 11px; line-height: 1.7; color: #71809e; }

.gen-output { display: flex; flex-direction: column; gap: 16px; }
.token-stream {
  border: 1px solid var(--line); border-radius: 12px; padding: 16px 18px;
  background: #0a0f1c;
}
.tokens {
  min-height: 44px; display: flex; flex-wrap: wrap; align-items: center; gap: 4px;
  font-family: Consolas, monospace; font-size: 13px;
}
.tok {
  display: inline-flex; align-items: center; justify-content: center;
  min-width: 26px; height: 30px; padding: 0 8px; border-radius: 5px;
  background: #131c30; color: #5f6f8f; border: 1px solid #22314f;
  opacity: 0; transform: scale(.7);
  transition: all .25s ease;
}
.tok.lit { opacity: 1; transform: scale(1); color: var(--acc); border-color: rgba(83,217,255,0.5); box-shadow: 0 0 12px rgba(83,217,255,0.25); }
.tok.ctl { color: #7fd6a8; border-color: rgba(127, 214, 168, 0.45); background: rgba(127, 214, 168, 0.08); box-shadow: 0 0 12px rgba(127, 214, 168, 0.2); }
.cands { display: flex; flex-direction: column; gap: 12px; }
.cands-empty {
  border: 1px dashed #22314f; border-radius: 12px; padding: 40px 20px;
  text-align: center; color: #5f6f8f; font-size: 13px;
}
/* VS LLM 推荐对比 */
.vs-box { margin-top: 4px; }
.vs-btn {
  width: 100%; padding: 11px 0; border-radius: 8px; cursor: pointer;
  border: 1px solid rgba(255, 201, 77, 0.5); background: rgba(255, 201, 77, 0.08);
  color: #ffc94d; font-size: 13px; font-weight: 600; transition: all .2s;
}
.vs-btn:hover:not(:disabled) { background: rgba(255, 201, 77, 0.16); }
.vs-btn:disabled { opacity: .5; cursor: not-allowed; }
.vs-panel {
  margin-top: 12px; border: 1px solid var(--line); border-radius: 12px;
  padding: 16px 18px; background: #0a0f1c;
}
.vs-bars { display: flex; flex-direction: column; gap: 8px; }
.vs-row { display: flex; align-items: center; gap: 10px; }
.vs-label { width: 92px; font-size: 12px; color: #c9d6f2; flex-shrink: 0; }
.vs-track { flex: 1; height: 10px; border-radius: 5px; background: #131c30; overflow: hidden; }
.vs-track i { display: block; height: 100%; border-radius: 5px; }
.vs-track i.gen { background: linear-gradient(90deg, var(--acc), rgba(83, 217, 255, 0.4)); }
.vs-track i.llm { background: linear-gradient(90deg, #ffc94d, rgba(255, 201, 77, 0.4)); }
.vs-val { font-size: 12px; color: #8fa1c4; flex-shrink: 0; min-width: 118px; text-align: right; font-family: Consolas, monospace; line-height: 1.3; }
.vs-val small { font-size: 10px; color: #5f6f8f; }
.vs-note { font-size: 11px; line-height: 1.7; color: #5f6f8f; margin: 10px 0 0; }
.vs-title { display: flex; align-items: center; justify-content: space-between; }
.prompt-btn {
  font-size: 11px; padding: 3px 10px; border-radius: 4px; cursor: pointer;
  border: 1px solid #3a4f75; background: transparent; color: #8fa1c4; transition: all .2s;
}
.prompt-btn:hover { border-color: var(--acc); color: var(--acc); }
.vs-actions { display: flex; gap: 8px; margin-top: 12px; flex-wrap: wrap; }
.vs-prompt {
  margin: 0 0 12px; padding: 12px 14px; background: #0d1424; color: #9db0d4;
  border: 1px solid #22314f; border-radius: 8px; font-size: 11px; line-height: 1.7;
  font-family: Consolas, monospace; white-space: pre-wrap; word-break: break-all;
  max-height: 300px; overflow-y: auto;
}
.cand {
  display: flex; justify-content: space-between; gap: 18px;
  border: 1px solid var(--line); border-radius: 12px; padding: 16px 18px;
  background: rgba(255, 255, 255, 0.02);
  animation: rise .5s ease both;
}
.cand-name { font-size: 15px; font-weight: 600; color: #f4f8ff; }
.cand-meta { font-size: 12px; color: #71809e; margin: 5px 0 9px; }
.cand-sid { display: flex; align-items: center; gap: 6px; }
.sid-chip {
  display: inline-flex; align-items: center; justify-content: center;
  min-width: 60px; height: 26px; padding: 0 6px; border-radius: 5px;
  font-family: Consolas, monospace; font-size: 11px;
  background: rgba(83, 217, 255, 0.12); color: var(--acc); border: 1px solid rgba(83, 217, 255, 0.4);
}
.sid-str { font-family: Consolas, monospace; font-size: 12px; color: #8fa1c4; margin-left: 4px; }
.cand-right { flex: 1; max-width: 55%; }
.score-row { display: flex; align-items: center; gap: 10px; margin-bottom: 8px; }
.score-label { font-size: 11px; color: #5f6f8f; flex-shrink: 0; }
.score-bar { flex: 1; height: 5px; border-radius: 3px; background: #131c30; overflow: hidden; }
.score-bar i { display: block; height: 100%; background: linear-gradient(90deg, #7c6bff, var(--acc)); border-radius: 3px; transition: width .8s ease; }
.score-val { font-size: 11px; color: var(--acc); font-family: Consolas, monospace; flex-shrink: 0; }
.cand-reason { margin: 0; font-size: 12.5px; line-height: 1.7; color: #b6c6e8; }

/* ---------- 结尾 ---------- */
.foot {
  border-top: 1px solid var(--line); padding: 56px 40px;
  text-align: center; color: #71809e; font-size: 13px;
}
.foot-sub { font-size: 12px; color: #4d5c7a; margin: 8px 0 22px; }

@keyframes rise {
  from { opacity: 0; transform: translateY(18px); }
  to { opacity: 1; transform: translateY(0); }
}

@media (max-width: 900px) {
  .encode-grid { grid-template-columns: 1fr; }
  .encode-panel { grid-column: auto; }
  .prod-list { position: static; width: 100%; max-height: 320px; }
  /* 窄屏下表单退回单列，跨列字段复位 */
  .form-grid, .form-grid.cols-2 { grid-template-columns: 1fr; }
  .field-2 { grid-column: auto; }
  .para-steps, .train-flow { flex-direction: column; }
  .flow-arrow { transform: rotate(90deg); align-self: center; }
  .hero-title { font-size: 36px; }
  .nav-links a { display: none; }
}
</style>
