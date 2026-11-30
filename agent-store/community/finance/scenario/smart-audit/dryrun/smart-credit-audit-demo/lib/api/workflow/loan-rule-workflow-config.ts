/**
 * Loan Rule Generation Workflow Configuration
 * 贷款规则生成工作流配置
 */

import type { SSEEvent } from './workflow-types'

const delay = (ms: number) => new Promise(resolve => setTimeout(resolve, ms))

// ============================================================================
// Configuration Constants
// ============================================================================

/**
 * Configuration for the loan rule generation workflow
 * 脱敏：真实工作流/会话 ID 通过环境变量注入，默认占位符（见 .env.local，已 gitignore）
 */
export const LOAN_RULE_WORKFLOW_CONFIG = {
  workflowId: process.env.LOAN_RULE_WORKFLOW_ID ?? '__YOUR_WORKFLOW_ID__',
  conversationId: process.env.LOAN_RULE_CONVERSATION_ID ?? '__YOUR_CONVERSATION_ID__',
} as const

// 凭证文档 OBS 桶基址（脱敏：默认占位，真实环境用 OBS_BUCKET_BASE 环境变量注入）
const OBS_BASE = process.env.OBS_BUCKET_BASE ?? 'https://__YOUR_OBS_BUCKET_HOST__'

/**
 * Mock loan management policy content
 */
export const MOCK_LOAN_MANAGEMENT_HTML = `${OBS_BASE}/贷款管理文档/汇总_贷款管理文档_All.txt`

/**
 * Mock thinking content for loan rule generation
 * 模拟流式思考内容，保留换行符用于格式化展示
 */
const MOCK_LOAN_RULE_THINKING_CONTENT = [
  '首先',
  '，',
  '用户',
  '要求',
  '我',
  '作为',
  '信贷',
  '审核',
  '人员',
  '，',
  '基于',
  '提供的',
  '贷款',
  '管理',
  '相关',
  '文档',
  '内容',
  '和',
  '贷款',
  '审核',
  '凭证',
  '，',
  '总结',
  '梳理',
  '信贷',
  '审核',
  '规则',
  '。',
  '\n',
  '但',
  '用户',
  '没有',
  '提供',
  '具体的',
  '文档',
  '内容',
  '，',
  '只',
  '列',
  '出了',
  '凭证',
  '列表',
  '和',
  '要求',
  '。',
  '\n',
  '1.',
  ' ',
  '首先',
  '，',
  '我',
  '需要',
  '明确',
  '审核',
  '的',
  '范围',
  '和',
  '依据',
  '。',
  '\n',
  '2.',
  ' ',
  '根据',
  '凭证',
  '列表',
  '，',
  '包括',
  '：',
  '\n',
  '   - ',
  '身份证',
  '（',
  '人像',
  '面',
  '）',
  '\n',
  '   - ',
  '户口本',
  '（',
  '本人页',
  '、',
  '户主页',
  '）',
  '\n',
  '   - ',
  '结婚证',
  '（',
  '电子版',
  '）',
  '\n',
  '   - ',
  '收入',
  '证明',
  '\n',
  '   - ',
  '个人所得税',
  '完税',
  '证明',
  '\n',
  '   - ',
  '社保',
  '参保',
  '证明',
  '\n',
  '   - ',
  '流水',
  '明细',
  '\n',
  '   - ',
  '资金',
  '流水',
  '分析',
  '表',
  '\n',
  '   - ',
  '不动产权',
  '证书',
  '\n',
  '   - ',
  '不动产',
  '信息',
  '查询',
  '结果',
  '\n',
  '   - ',
  '贷款',
  '结清',
  '证明',
  '\n',
  '   - ',
  '企业法人',
  '营业执照',
  '\n',
  '   - ',
  '食品经营',
  '许可证',
  '\n',
  '3.',
  ' ',
  '基于',
  '《',
  '个人',
  '贷款',
  '管理',
  '办法',
  '》',
  '的',
  '规定',
  '，',
  '梳理',
  '关键',
  '审核',
  '要点',
  '：',
  '\n',
  '   （',
  '1',
  '）',
  '借款人',
  '主体',
  '资格',
  '核实',
  '：',
  '年龄',
  '、',
  '民事',
  '行为',
  '能力',
  '、',
  '身份',
  '信息',
  '一致性',
  '\n',
  '   （',
  '2',
  '）',
  '收入',
  '水平',
  '交叉',
  '验证',
  '：',
  '多',
  '源',
  '收入',
  '数据',
  '比对',
  '、',
  '稳定性',
  '分析',
  '\n',
  '   （',
  '3',
  '）',
  '资产',
  '与',
  '负债',
  '状况',
  '核实',
  '：',
  '资产',
  '权属',
  '、',
  '抵押',
  '查封',
  '情况',
  '、',
  '历史',
  '负债',
  '结清',
  '确认',
  '\n',
  '   （',
  '4',
  '）',
  '企业经营',
  '资质',
  '核实',
  '（',
  '如',
  '适用',
  '）',
  '：',
  '成立',
  '年限',
  '、',
  '许可证',
  '有效性',
  '\n',
  '   （',
  '5',
  '）',
  '个人',
  '偿债',
  '能力',
  '计算',
  '：',
  '债务',
  '收入',
  '比',
  '（',
  'DTI',
  '）',
  '评估',
  '\n',
  '4.',
  ' ',
  '现在',
  '开始',
  '生成',
  '结构化',
  '的',
  '审核',
  '规则',
  '...',
]

/**
 * Mock structured result for loan rule generation
 * 模拟结构化结果，包含审核要点、审核规则、所需凭证、引用法规
 */
