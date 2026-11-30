// 客户/产品表单选项的唯一来源（4 处表单共用，避免各写一份）

// 客户职业
export const OCCUPATIONS = [
  '企业高管', '企业主', '专业人士（律师·医生）', '金融从业', '互联网高管',
  '退休企业家', '私募合伙人', '自由职业', '其他',
]

// 产品特点（复选框选项；另可补充自定义文本）
export const PRODUCT_FEATURES = [
  '稳健运作', '低波动', '长期增值', '季度分红', '流动性好',
  'AAA级底层资产', '保障功能', '高收益弹性',
]

// 生命周期（客户与产品共用同一套词汇，与后端种子数据一致）
export const LIFE_STAGE_TAGS = ['财富积累期', '财富稳定期', '财富传承期']
export const CUSTOMER_LIFECYCLE_STAGES = LIFE_STAGE_TAGS

// 产品细分类
export const CATEGORIES = ['存款类', '固收理财', '固收+', '混合基金', '权益基金', '保险类', '信托/私募', '结构化产品']
// 产品期限
export const MATURITY_OPTIONS = ['活期', '3个月', '6个月', '1年', '2年', '3年', '5年']
// 产品风险等级
export const RISK_LEVELS = ['R1', 'R2', 'R3', 'R4', 'R5']
// 客户风险等级
export const CUSTOMER_RISK_LEVELS = ['C1', 'C2', 'C3', 'C4', 'C5']
// 发行机构类型
export const ISSUER_TYPES = ['银行', '理财子', '公募基金', '保险', '信托', '券商']
// 风险等级中文释义（客户 R 与产品 C 同义）
export const RISK_LABEL = {
  R1: '保守', R2: '稳健', R3: '平衡', R4: '成长', R5: '进取',
  C1: '保守', C2: '稳健', C3: '平衡', C4: '成长', C5: '进取',
}
