/**
 * 测试选择器和预期数据
 * 基于组件代码提取的关键选择器
 */

export const SELECTORS = {
  // ========== 页面元素 ==========
  pageTitle: '智能信贷审核系统',
  breadcrumbHome: '首页',
  breadcrumbCurrent: '规则配置管理',
  userInfo: '👤 业务专家 员工甲',

  // ========== 上传区域（idle 状态）==========
  uploadSectionTitle: '📄 政策文件上传',
  uploadArea: '点击或拖拽政策文件到此处',
  uploadPrompt: '支持格式：PDF、Word、TXT',
  uploadIcon: '📁',

  // ========== 文件选择弹窗 ==========
  dialogTitle: '选择政策文件',
  dialogAvailableFiles: '📁 可用政策文件',
  policyFileName: '关于实施中小微企业贷款贴息政策的通知.txt',
  policyCategory: '中小企业信贷',
  policySource: '财政部 财金〔2026〕4号',
  dialogTip: '💡',
  dialogTipText: '提示：选择政策文件后，AI将自动解析并生成审批规则',
  confirmButton: '确认上传',
  cancelButton: '取消',

  // ========== 解析中状态 ==========
  parsingFileName: '关于实施中小微企业贷款贴息政策的通知.txt',
  parsingStatus: '🤖 AI正在解析...',
  parseStep1Label: '步骤1：解析政策文件',
  parseStep2Label: '步骤2：提取政策要点',
  parseStep3Label: '步骤3：生成审批规则',
  stepPending: '⏳',
  stepCompleted: '✅',

  // ========== 解析完成状态 ==========
  parseCompleteIcon: '✅',
  parseCompleteText: /解析完成：提取了 \d+ 个审核要点，生成 \d+ 条审批规则/,
  reuploadButton: '[重新上传]',

  // ========== AI 解析结果区域 ==========
  aiResultTitle: '🤖 AI解析结果',
  aiResultSource: /来源：财政部 财金〔2026〕4号/,
  aiResultSummary: /从政策文件中提取了 \d+ 个审核要点，共 \d+ 条审批规则/,

  // ========== 审核要点 ==========
  auditPoint1Title: '审核要点1：行业领域归属核实',
  auditPoint2Title: '审核要点2：主体性质与额度合规性',
  auditPointEnableLabel: '启用',
  auditPointRulesLabel: /审批规则（\d+条）/,
  auditPointLegalReferenceTitle: '引用法规：',

  // ========== 规则内容样例 ==========
  rule1Content: '核实企业经营范围及项目投向是否属于政策支持的10大领域（包括但不限于制造业、科技创新、乡村振兴、绿色发展等）',
  rule2Content: '对于不确定的行业归属，调取企业工商登记信息、项目可研报告，必要时请示行业主管部门',
  rule3Content: '对于投向为"制造业""科技创新""绿色发展"三个重点领域的申请，贴息比例提升20%（即60bp提升至72bp）',
  legalReference: '投向领域',

  // ========== 启用按钮 ==========
  enableButton: /✓ 确认并启用选中规则 \(\d+\/\d+\)/,
  cancelActionButton: '取消',

  // ========== 成功弹窗 ==========
  successTitle: '✅ 规则启用成功',
  successOperator: '业务专家 - 员工甲',
  successAuditPoints: /审核要点：\d+ 个/,
  successRules: /审批规则：\d+ 条/,
  successApplicableScope: '适用范围：企业贷款 - 中小微企业贴息贷款',
  successCloseButton: '关闭',
  successIcon: '✅'
}

export const EXPECTED_DATA = {
  // 政策文件
  policyId: 'policy-sme-subsidy-2026',
  policyFileName: '关于实施中小微企业贷款贴息政策的通知.txt',
  policySource: '财政部 财金〔2026〕4号',
  policyCategory: '中小企业信贷',

  // 解析结果
  auditPointsCount: 2,
  totalRulesCount: 3,

  // 审核要点详情
  auditPoint1: {
    name: '行业领域归属核实',
    rulesCount: 3
  },
  auditPoint2: {
    name: '主体性质与额度合规性',
    rulesCount: 2
  },

  // 启用计数
  enabledRuleCountFull: '(3/3)',
  enabledRuleCountPartial: '(2/3)',
  enabledRuleCountNone: '(0/3)',

  // 操作人
  operator: '业务专家 - 员工甲',

  // 适用范围
  applicableScope: '企业贷款 - 中小微企业贴息贷款'
}

/**
 * 测试数据生成辅助函数
 */
export const TEST_HELPERS = {
  /**
   * 生成启用按钮文本正则
   */
  getEnableButtonPattern: (enabled: number, total: number) =>
    new RegExp(`✓ 确认并启用选中规则 \\(${enabled}/${total}\\)`),

  /**
   * 生成解析完成文本正则
   */
  getParseCompletePattern: (auditPoints: number, rules: number) =>
    new RegExp(`解析完成：提取了 ${auditPoints} 个审核要点，生成 ${rules} 条审批规则`),

  /**
   * 生成审批规则标签正则
   */
  getRulesLabelPattern: (count: number) =>
    new RegExp(`审批规则（${count}条）`),

  /**
   * 生成成功弹窗审核要点正则
   */
  getSuccessAuditPointsPattern: (count: number) =>
    new RegExp(`审核要点：${count} 个`),

  /**
   * 生成成功弹窗规则数量正则
   */
  getSuccessRulesPattern: (count: number) =>
    new RegExp(`审批规则：${count} 条`)
}

/**
 * 测试场景配置
 */
export const TEST_SCENARIOS = {
  /**
   * 场景1：完整流程 - 启用所有规则
   */
  fullEnable: {
    name: '启用所有规则',
    auditPoint1Enabled: true,
    auditPoint2Enabled: true,
    expectedEnabledCount: 3
  },

  /**
   * 场景2：部分启用 - 只启用审核要点1
   */
  partialEnable: {
    name: '部分启用规则',
    auditPoint1Enabled: true,
    auditPoint2Enabled: false,
    expectedEnabledCount: 3
  },

  /**
   * 场景3：取消所有选择
   */
  disableAll: {
    name: '取消所有规则',
    auditPoint1Enabled: false,
    auditPoint2Enabled: false,
    expectedEnabledCount: 0
  }
}