const MOCK_LOAN_RULE_STRUCTURED_RESULT = {
  "审核规则与要点": [
    {
      "审核要点": "借款人主体资格核实",
      "审核规则": [
        "核对身份证（人像面）姓名、身份证号码与户口本（本人页）信息是否一致。",
        "核对户口本（户主页）婚姻状况与结婚证（电子版）是否匹配。",
        "确认借款人年龄在18周岁至65周岁之间（基于身份证出生日期）。",
        "确认借款人具有完全民事行为能力（依据身份证年龄信息）。"
      ],
      "所需凭证": [
        "身份证（人像面）",
        "户口本（本人页）",
        "户口本（户主页）",
        "结婚证（电子版）"
      ],
      "引用法规": "《个人贷款管理办法》第十二条第（一）项，借款人为具有完全民事行为能力的中华人民共和国公民。"
    },
    {
      "审核要点": "收入水平交叉验证",
      "审核规则": [
        "交叉比对收入证明、个人所得税完税证明、社会保险参保证明及流水明细的月收入数据。",
        "以个人所得税完税证明或社会保险参保证明的月收入作为基准，验证流水明细的月均收入稳定性。",
        "确认月均稳定收入不低于申请贷款月还款额的2倍。"
      ],
      "所需凭证": [
        "收入证明",
        "个人所得税完税证明",
        "社会保险参保证明",
        "流水明细",
        "资金流水分析表"
      ],
      "引用法规": "《个人贷款管理办法》第十五条第（二）项，借款人收入情况；第十六条，贷款调查应以现场实地调查与非现场间接调查相结合的形式开展，采取现场核实、电话查问、信息咨询以及其他数字化电子调查等途径和方法。"
    },
    {
      "审核要点": "资产与负债状况核实",
      "审核规则": [
        "核对不动产权证书与不动产信息查询结果，确认房产无抵押、查封等权利限制。",
        "通过贷款结清证明，确认历史贷款已结清，无未还负债。"
      ],
      "所需凭证": [
        "不动产权证书",
        "不动产信息查询结果",
        "贷款结清证明"
      ],
      "引用法规": "《个人贷款管理办法》第十五条第（五）项，抵（质）押物权属、价值及变现能力。"
    },
    {
      "审核要点": "企业经营资质核实",
      "审核规则": [
        "核对企业法人营业执照的注册日期、有效期及经营状态，确认企业成立满1年以上。",
        "核对食品经营许可证的有效期、经营范围与企业法人营业执照一致。",
        "确认企业经营状态正常，无吊销、注销记录。"
      ],
      "所需凭证": [
        "企业法人营业执照",
        "食品经营许可证"
      ],
      "引用法规": "《贷款通则》第二十条，借款人应具备合法经营资格。"
    },
    {
      "审核要点": "个人偿债能力计算",
      "审核规则": [
        "以个人所得税完税证明或经分析验证的流水明细计算月均稳定收入。",
        "根据贷款申请表中的贷款金额和期限，计算月均还款额。",
        "计算月均还款额与月均稳定收入的比率，确保不超过50%。"
      ],
      "所需凭证": [
        "个人所得税完税证明",
        "流水明细",
        "贷款申请表"
      ],
      "引用法规": "《个人贷款管理办法》第十条，贷款人应建立借款人合理的收入偿债比例控制机制，结合借款人收入、负债、支出、贷款用途、担保情况等因素，合理确定贷款金额和期限，控制借款人每期还款额不超过其还款能力。"
    }
  ]
}

/**
 * Mock SSE Stream Generator for Loan Rule Generation
 *
 * Simulates a real Server-Sent Events stream for loan rule generation workflow.
 */
export async function* mockLoanRuleSSEStream(): AsyncGenerator<SSEEvent, void, unknown> {
  // Event 1: workflow_started
  yield {
    event: 'workflow_started',
    data: {
      start_time: Date.now(),
    },
    createdTime: Date.now(),
  }

  await delay(100)

  // Event 2: initial message
  yield {
    event: 'message',
    data: {
      text: '',
      index: 0,
      node_id: 'node_end',
      node_type: 'End',
      node_name: '结束',
      workflow_id: LOAN_RULE_WORKFLOW_CONFIG.workflowId,
      workflow_name: 'loan_audit_rule_generation',
      createdTime: Date.now(),
    },
    createdTime: Date.now(),
  }

  // Event 3-N: thinking content (streamed word by word for realism)
  for (let i = 0; i < MOCK_LOAN_RULE_THINKING_CONTENT.length; i++) {
    await delay(30)
    yield {
      event: 'message',
      data: {
        text: '',
        reasoning_content: MOCK_LOAN_RULE_THINKING_CONTENT[i],
        index: i,
        node_id: 'node_end',
        node_type: 'End',
        node_name: '结束',
        workflow_id: LOAN_RULE_WORKFLOW_CONFIG.workflowId,
        workflow_name: 'loan_audit_rule_generation',
        createdTime: Date.now(),
      },
      createdTime: Date.now(),
    }
  }

  // Final event: workflow_finished with structured result
  await delay(100)
  yield {
    event: 'workflow_finished',
    data: {
      status: { code: 1, desc: 'succeeded' },
      outputs: {
        responseContent: JSON.stringify(MOCK_LOAN_RULE_STRUCTURED_RESULT),
      },
      start_time: Date.now() - 10000,
      end_time: Date.now(),
      execution_id: 'mock-loan-rule-execution-' + Math.random().toString(36).substring(7),
    },
    createdTime: Date.now(),
  }
}
