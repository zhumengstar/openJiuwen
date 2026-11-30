/**
 * Mock Workflow Data Module
 *
 * This module contains hardcoded demonstration data and mock SSE stream responses
 * for the credit review system's workflow API integration with Example Cloud ModelArts.
 *
 * @module mock-workflow-data
 */

import type { SSEEvent, SSEEventType, WorkflowStartedData, MessageData, WorkflowFinishedData } from './workflow-types'

// ============================================================================
// Configuration Constants
// ============================================================================

/**
 * IAM Token Configuration
 * Credentials for Example Cloud Identity and Access Management
 *
 * 凭据从环境变量注入（见 .env.local，已 gitignore 不会提交）：
 *   HW_IAM_DOMAIN / HW_IAM_USERNAME / HW_IAM_PASSWORD / HW_IAM_PROJECT_NAME
 * 禁止在此硬编码真实口令。
 */
export const IAM_CONFIG = {
  iamUrl: 'https://iam.example-cloud.com/v3/auth/tokens',
  domain: process.env.HW_IAM_DOMAIN ?? '',
  username: process.env.HW_IAM_USERNAME ?? '',
  password: process.env.HW_IAM_PASSWORD ?? '',
  projectName: process.env.HW_IAM_PROJECT_NAME ?? 'cn-north-4',
} as const

/**
 * Workflow API Configuration
 * Endpoint details for ModelArts workflow service
 * 脱敏：真实 ModelArts 端点/项目ID/工作流ID 通过环境变量注入，默认值为占位符，
 *   避免把内部环境地址硬编码进开源仓。见 .env.local（已 gitignore）。
 *   - MODELARTS_BASE_URL：ModelArts Workflow 服务基址
 *   - MODELARTS_PROJECT_ID：项目 ID
 *   - MODELARTS_WORKFLOW_ID / MODELARTS_CONVERSATION_ID：工作流与会话 ID
 */
export const WORKFLOW_CONFIG = {
  baseUrl: process.env.MODELARTS_BASE_URL ?? 'https://__YOUR_MODELARTS_HOST__/v1',
  projectId: process.env.MODELARTS_PROJECT_ID ?? '__YOUR_PROJECT_ID__',
  workflowId: process.env.MODELARTS_WORKFLOW_ID ?? '__YOUR_WORKFLOW_ID__',
  conversationId: process.env.MODELARTS_CONVERSATION_ID ?? '__YOUR_CONVERSATION_ID__',
} as const

// ============================================================================
// Mock Credential HTML Data
// ============================================================================

/**
 * Mock credential HTML documents extracted from API responses
 * These represent parsed document content from OCR processing
 */
export const MOCK_CREDENTIALS_HTML = {
  /**
   * Household Register (户口本) - Applicant's permanent residence registration
   */
  household_register_applicant: `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>常住人口登记卡</title>
</head>
<body>
    <div class="page" id="page1">
        <h2>常住人口登记卡</h2>
        <table border="1" cellpadding="0" cellspacing="0" style="width: 100%; border-collapse: collapse; font-size: 14px; text-align: left;">
            <tr>
                <td style="width: 15%;">姓名</td>
                <td style="width: 35%;">客户甲</td>
                <td style="width: 15%;">户主或与户主关系</td>
                <td style="width: 35%;">户主</td>
            </tr>
            <tr>
                <td>曾用名</td>
                <td></td>
                <td>性别</td>
                <td>女</td>
            </tr>
            <tr>
                <td>出生地</td>
                <td>示例省示例市</td>
                <td>民族</td>
                <td>汉族</td>
            </tr>
            <tr>
                <td>籍贯</td>
                <td>示例省</td>
                <td>出生日期</td>
                <td>1999年12月22日</td>
            </tr>
            <tr>
                <td>公民身份<br>证件编号</td>
                <td>000000********0000</td>
                <td>身高</td>
                <td rowspan="2">泽屿市公安局<br>户口专用</td>
                <td>血型</td>
                <td></td>
            </tr>
            <tr>
                <td>文化程度</td>
                <td>大专</td>
                <td>婚姻状况</td>
                <td>已婚</td>
                <td>兵役状况</td>
                <td></td>
            </tr>
        </table>
    </div>
</body>
</html>`,

  /**
   * Marriage Certificate (结婚证) - Proof of marriage registration
   */
  marriage_certificate: `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>结婚证信息解析</title>
</head>
<body>
    <div class="page" id="page-1">
        <h2>持证人：客户甲</h2>
        <p>登记日期：2020年11月28日</p>
        <p>结婚证字号：J******-2020-*****</p>
        <p>男方姓名：客户乙，身份证号：000000********0000</p>
        <p>女方姓名：客户甲，身份证号：000000********0000</p>
        <p>登记机关：泽屿市民政局桥区</p>
    </div>
</body>
</html>`,

  /**
   * Loan Application Form (贷款申请表) - Bank loan application details
   */
  loan_application_form: `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>示例银行A个人按揭贷款申请表</title>
</head>
<body>
<h3>示例银行A个人按揭贷款申请表（2025年版）</h3>
<table border="1">
    <tr>
        <td>申请日期：2025年3月21日</td>
        <td>经营机构：泽屿市分行客户服务部</td>
    </tr>
    <tr>
        <th>申请人信息</th>
    </tr>
    <tr>
        <td>姓名</td>
        <td>客户甲</td>
        <td>证件类型</td>
        <td>居民身份证</td>
        <td>证件号码</td>
        <td>000000********0000</td>
    </tr>
    <tr>
        <td>婚姻状况</td>
        <td>已婚</td>
        <td>联系电话</td>
        <td>138****0000</td>
    </tr>
    <tr>
        <td>配偶姓名</td>
        <td>客户乙</td>
        <td>配偶证件号码</td>
        <td>000000********0000</td>
    </tr>
</table>
</body>
</html>`,

  /**
   * ID Card Photo (身份证) - Identity card information
   */
  ID_card_photo: `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>文档解析</title>
</head>
<body>
    <div class="page" data-page="1">
        <div class="document-layout">
            <div class="info-row">
                <span class="label">姓 名</span>
                <span class="value">客户甲</span>
            </div>
            <div class="info-row">
                <span class="label">性 别</span>
                <span class="value">女</span>
                <span class="label">民 族</span>
                <span class="value">汉</span>
            </div>
            <div class="info-row">
                <span class="label">出 生</span>
                <span class="value">1999 年 12 月 22 日</span>
            </div>
            <div class="info-row">
                <span class="label">住 址</span>
                <span class="value">示例省示例市示例区示例路1号</span>
            </div>
            <div class="info-row">
                <span class="label">公民身份号码</span>
                <span class="value">000000********0000</span>
            </div>
        </div>
    </div>
</body>
</html>`,
} as const

// ============================================================================
// Mock SSE Thinking Process Data
// ============================================================================

/**
 * Mock thinking process messages that simulate AI reasoning during audit
 * These are streamed as "message" events with reasoning_content
 */
export const MOCK_THINKING_STEPS = [
  '好的，我现在需要处理这个信贷审核的任务。',
  '首先，我需要检查申请人提供的所有材料。',
  '申请人姓名是客户甲，身份证号码是000000********0000。',
  '现在我需要核对各个文件中的信息是否一致。',
  '让我先查看身份证信息...',
  '身份证显示：姓名客户甲，出生日期1999年12月22日，身份证号000000********0000。',
  '接下来查看户口本信息...',
  '户口本显示：姓名客户甲，公民身份证件编号000000********0000，出生日期1999年12月22日。',
  '现在查看结婚证信息...',
  '结婚证显示：女方姓名客户甲，女方身份证号000000********0000。',
  '最后查看贷款申请表...',
  '申请表显示：申请人姓名客户甲，证件号码000000********0000。',
  '所有文件中的姓名和身份证号都完全一致。',
  '接下来我需要验证申请人的民事行为能力...',
  '申请人出生于1999年12月22日，申请日期是2025年3月21日。',
  '计算年龄：到申请日期时，申请人已满25周岁，属于完全民事行为能力人。',
  '根据《办法》第十二条第（一）项规定，申请人符合借款人主体资格要求。',
  '所有审核规则均已通过，审核结论为通过。',
] as const

// ============================================================================
// Mock XML Audit Result
// ============================================================================

/**
 * Mock final audit result in XML format
 * This is the structured output returned after workflow completion
 */
export const MOCK_AUDIT_RESULT_XML = `<audit_point>借款人主体资格核实
    <audit_rule>审核规则1：核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：申请人客户甲的姓名与公民身份号码在所有提供的凭证文件中完全一致。</reason>
        <reference>引用凭证内容：
            1. 身份证（人像面）：姓名"客户甲"，公民身份号码"000000********0000"。
            2. 户口本（本人页）：姓名"客户甲"，公民身份证件编号"000000********0000"。
            3. 结婚证（电子版）：女方姓名"客户甲"，女方身份证件号"000000********0000"。
            4. 贷款申请表：申请人姓名"客户甲"，证件号码"000000********0000"。
        </reference>
        <rule>引用法规：《办法》第十二条第（一）项</rule>
    </audit_rule>
    <audit_rule>审核规则2：确认申请人为完全民事行为能力人（通常依据年龄判断）。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：申请人出生于1999年12月22日，至申请日期2025年3月21日已年满18周岁，为完全民事行为能力人。</reason>
        <reference>引用凭证内容：
            1. 身份证（人像面）：出生"1999年12月22日"。
            2. 户口本（本人页）：出生日期"1999年12月22日"。
            3. 贷款申请表：申请日期"2025年3月21日"。
        </reference>
        <rule>引用法规：《办法》第十二条第（一）项</rule>
    </audit_rule>
</audit_point>` as const

// ============================================================================
// Mock SSE Stream Generator
// ============================================================================

/**
 * Delay utility for simulating network latency
 */
const delay = (ms: number) => new Promise(resolve => setTimeout(resolve, ms))

/**
 * Mock SSE Stream Generator
 *
 * Simulates a real Server-Sent Events stream from Example Cloud ModelArts workflow API.
 * This generator yields events in the same sequence and format as the actual API.
 *
 * @async
 * @generator
 * @yields {SSEEvent} SSE events containing workflow status, reasoning content, and final results
 *
 * @example
 * ```typescript
 * for await (const event of mockSSEStream()) {
 *   console.log(event.event, event.data)
 * }
 * ```
 */
export async function* mockSSEStream(): AsyncGenerator<SSEEvent, void, unknown> {
  // Event 1: workflow_started
  yield {
    event: 'workflow_started',
    data: {
      start_time: Date.now(),
    },
    createdTime: Date.now(),
  }

  // Simulate a small delay before starting messages
  await delay(100)

  // Events 2-N: message events (thinking process)
  // Stream reasoning content step by step
  for (let i = 0; i < MOCK_THINKING_STEPS.length; i++) {
    await delay(150) // Simulate network delay for each message
    yield {
      event: 'message',
      data: {
        text: '',
        reasoning_content: MOCK_THINKING_STEPS[i],
        index: i,
        node_id: 'node_end',
        node_type: 'End',
        node_name: '结束',
        workflow_id: '00000000-0000-4000-8000-00000000001',
        workflow_name: 'borrower_qualification_audit',
        createdTime: Date.now(),
      },
      createdTime: Date.now(),
    }
  }

  // Simulate delay before final result
  await delay(200)

  // Event: workflow_finished with final result
  yield {
    event: 'workflow_finished',
    data: {
      status: {
        code: 1,
        desc: 'succeeded',
      },
      outputs: {
        responseContent: MOCK_AUDIT_RESULT_XML,
      },
      start_time: Date.now() - 5000, // Simulate 5 seconds execution time
      end_time: Date.now(),
      execution_id: 'mock-execution-id-' + Math.random().toString(36).substring(7),
    },
    createdTime: Date.now(),
  }
}

// ============================================================================
// Workflow Configuration (Extension Interface)
// ============================================================================

/**
 * Audit Point Configuration
 * Defines available audit workflows and their status
 */
export interface AuditPointConfig {
  /** Unique identifier for the audit point */
  id: string
  /** Human-readable name of the audit point */
  name: string
  /** ModelArts workflow ID for this audit point */
  workflowId: string
  /** Whether this audit point is enabled for demo */
  enabled: boolean
}

/**
 * Audit Points Configuration
 * Predefined audit workflows for the credit review system
 * Currently only borrower_qualification is enabled for pilot testing
 */
export const AUDIT_POINTS_CONFIG: AuditPointConfig[] = [
  {
    id: 'borrower_qualification',
    name: '借款人主体资格核实',
    workflowId: '00000000-0000-4000-8000-00000000001',
    enabled: true, // Pilot enabled
  },
  {
    id: 'income_verification',
    name: '收入水平交叉验证',
    workflowId: '00000000-0000-4000-8000-00000000002',
    enabled: true, // Now enabled
  },
  {
    id: 'assets_verification',
    name: '资产与负债状况核实',
    workflowId: '00000000-0000-4000-8000-00000000003',
    enabled: true, // Now enabled
  },
  {
    id: 'debt_capacity_calculation',
    name: '个人偿债能力计算',
    workflowId: '00000000-0000-4000-8000-00000000004',
    enabled: true, // Now enabled
  },
  {
    id: 'credit_history_check',
    name: '信用记录核查',
    workflowId: 'TODO',
    enabled: false, // To be enabled later
  },
  {
    id: 'collateral_evaluation',
    name: '抵押物价值评估',
    workflowId: 'TODO',
    enabled: false, // To be enabled later
  },
] as const

// ============================================================================
// Utility Functions
// ============================================================================

/**
 * Get mock credential HTML by type
 *
 * @param type - The credential type identifier
 * @returns HTML string for the requested credential, or empty string if not found
 *
 * @example
 * ```typescript
 * const householdRegister = getMockCredentialHTML('household_register_applicant')
 * ```
 */
export function getMockCredentialHTML(
  type: keyof typeof MOCK_CREDENTIALS_HTML
): string {
  return MOCK_CREDENTIALS_HTML[type] || ''
}

/**
 * Get enabled audit points configuration
 *
 * @returns Array of audit point configs that are enabled
 *
 * @example
 * ```typescript
 * const enabledPoints = getEnabledAuditPoints()
 * // Returns: [{ id: 'borrower_qualification', ... }]
 * ```
 */
export function getEnabledAuditPoints(): AuditPointConfig[] {
  return AUDIT_POINTS_CONFIG.filter(point => point.enabled)
}

/**
 * Create mock workflow inputs for testing
 *
 * @param credentials - Partial credential data to override defaults
 * @returns Complete workflow input object
 *
 * @example
 * ```typescript
 * const inputs = createMockWorkflowInputs({
 *   household_register_applicant: '<custom>...</custom>'
 * })
 * ```
 */
export function createMockWorkflowInputs(
  credentials?: Partial<typeof MOCK_CREDENTIALS_HTML>
): {
  household_register_applicant: string
  marriage_certificate: string
  loan_application_form: string
  ID_card_photo: string
} {
  return {
    household_register_applicant:
      credentials?.household_register_applicant ||
      MOCK_CREDENTIALS_HTML.household_register_applicant,
    marriage_certificate:
      credentials?.marriage_certificate || MOCK_CREDENTIALS_HTML.marriage_certificate,
    loan_application_form:
      credentials?.loan_application_form ||
      MOCK_CREDENTIALS_HTML.loan_application_form,
    ID_card_photo:
      credentials?.ID_card_photo || MOCK_CREDENTIALS_HTML.ID_card_photo,
  }
}

// ============================================================================
// Income Verification Mock Data
// ============================================================================

/**
 * Income Verification Workflow Configuration
 * Configuration for the income level cross-verification workflow
 */
export const INCOME_WORKFLOW_CONFIG = {
  workflowId: '00000000-0000-4000-8000-00000000002',
  conversationId: '00000000-0000-4000-8000-00000000005',
} as const

/**
 * Mock bank statement HTML document
 * Represents parsed bank statement content from OCR processing
 */
export const MOCK_BANK_STATEMENT_HTML = `<div class="page" id="page-1">
  <div class="header">
    <div class="title" data-bbox="[526, 197, 844, 234]" id="2">示例银行A 交易流水证明</div>
    <div class="subtitle" data-bbox="[940, 175, 1145, 202]" id="1">编号: 00000000****0000000</div>
    <div class="statement" data-bbox="[208, 260, 905, 293]" id="3">兹证明: 客户甲 (证件号码:000000********0000) 在其示例银行A00000000****0000000中明细信息如下:</div>
    <div class="currency" data-bbox="[569, 309, 792, 343]" id="4">币种: 稳定币 / 单位: 元</div>
  </div>

  <div class="table-container">
    <table border="1" cellspacing="0" cellpadding="0" style="width: 100%;">
      <tr>
        <th colspan="8" data-bbox="[206, 344, 632, 372]" id="5">交易时间段: 2023-09-03 00:00:00 至 2023-12-31 23:59:59</th>
      </tr>
      <tr>
        <th data-bbox="[201, 391, 250, 418]" id="7">收/支</th>
        <th data-bbox="[274, 393, 341, 418]" id="8">交易对方</th>
        <th data-bbox="[408, 397, 474, 418]" id="9">商品说明</th>
        <th data-bbox="[521, 398, 608, 419]" id="10">收/付款方式</th>
        <th data-bbox="[625, 398, 663, 421]" id="11">金额</th>
        <th data-bbox="[729, 398, 811, 422]" id="12">交易订单号</th>
        <th data-bbox="[904, 398, 986, 423]" id="13">商家订单号</th>
        <th data-bbox="[1049, 400, 1116, 422]" id="14">交易时间</th>
      </tr>
      <tr>
        <td data-bbox="[199, 424, 233, 447]" id="15">支出</td>
        <td data-bbox="[247, 426, 337, 447]" id="16">示例金融科技</td>
        <td data-bbox="[361, 426, 397, 449]" id="17">示例支付B</td>
        <td data-bbox="[515, 428, 563, 450]" id="18">示例信用贷</td>
        <td data-bbox="[608, 430, 662, 452]" id="19">463.34</td>
        <td data-bbox="[[674, 423, 858, 443], [674, 438, 761, 456]]" id="[20, 23]">9092873881586907955198<br>4340225092</td>
        <td data-bbox="[[860, 423, 1023, 444], [860, 440, 884, 457]]" id="[21, 24]">31880171153076533974<br>64</td>
        <td data-bbox="[[1025, 425, 1104, 443], [1026, 439, 1090, 457]]" id="[22, 25]">2023-10-05<br>05:45:35</td>
      </tr>
      <tr>
        <td data-bbox="[198, 465, 231, 485]" id="26">支出</td>
        <td data-bbox="[246, 464, 308, 485]" id="27">分期还款</td>
        <td data-bbox="[361, 465, 422, 487]" id="28">示例支付</td>
        <td data-bbox="[513, 466, 561, 488]" id="29">示例信用贷</td>
        <td data-bbox="[606, 468, 659, 489]" id="30">881.26</td>
        <td data-bbox="[[672, 460, 855, 481], [672, 475, 760, 495]]" id="[31, 34]">3683721075875138661430<br>3369867302</td>
        <td data-bbox="[[858, 462, 1024, 482], [860, 477, 951, 494]]" id="[32, 35]">02103798435148661082<br>39013758056</td>
        <td data-bbox="[[1025, 463, 1103, 481], [1024, 474, 1088, 497]]" id="[33, 36]">2023-10-05<br>22:01:27</td>
      </tr>
      <tr>
        <td data-bbox="[195, 504, 228, 524]" id="37">支出</td>
        <td data-bbox="[244, 505, 343, 524]" id="38">示例支付平台A</td>
        <td data-bbox="[359, 505, 405, 524]" id="39">示例支付</td>
        <td data-bbox="[511, 505, 546, 525]" id="40">示例贷款</td>
        <td data-bbox="[605, 506, 659, 528]" id="41">7000.0</td>
        <td data-bbox="[[672, 501, 854, 518], [671, 514, 727, 532]]" id="[42, 45]">81121677222058134266101<br>208334</td>
        <td data-bbox="[[856, 498, 1024, 519], [859, 515, 945, 532]]" id="[43, 46]">26333104285160684720<br>3596952238</td>
        <td data-bbox="[[1021, 499, 1103, 520], [1025, 515, 1086, 533]]" id="[44, 47]">2023-10-06<br>16:36:57</td>
      </tr>
      <tr>
        <td data-bbox="[192, 541, 225, 561]" id="48">收入</td>
        <td data-bbox="[240, 541, 303, 562]" id="49">示例金融</td>
        <td data-bbox="[356, 542, 390, 562]" id="50">转存</td>
        <td data-bbox="[510, 543, 556, 562]" id="51">示例信用贷</td>
        <td data-bbox="[602, 542, 657, 567]" id="52">2200.0</td>
        <td data-bbox="[[670, 538, 1023, 555], [667, 549, 731, 573]]" id="[53, 55]">9194911006281537805585<br>9075711</td>
        <td data-bbox="[[670, 538, 1023, 555], [858, 552, 936, 570]]" id="[53, 56]">57995125343460216608<br>327980832</td>
        <td data-bbox="[[1016, 538, 1102, 556], [1024, 552, 1088, 570]]" id="[54, 57]">2023-10-06<br>22:43:06</td>
      </tr>
      <tr>
        <td data-bbox="[189, 580, 223, 600]" id="58">收入</td>
        <td data-bbox="[238, 581, 285, 600]" id="59">客户甲</td>
        <td data-bbox="[354, 580, 416, 601]" id="60">示例入账</td>
        <td data-bbox="[507, 582, 542, 602]" id="61">示例贷款</td>
        <td data-bbox="[601, 582, 656, 604]" id="62">6900.0</td>
        <td data-bbox="[[667, 574, 850, 595], [666, 589, 692, 609]]" id="[63, 65]">9482461287788513518801<br>88</td>
        <td data-bbox="[[855, 575, 1102, 595], [854, 589, 887, 609]]" id="[64, 66]">00313439624494538280<br>008</td>
        <td data-bbox="[[855, 575, 1102, 595], [1022, 589, 1085, 610]]" id="[64, 67]">2023-10-06<br>07:41:14</td>
      </tr>
      <tr>
        <td data-bbox="[186, 617, 220, 640]" id="68">支出</td>
        <td data-bbox="[[236, 613, 340, 633], [237, 630, 253, 644]]" id="[69, 75]">示例信贷还款服务公司</td>
        <td data-bbox="[351, 617, 413, 639]" id="70">信贷还款</td>
        <td data-bbox="[506, 620, 540, 640]" id="71">示例贷款</td>
        <td data-bbox="[599, 621, 662, 642]" id="76">6857.49</td>
        <td data-bbox="[[667, 615, 850, 632], [664, 627, 690, 648]]" id="[72, 77]">6589641182697728842356<br>50</td>
        <td data-bbox="[[853, 613, 1024, 633], [854, 628, 941, 646]]" id="[73, 78]">98552643232696152088<br>4310429475</td>
        <td data-bbox="[[1014, 611, 1102, 634], [1022, 628, 1085, 646]]" id="[74, 79]">2023-10-06<br>06:21:46</td>
      </tr>
      <tr>
        <td data-bbox="[184, 659, 217, 679]" id="85">支出</td>
        <td data-bbox="[[233, 652, 343, 672], [231, 665, 280, 686]]" id="[80, 86]">扫二维码付款-快捷消费</td>
        <td data-bbox="[349, 659, 411, 680]" id="87">示例支付</td>
        <td data-bbox="[503, 658, 551, 680]" id="81">银行卡</td>
        <td data-bbox="[598, 661, 643, 680]" id="88">204.0</td>
        <td data-bbox="[[665, 654, 851, 671], [663, 666, 720, 687]]" id="[82, 89]">6493316524775998622848<br>354106</td>
        <td data-bbox="[[853, 653, 1023, 670], [853, 667, 928, 685]]" id="[83, 90]">90858320812459437746<br>160271747</td>
        <td data-bbox="[[1017, 649, 1101, 672], [1021, 667, 1086, 685]]" id="[84, 91]">2023-10-07<br>04:39:27</td>
      </tr>
      <tr>
        <td data-bbox="[181, 698, 214, 718]" id="92">支出</td>
        <td data-bbox="[231, 698, 306, 719]" id="93">示例南站</td>
        <td data-bbox="[347, 697, 408, 719]" id="94">示例支付</td>
        <td data-bbox="[501, 697, 550, 719]" id="95">信用卡</td>
        <td data-bbox="[596, 699, 632, 719]" id="96">13.0</td>
        <td data-bbox="[[664, 692, 849, 709], [662, 706, 703, 725]]" id="[97, 100]">4405798750072831530094<br>5546</td>
        <td data-bbox="[[850, 690, 1019, 710], [850, 704, 876, 725]]" id="[98, 101]">39319942717513608250<br>96</td>
        <td data-bbox="[[1020, 691, 1099, 709], [1020, 705, 1086, 723]]" id="[99, 102]">2023-10-07<br>00:03:44</td>
      </tr>
      <tr>
        <td data-bbox="[178, 736, 212, 759]" id="103">支出</td>
        <td data-bbox="[[228, 731, 337, 751], [228, 746, 274, 764]]" id="[104, 110]">扫二维码付款-快捷消费</td>
        <td data-bbox="[343, 734, 405, 759]" id="105">示例支付</td>
        <td data-bbox="[499, 736, 547, 757]" id="106">信用卡</td>
        <td data-bbox="[594, 738, 624, 758]" id="107">5.0</td>
        <td data-bbox="[[661, 729, 1021, 749], [658, 742, 694, 765]]" id="[108, 111]">354166366261811711112527<br>204</td>
        <td data-bbox="[[661, 729, 1021, 749], [850, 744, 883, 763]]" id="[108, 112]">64200154970796492088<br>836</td>
        <td data-bbox="[[1018, 730, 1099, 748], [1020, 744, 1084, 761]]" id="[109, 113]">2023-10-08<br>23:07:06</td>
      </tr>
      <tr>
        <td data-bbox="[174, 776, 208, 799]" id="114">支出</td>
        <td data-bbox="[[226, 770, 335, 790], [223, 782, 273, 807]]" id="[115, 121]">扫二维码付款-快捷消费</td>
        <td data-bbox="[342, 775, 404, 797]" id="116">示例支付</td>
        <td data-bbox="[497, 776, 531, 796]" id="117">余额</td>
        <td data-bbox="[593, 777, 637, 796]" id="122">120.0</td>
        <td data-bbox="[658, 773, 842, 797]" id="118">6134680814923876716091<br>5772985</td>
        <td data-bbox="[[848, 765, 1014, 788], [1018, 782, 1083, 800]]" id="[119, 124]">789012000000025<br>22:39:06</td>
        <td data-bbox="[[1018, 767, 1098, 785], [1018, 782, 1083, 800]]" id="[120, 124]">2023-10-08<br>22:39:06</td>
      </tr>
      <tr>
        <td data-bbox="[173, 817, 205, 837]" id="130">支出</td>
        <td data-bbox="[222, 818, 297, 836]" id="131">示例支付消费</td>
        <td data-bbox="[339, 815, 387, 837]" id="125">示例支付</td>
        <td data-bbox="[495, 814, 542, 837]" id="126">银行卡</td>
        <td data-bbox="[590, 816, 620, 837]" id="132">4.5</td>
        <td data-bbox="[[658, 807, 847, 827], [658, 823, 736, 841]]" id="[127, 133]">2363859061888042902642<br>484841461</td>
        <td data-bbox="[[845, 806, 1013, 826], [849, 822, 912, 840]]" id="[128, 134]">789012000000004<br>4060367</td>
        <td data-bbox="[[1018, 806, 1097, 824], [1018, 821, 1081, 839]]" id="[129, 135]">2023-10-08<br>16:23:44</td>
      </tr>
      <tr>
        <td data-bbox="[170, 857, 202, 877]" id="141">支出</td>
        <td data-bbox="[219, 857, 321, 877]" id="142">示例支付账户A</td>
        <td data-bbox="[337, 856, 399, 877]" id="143">示例支付</td>
        <td data-bbox="[492, 854, 529, 877]" id="136">余额</td>
        <td data-bbox="[589, 855, 641, 876]" id="137">1000.0</td>
        <td data-bbox="[656, 854, 840, 874]" id="138">4874211828137066184559</td>
        <td data-bbox="[846, 850, 1015, 873]" id="139">50984591571368539972</td>
        <td data-bbox="[[1018, 846, 1095, 864], [1017, 860, 1081, 878]]" id="[140, 144]">2023-10-10<br>09:28:51</td>
      </tr>
      <tr>
        <td data-bbox="[165, 898, 199, 917]" id="149">收入</td>
        <td data-bbox="[216, 898, 264, 917]" id="150">客户甲</td>
        <td data-bbox="[333, 895, 369, 918]" id="151">代付</td>
        <td data-bbox="[490, 894, 526, 917]" id="145">示例贷款</td>
        <td data-bbox="[587, 895, 648, 917]" id="152">1047.27</td>
        <td data-bbox="[[654, 885, 842, 907], [654, 903, 695, 922]]" id="[146, 153]">6858537522769179156775<br>5976</td>
        <td data-bbox="[[845, 885, 1013, 905], [846, 902, 918, 920]]" id="[147, 154]">28850161712286270818<br>78752772</td>
        <td data-bbox="[[1016, 885, 1093, 903], [1016, 900, 1080, 918]]" id="[148, 155]">2023-10-11<br>01:59:24</td>
      </tr>
      <tr>
        <td data-bbox="[165, 938, 198, 960]" id="160">支出</td>
        <td data-bbox="[[215, 932, 323, 949], [213, 946, 261, 964]]" id="[156, 164]">扫二维码付款-快捷消费</td>
        <td data-bbox="[332, 936, 394, 957]" id="161">示例支付</td>
        <td data-bbox="[489, 934, 537, 957]" id="162">信用卡</td>
        <td data-bbox="[586, 936, 621, 956]" id="163">10.0</td>
        <td data-bbox="[[652, 925, 838, 947], [654, 942, 738, 960]]" id="[157, 165]">9350267889767567921611<br>5345152371</td>
        <td data-bbox="[[844, 925, 1017, 945], [842, 939, 870, 961]]" id="[158, 166]">95768375075957154386<br>32</td>
        <td data-bbox="[[1012, 921, 1095, 944], [1016, 940, 1079, 958]]" id="[159, 167]">2023-10-12<br>16:30:35</td>
      </tr>
      <tr>
        <td data-bbox="[161, 979, 194, 998]" id="171">支出</td>
        <td data-bbox="[211, 977, 313, 997]" id="172">示例支付账户A</td>
        <td data-bbox="[329, 976, 391, 997]" id="173">示例支付</td>
        <td data-bbox="[487, 975, 521, 995]" id="174">余额</td>
        <td data-bbox="[583, 976, 626, 995]" id="175">210.0</td>
        <td data-bbox="[650, 971, 832, 993]" id="168">649669639935298384081</td>
        <td data-bbox="[[843, 965, 1010, 984], [843, 980, 923, 998]]" id="[169, 176]">789012000000001<br>070012089</td>
        <td data-bbox="[[1014, 965, 1094, 982], [1014, 977, 1081, 998]]" id="[170, 177]">2023-10-12<br>12:28:40</td>
      </tr>
      <tr>
        <td data-bbox="[159, 1020, 191, 1039]" id="181">支出</td>
        <td data-bbox="[208, 1019, 242, 1039]" id="182">示例商户甲</td>
        <td data-bbox="[327, 1015, 390, 1039]" id="183">示例支付</td>
        <td data-bbox="[485, 1014, 533, 1037]" id="184">信用卡</td>
        <td data-bbox="[581, 1016, 617, 1036]" id="185">13.0</td>
        <td data-bbox="[[648, 1004, 837, 1027], [648, 1022, 681, 1042]]" id="[178, 186]">0656675709173074364513<br>759</td>
        <td data-bbox="[[841, 1004, 1016, 1024], [841, 1020, 862, 1039]]" id="[179, 187]">28986908105350277298<br>11</td>
        <td data-bbox="[[1010, 1002, 1093, 1023], [1013, 1017, 1080, 1038]]" id="[180, 188]">2023-10-13<br>08:12:07</td>
      </tr>
      <tr>
        <td data-bbox="[156, 1060, 189, 1082]" id="191">支出</td>
        <td data-bbox="[[204, 1050, 317, 1072], [204, 1067, 252, 1086]]" id="[192, 199]">扫二维码付款-快捷消费</td>
        <td data-bbox="[325, 1057, 386, 1079]" id="193">示例支付</td>
        <td data-bbox="[483, 1055, 531, 1077]" id="194">银行卡</td>
        <td data-bbox="[578, 1055, 618, 1077]" id="195">40.0</td>
        <td data-bbox="[[647, 1042, 1012, 1066], [648, 1063, 727, 1081]]" id="[189, 196]">50795606215936220143661<br>589137762</td>
        <td data-bbox="[[647, 1042, 1012, 1066], [839, 1059, 891, 1081]]" id="[189, 197]">17843351688152800050<br>54595</td>
        <td data-bbox="[[1011, 1042, 1093, 1063], [1012, 1057, 1077, 1078]]" id="[190, 198]">2023-10-13<br>17:30:41</td>
      </tr>
      <tr>
        <td data-bbox="[152, 1102, 185, 1122]" id="204">支出</td>
        <td data-bbox="[[202, 1092, 315, 1112], [201, 1109, 249, 1128]]" id="[203, 210]">扫二维码付款-快捷消费</td>
        <td data-bbox="[322, 1098, 384, 1120]" id="205">示例支付</td>
        <td data-bbox="[480, 1097, 529, 1119]" id="206">示例理财</td>
        <td data-bbox="[576, 1096, 616, 1118]" id="207">26.0</td>
        <td data-bbox="[[645, 1084, 834, 1108], [645, 1103, 686, 1122]]" id="[200, 208]">2772453568861541969743<br>2403</td>
        <td data-bbox="[838, 1090, 1012, 1112]" id="201">65739806196275533580</td>
        <td data-bbox="[[1011, 1080, 1092, 1104], [1011, 1097, 1076, 1118]]" id="[202, 209]">2023-10-13<br>12:58:14</td>
      </tr>
      <tr>
        <td data-bbox="[149, 1144, 182, 1164]" id="214">支出</td>
        <td data-bbox="[199, 1142, 263, 1163]" id="215">消费终端</td>
        <td data-bbox="[318, 1139, 353, 1162]" id="216">消费</td>
        <td data-bbox="[477, 1137, 526, 1160]" id="217">信用卡</td>
        <td data-bbox="[574, 1138, 630, 1159]" id="218">283.68</td>
        <td data-bbox="[[643, 1125, 833, 1149], [643, 1144, 674, 1164]]" id="[211, 219]">8378084252116864316456<br>421</td>
        <td data-bbox="[[836, 1123, 1008, 1147], [838, 1141, 918, 1159]]" id="[212, 220]">16050219550762049818<br>678162734</td>
        <td data-bbox="[[1008, 1121, 1091, 1144], [1011, 1138, 1077, 1159]]" id="[213, 221]">2023-10-14<br>02:14:24</td>
      </tr>
      <tr>
        <td data-bbox="[145, 1184, 179, 1203]" id="223">收入</td>
        <td data-bbox="[196, 1182, 245, 1204]" id="224">客户甲</td>
        <td data-bbox="[315, 1178, 379, 1203]" id="225">示例入账</td>
        <td data-bbox="[476, 1180, 510, 1199]" id="226">示例贷款</td>
        <td data-bbox="[573, 1179, 627, 1199]" id="227">1500.0</td>
        <td data-bbox="[642, 1172, 825, 1198]" id="228">059686195857069509644</td>
        <td data-bbox="[835, 1170, 1011, 1196]" id="229">64947389854279055207</td>
        <td data-bbox="[[1009, 1161, 1090, 1186], [1009, 1179, 1075, 1199]]" id="[222, 230]">2023-10-14<br>18:33:07</td>
      </tr>
      <tr>
        <td data-bbox="[141, 1226, 175, 1246]" id="234">收入</td>
        <td data-bbox="[192, 1224, 242, 1246]" id="235">客户甲</td>
        <td data-bbox="[312, 1222, 347, 1245]" id="236">代付</td>
        <td data-bbox="[473, 1219, 509, 1242]" id="237">余额</td>
        <td data-bbox="[571, 1219, 624, 1241]" id="238">1000.0</td>
        <td data-bbox="[[639, 1207, 832, 1231], [640, 1226, 681, 1245]]" id="[231, 239]">6633162843267474352337<br>7867</td>
        <td data-bbox="[[834, 1205, 1011, 1227], [835, 1222, 901, 1243]]" id="[232, 240]">79157866036884602367<br>9462907</td>
        <td data-bbox="[[1002, 1202, 1089, 1225], [1008, 1219, 1074, 1240]]" id="[233, 241]">2023-10-15<br>20:31:28</td>
      </tr>
      <tr>
        <td data-bbox="[139, 1268, 172, 1288]" id="248">支出</td>
        <td data-bbox="[[189, 1264, 281, 1288], [181, 1403, 199, 1421]]" id="[249, 287]">科技有限公司</td>
        <td data-bbox="[311, 1262, 388, 1286]" id="244">示例支付</td>
        <td data-bbox="[470, 1261, 507, 1284]" id="245">示例贷款</td>
        <td data-bbox="[569, 1262, 606, 1282]" id="246">49.7</td>
        <td data-bbox="[[638, 1248, 829, 1272], [639, 1268, 712, 1286]]" id="[242, 250]">9517566636902364207957<br>55382944</td>
        <td data-bbox="[[833, 1253, 968, 1277], [1005, 1258, 1072, 1282]]" id="[247, 251]">24102989885695379443<br>15:05:16</td>
        <td data-bbox="[[1007, 1244, 1088, 1265], [1005, 1258, 1072, 1282]]" id="[243, 251]">2023-10-16<br>15:05:16</td>
      </tr>
      <tr>
        <td data-bbox="[136, 1311, 169, 1331]" id="262">支出</td>
        <td data-bbox="[185, 1307, 279, 1330]" id="255">示例商贸</td>
        <td data-bbox="[306, 1305, 370, 1327]" id="256">示例支付</td>
        <td data-bbox="[469, 1303, 518, 1326]" id="257">信用卡</td>
        <td data-bbox="[568, 1304, 605, 1324]" id="258">70.0</td>
        <td data-bbox="[[636, 1289, 834, 1314], [637, 1310, 702, 1328]]" id="[252, 259]">72784357223735132517917<br>2222883</td>
        <td data-bbox="[[828, 1281, 1008, 1313], [831, 1302, 939, 1326]]" id="[253, 260]">789012000000009<br>07455319646</td>
        <td data-bbox="[[1007, 1285, 1085, 1306], [1006, 1301, 1071, 1322]]" id="[254, 261]">2023-10-16<br>21:53:24</td>
      </tr>
      <tr>
        <td data-bbox="[132, 1352, 167, 1375]" id="266">支出</td>
        <td data-bbox="[183, 1351, 233, 1373]" id="267">示例餐饮</td>
        <td data-bbox="[304, 1348, 354, 1370]" id="268">示例支付</td>
        <td data-bbox="[467, 1345, 502, 1368]" id="269">余额</td>
        <td data-bbox="[565, 1345, 619, 1366]" id="270">1000.0</td>
        <td data-bbox="[[634, 1332, 827, 1355], [634, 1351, 666, 1371]]" id="[265, 271]">3812293144734459687858<br>187</td>
        <td data-bbox="[[829, 1326, 1008, 1353], [830, 1345, 896, 1368]]" id="[263, 272]">789012000000022<br>5920189</td>
        <td data-bbox="[[1001, 1321, 1092, 1351], [1006, 1343, 1078, 1364]]" id="[264, 273]">2023-10-17<br>18:36:41</td>
      </tr>
      <tr>
        <td data-bbox="[129, 1394, 164, 1417]" id="280">支出</td>
        <td data-bbox="[[179, 1382, 289, 1410], [181, 1403, 199, 1421]]" id="[276, 287]">示例科技有限公司</td>
        <td data-bbox="[301, 1387, 397, 1414]" id="281">示例支付</td>
        <td data-bbox="[464, 1387, 500, 1410]" id="277">示例贷款</td>
        <td data-bbox="[563, 1387, 625, 1408]" id="278">1220.75</td>
        <td data-bbox="[[632, 1373, 829, 1398], [633, 1394, 721, 1411]]" id="[279, 282]">2357406498694649033676<br>3879754181</td>
        <td data-bbox="[[825, 1368, 979, 1396], [827, 1388, 862, 1410]]" id="[274, 283]">789012000000019<br>618</td>
        <td data-bbox="[[1007, 1365, 1084, 1392], [1000, 1382, 1072, 1409]]" id="[275, 285]">2023-10-17<br>01:42:22</td>
      </tr>
    </table>
  </div>

  <div class="footer">
    <div class="stamp" data-bbox="[[929, 1440, 1050, 1479], [942, 1472, 1035, 1511]]" id="[288, 289]">业务凭证<br>专用章</div>
  </div>
</div>


<div class="page" id="page-2">
  <div class="header">
    <div class="title" data-bbox="[486, 221, 784, 258]" id="2">示例银行A 交易流水证明</div>
    <div class="subtitle" data-bbox="[873, 202, 1067, 230]" id="1">编号: 00000000****0000000</div>
    <div class="statement" data-bbox="[192, 281, 846, 317]" id="3">兹证明: 客户甲 (证件号码:000000********0000) 在其示例银行A00000000****0000000中明细信息如下:</div>
    <div class="currency" data-bbox="[533, 332, 741, 364]" id="4">币种: 稳定币 / 单位: 元</div>
  </div>

  <div class="table-container">
    <table border="1" cellspacing="0" cellpadding="0" style="width: 100%;">
      <tr>
        <th colspan="8" data-bbox="[195, 362, 593, 393]" id="5">交易时间段: 2023-09-03 00:00:00 至 2023-12-31 23:59:59</th>
      </tr>
      <tr>
        <th data-bbox="[195, 408, 238, 434]" id="7">收/支</th>
        <th data-bbox="[262, 413, 325, 435]" id="8">交易对方</th>
        <th data-bbox="[386, 413, 449, 437]" id="9">商品说明</th>
        <th data-bbox="[491, 417, 574, 438]" id="10">收/付款方式</th>
        <th data-bbox="[588, 418, 626, 441]" id="11">金额</th>
        <th data-bbox="[687, 420, 763, 442]" id="12">交易订单号</th>
        <th data-bbox="[851, 422, 928, 443]" id="13">商家订单号</th>
        <th data-bbox="[987, 421, 1052, 446]" id="14">交易时间</th>
      </tr>
      <tr>
        <td data-bbox="[195, 442, 227, 462]" id="15">支出</td>
        <td data-bbox="[237, 441, 310, 464]" id="16">示例支付消费</td>
        <td data-bbox="[346, 444, 392, 466]" id="17">示例支付</td>
        <td data-bbox="[488, 446, 521, 468]" id="18">余额</td>
        <td data-bbox="[576, 450, 617, 469]" id="19">120.0</td>
        <td data-bbox="[[637, 442, 807, 463], [637, 457, 712, 475]]" id="[20, 23]">7420109595271378313878<br>394495870</td>
        <td data-bbox="[[810, 443, 965, 467], [812, 458, 884, 478]]" id="[21, 24]">91213247144796467064<br>571086412</td>
        <td data-bbox="[[966, 447, 1040, 465], [967, 461, 1025, 479]]" id="[22, 25]">2023-09-21<br>11:23:24</td>
      </tr>
      <tr>
        <td data-bbox="[195, 479, 226, 499]" id="26">支出</td>
        <td data-bbox="[238, 478, 333, 501]" id="27">示例支付平台A</td>
        <td data-bbox="[346, 478, 391, 503]" id="28">示例支付</td>
        <td data-bbox="[488, 484, 521, 504]" id="29">余额</td>
        <td data-bbox="[575, 486, 626, 508]" id="30">200.95</td>
        <td data-bbox="[[636, 479, 811, 501], [636, 491, 688, 513]]" id="[31, 34]">14340133290159177266921<br>017989</td>
        <td data-bbox="[[811, 482, 965, 502], [812, 496, 858, 515]]" id="[32, 35]">67522177132972435491<br>80374</td>
        <td data-bbox="[[966, 480, 1042, 503], [967, 494, 1030, 518]]" id="[33, 36]">2023-09-21<br>13:52:36</td>
      </tr>
      <tr>
        <td data-bbox="[193, 514, 227, 537]" id="37">支出</td>
        <td data-bbox="[[238, 509, 341, 532], [238, 522, 284, 544]]" id="[38, 39]">扫二维码付款-快捷消费</td>
        <td data-bbox="[346, 518, 405, 539]" id="40">示例支付</td>
        <td data-bbox="[489, 521, 522, 542]" id="41">示例贷款</td>
        <td data-bbox="[577, 524, 611, 543]" id="42">45.0</td>
        <td data-bbox="[[636, 516, 971, 539], [636, 529, 660, 550]]" id="[43, 45]">6463876194901137398826<br>51</td>
        <td data-bbox="[[636, 516, 971, 539], [812, 533, 852, 551]]" id="[43, 46]">60655169390809722560<br>8563</td>
        <td data-bbox="[[963, 516, 1043, 540], [970, 534, 1027, 551]]" id="[44, 47]">2023-09-21<br>21:25:19</td>
      </tr>
      <tr>
        <td data-bbox="[195, 554, 226, 573]" id="48">支出</td>
        <td data-bbox="[238, 553, 285, 575]" id="49">示例商户乙</td>
        <td data-bbox="[347, 555, 405, 576]" id="50">示例支付</td>
        <td data-bbox="[489, 557, 522, 577]" id="51">余额</td>
        <td data-bbox="[576, 559, 628, 581]" id="52">500.98</td>
        <td data-bbox="[[637, 553, 812, 574], [639, 568, 712, 586]]" id="[53, 56]">0442637789135342202362<br>813537454</td>
        <td data-bbox="[[813, 555, 972, 575], [814, 568, 851, 588]]" id="[54, 57]">40342502586201123400<br>5323</td>
        <td data-bbox="[[969, 557, 1045, 575], [972, 570, 1029, 588]]" id="[55, 58]">2023-09-22<br>17:17:52</td>
      </tr>
      <tr>
        <td data-bbox="[193, 590, 227, 613]" id="59">支出</td>
        <td data-bbox="[[239, 584, 336, 607], [239, 600, 283, 618]]" id="[60, 65]">示例科技服务有限公司</td>
        <td data-bbox="[345, 590, 392, 615]" id="61">示例支付</td>
        <td data-bbox="[489, 594, 535, 616]" id="62">银行卡</td>
        <td data-bbox="[577, 598, 613, 617]" id="63">68.0</td>
        <td data-bbox="[[639, 590, 816, 611], [640, 605, 692, 623]]" id="[64, 68]">19373971550134465361972<br>385728</td>
        <td data-bbox="[[812, 591, 978, 611], [815, 606, 859, 625]]" id="[66, 69]">31438865269520457738<br>25714</td>
        <td data-bbox="[[970, 593, 1047, 611], [972, 608, 1033, 625]]" id="[67, 70]">2023-09-22<br>04:26:44</td>
      </tr>
      <tr>
        <td data-bbox="[194, 630, 226, 650]" id="71">支出</td>
        <td data-bbox="[240, 631, 322, 649]" id="72">示例市示例区示例路1号</td>
        <td data-bbox="[347, 631, 405, 652]" id="73">示例支付</td>
        <td data-bbox="[489, 632, 535, 654]" id="74">信用卡</td>
        <td data-bbox="[75, 635, 611, 655]" id="75">14.0</td>
        <td data-bbox="[[639, 627, 1049, 649], [639, 641, 686, 661]]" id="[76, 77]">79870123653193377666125<br>29222</td>
        <td data-bbox="[[639, 627, 1049, 649], [815, 642, 905, 662]]" id="[76, 78]">44597255833710909672<br>82521720922</td>
        <td data-bbox="[[639, 627, 1049, 649], [973, 643, 1032, 661]]" id="[76, 79]">2023-09-22<br>13:21:45</td>
      </tr>
      <tr>
        <td data-bbox="[194, 667, 225, 687]" id="80">支出</td>
        <td data-bbox="[238, 666, 311, 689]" id="81">示例支付消费</td>
        <td data-bbox="[348, 669, 392, 688]" id="82">示例支付</td>
        <td data-bbox="[491, 669, 522, 690]" id="83">余额</td>
        <td data-bbox="[578, 673, 614, 692]" id="84">28.0</td>
        <td data-bbox="[[639, 664, 812, 687], [641, 680, 708, 698]]" id="[85, 88]">7059498419369055799181<br>99349998</td>
        <td data-bbox="[817, 673, 976, 694]" id="86">26934658152837670326<br>05:39:54</td>
        <td data-bbox="[[973, 665, 1051, 688], [973, 678, 1037, 701]]" id="[87, 89]">2023-09-22<br>05:39:54</td>
      </tr>
      <tr>
        <td data-bbox="[194, 706, 225, 726]" id="90">支出</td>
        <td data-bbox="[[238, 698, 341, 720], [238, 711, 284, 733]]" id="[91, 92]">扫二维码付款-快捷消费</td>
        <td data-bbox="[347, 706, 405, 727]" id="93">示例支付</td>
        <td data-bbox="[491, 707, 536, 730]" id="94">信用卡</td>
        <td data-bbox="[579, 711, 621, 730]" id="95">645.0</td>
        <td data-bbox="[[640, 702, 1052, 724], [640, 717, 670, 736]]" id="[96, 97]">50611322279370660134587<br>319</td>
        <td data-bbox="[[640, 702, 1052, 724], [817, 718, 854, 737]]" id="[96, 98]">32944937978876575539<br>1892</td>
        <td data-bbox="[[640, 702, 1052, 724], [976, 718, 1036, 736]]" id="[96, 99]">2023-09-22<br>04:10:20</td>
      </tr>
      <tr>
        <td data-bbox="[194, 744, 225, 763]" id="100">支出</td>
        <td data-bbox="[[238, 738, 341, 757], [238, 752, 283, 770]]" id="[101, 107]">扫二维码付款-快捷消费</td>
        <td data-bbox="[346, 741, 406, 766]" id="102">示例支付</td>
        <td data-bbox="[490, 745, 536, 766]" id="103">信用卡</td>
        <td data-bbox="[578, 745, 623, 770]" id="104">225.0</td>
        <td data-bbox="[642, 748, 809, 767]" id="105">674840145563020204750</td>
        <td data-bbox="[[818, 741, 975, 760], [816, 754, 836, 775]]" id="[106, 109]">94211679384930981819<br>3</td>
        <td data-bbox="[[977, 743, 1053, 759], [976, 753, 1038, 777]]" id="[108, 110]">2023-09-22<br>23:14:53</td>
      </tr>
      <tr>
        <td data-bbox="[193, 782, 225, 801]" id="111">支出</td>
        <td data-bbox="[[238, 773, 342, 796], [238, 788, 284, 810]]" id="[112, 117]">扫二维码付款-快捷消费</td>
        <td data-bbox="[347, 782, 406, 803]" id="113">示例支付</td>
        <td data-bbox="[490, 782, 525, 805]" id="114">余额</td>
        <td data-bbox="[577, 783, 617, 809]" id="115">39.0</td>
        <td data-bbox="[[642, 778, 816, 797], [642, 793, 666, 812]]" id="[116, 120]">4743241187066982054682<br>04</td>
        <td data-bbox="[[820, 780, 980, 797], [821, 794, 888, 811]]" id="[118, 121]">28052873563316230989<br>64499673</td>
        <td data-bbox="[[977, 779, 1054, 797], [980, 793, 1037, 811]]" id="[119, 122]">2023-09-22<br>13:09:19</td>
      </tr>
      <tr>
        <td data-bbox="[193, 820, 224, 840]" id="123">支出</td>
        <td data-bbox="[[238, 813, 341, 833], [237, 826, 283, 847]]" id="[124, 130]">扫二维码付款-快捷消费</td>
        <td data-bbox="[347, 820, 406, 841]" id="125">示例支付</td>
        <td data-bbox="[491, 820, 526, 843]" id="126">示例贷款</td>
        <td data-bbox="[581, 824, 616, 843]" id="127">20.0</td>
        <td data-bbox="[[643, 816, 819, 835], [644, 831, 727, 848]]" id="[128, 132]">52281404445323043580360<br>0856229392</td>
        <td data-bbox="[[819, 816, 981, 836], [819, 830, 852, 850]]" id="[129, 133]">91942629573532540948<br>934</td>
        <td data-bbox="[[978, 817, 1055, 835], [980, 831, 1041, 849]]" id="[131, 134]">2023-09-22<br>07:47:09</td>
      </tr>
      <tr>
        <td data-bbox="[193, 859, 224, 878]" id="135">支出</td>
        <td data-bbox="[239, 859, 323, 877]" id="136">示例支付平台</td>
        <td data-bbox="[348, 859, 407, 880]" id="137">示例支付</td>
        <td data-bbox="[492, 859, 537, 881]" id="138">示例理财</td>
        <td data-bbox="[581, 862, 630, 881]" id="139">1500.0</td>
        <td data-bbox="[[644, 855, 816, 872], [644, 869, 698, 887]]" id="[140, 143]">9541338466289641717495<br>600896</td>
        <td data-bbox="[[820, 854, 981, 874], [822, 870, 919, 887]]" id="[141, 144]">01601240699605407525<br>649195262370</td>
        <td data-bbox="[[979, 855, 1057, 873], [981, 869, 1040, 887]]" id="[142, 145]">2023-09-22<br>14:36:15</td>
      </tr>
      <tr>
        <td data-bbox="[193, 897, 224, 917]" id="146">支出</td>
        <td data-bbox="[237, 894, 285, 919]" id="147">示例商户乙</td>
        <td data-bbox="[349, 899, 406, 917]" id="148">示例支付</td>
        <td data-bbox="[492, 897, 527, 920]" id="149">示例贷款</td>
        <td data-bbox="[581, 899, 633, 921]" id="150">500.95</td>
        <td data-bbox="[[644, 894, 820, 911], [645, 908, 668, 925]]" id="[151, 154]">6868703500144758050288<br>40</td>
        <td data-bbox="[[820, 892, 983, 912], [823, 909, 836, 923]]" id="[152, 155]">62561802188925586537<br>7</td>
        <td data-bbox="[[981, 893, 1059, 911], [981, 906, 1045, 927]]" id="[153, 156]">2023-09-22<br>23:05:32</td>
      </tr>
      <tr>
        <td data-bbox="[193, 936, 224, 956]" id="157">支出</td>
        <td data-bbox="[238, 937, 270, 956]" id="158">示例商户</td>
        <td data-bbox="[347, 937, 380, 957]" id="159">消费</td>
        <td data-bbox="[493, 937, 525, 957]" id="160">余额</td>
        <td data-bbox="[581, 938, 617, 958]" id="161">8.99</td>
        <td data-bbox="[646, 937, 816, 958]" id="162">483793702943946606770</td>
        <td data-bbox="[[823, 931, 981, 951], [822, 945, 848, 965]]" id="[163, 165]">37133094710455105578<br>04</td>
        <td data-bbox="[[981, 930, 1061, 951], [982, 944, 1047, 965]]" id="[164, 166]">2023-09-22<br>23:57:35</td>
      </tr>
      <tr>
        <td data-bbox="[191, 974, 224, 996]" id="167">收入</td>
        <td data-bbox="[[239, 969, 335, 987], [238, 983, 256, 1000]]" id="[168, 174]">示例贸易B有限公司有限公司</td>
        <td data-bbox="[349, 975, 472, 995]" id="169">工资代发及绩效奖金</td>
        <td data-bbox="[493, 974, 538, 996]" id="170">银行卡</td>
        <td data-bbox="[582, 975, 642, 997]" id="171">34223.0</td>
        <td data-bbox="[[646, 968, 827, 988], [646, 983, 691, 1001]]" id="[172, 175]">13134044402265113936833<br>88913</td>
        <td data-bbox="[[821, 968, 1063, 988], [826, 983, 917, 1001]]" id="[173, 176]">239926452238315556594<br>74268744626</td>
        <td data-bbox="[[821, 968, 1063, 988], [985, 983, 1046, 1001]]" id="[173, 177]">2023-09-23<br>12:04:28</td>
      </tr>
      <tr>
        <td data-bbox="[192, 1014, 223, 1034]" id="178">支出</td>
        <td data-bbox="[238, 1013, 297, 1034]" id="179">示例科技</td>
        <td data-bbox="[349, 1014, 393, 1033]" id="180">示例支付</td>
        <td data-bbox="[493, 1013, 539, 1035]" id="181">信用卡</td>
        <td data-bbox="[582, 1015, 635, 1036]" id="182">279.93</td>
        <td data-bbox="[[646, 1007, 827, 1027], [646, 1022, 708, 1040]]" id="[183, 185]">4596573856076360963794<br>0255554</td>
        <td data-bbox="[[824, 1006, 1064, 1026], [826, 1022, 878, 1040]]" id="[184, 186]">46619429087337530740<br>070318</td>
        <td data-bbox="[[824, 1006, 1064, 1026], [986, 1022, 1044, 1040]]" id="[184, 187]">2023-09-25<br>16:11:35</td>
      </tr>
      <tr>
        <td data-bbox="[191, 1053, 222, 1073]" id="188">收入</td>
        <td data-bbox="[238, 1053, 283, 1072]" id="189">客户甲</td>
        <td data-bbox="[348, 1053, 381, 1073]" id="190">代付</td>
        <td data-bbox="[493, 1052, 540, 1074]" id="191">示例理财</td>
        <td data-bbox="[584, 1054, 633, 1073]" id="195">1000.0</td>
        <td data-bbox="[[647, 1046, 829, 1066], [647, 1061, 694, 1079]]" id="[192, 196]">44761637844022775753116<br>49333</td>
        <td data-bbox="[823, 1048, 990, 1074]" id="193">386872601131654131666</td>
        <td data-bbox="[[986, 1044, 1065, 1065], [987, 1061, 1045, 1079]]" id="[194, 197]">2023-09-29<br>17:10:31</td>
      </tr>
      <tr>
        <td data-bbox="[191, 1093, 223, 1113]" id="203">支出</td>
        <td data-bbox="[238, 1092, 297, 1113]" id="198">示例科技</td>
        <td data-bbox="[349, 1093, 393, 1112]" id="204">示例支付</td>
        <td data-bbox="[493, 1091, 528, 1114]" id="199">示例贷款</td>
        <td data-bbox="[584, 1092, 636, 1113]" id="200">500.96</td>
        <td data-bbox="[647, 1090, 824, 1110]" id="201">3403018954648400722514</td>
        <td data-bbox="[[828, 1083, 1066, 1104], [829, 1100, 920, 1118]]" id="[202, 205]">74552595774247628028<br>08182768646</td>
        <td data-bbox="[[828, 1083, 1066, 1104], [989, 1099, 1049, 1117]]" id="[202, 206]">2023-09-30<br>06:51:03</td>
      </tr>
      <tr>
        <td data-bbox="[191, 1133, 222, 1153]" id="212">支出</td>
        <td data-bbox="[237, 1132, 309, 1153]" id="213">示例团餐商户</td>
        <td data-bbox="[349, 1131, 420, 1152]" id="207">示例团餐支付</td>
        <td data-bbox="[494, 1131, 540, 1153]" id="208">示例理财</td>
        <td data-bbox="[584, 1131, 622, 1154]" id="209">44.5</td>
        <td data-bbox="[[648, 1124, 827, 1141], [647, 1136, 703, 1158]]" id="[210, 214]">2537228960979981827876<br>452446</td>
        <td data-bbox="[[826, 1122, 1068, 1142], [829, 1139, 928, 1156]]" id="[211, 215]">05293930777463052422<br>835543600741</td>
        <td data-bbox="[[826, 1122, 1068, 1142], [991, 1138, 1052, 1156]]" id="[211, 216]">2023-09-30<br>14:29:00</td>
      </tr>
      <tr>
        <td data-bbox="[191, 1173, 222, 1192]" id="223">支出</td>
        <td data-bbox="[237, 1173, 269, 1191]" id="224">示例商户甲</td>
        <td data-bbox="[348, 1171, 407, 1192]" id="217">示例支付</td>
        <td data-bbox="[494, 1171, 527, 1190]" id="218">示例贷款</td>
        <td data-bbox="[585, 1171, 628, 1192]" id="219">551.0</td>
        <td data-bbox="[[648, 1163, 830, 1182], [649, 1178, 725, 1195]]" id="[220, 225]">9838803066067740020554<br>031864208</td>
        <td data-bbox="[829, 1169, 992, 1188]" id="221">381771915064761468017</td>
        <td data-bbox="[[993, 1163, 1066, 1181], [992, 1175, 1055, 1197]]" id="[222, 226]">2023-10-01<br>23:24:22</td>
      </tr>
      <tr>
        <td data-bbox="[190, 1212, 221, 1232]" id="234">支出</td>
        <td data-bbox="[[236, 1204, 341, 1224], [236, 1220, 281, 1238]]" id="[227, 235]">扫二维码付款-快捷消费</td>
        <td data-bbox="[348, 1209, 407, 1231]" id="228">示例支付</td>
        <td data-bbox="[494, 1208, 541, 1231]" id="229">示例理财</td>
        <td data-bbox="[586, 1210, 621, 1230]" id="230">30.0</td>
        <td data-bbox="[[650, 1202, 826, 1219], [651, 1218, 733, 1235]]" id="[231, 236]">1205667686355720894145<br>5999185367</td>
        <td data-bbox="[[832, 1202, 991, 1219], [833, 1217, 931, 1234]]" id="[232, 237]">05029932774465100991<br>357663492291</td>
        <td data-bbox="[[993, 1201, 1070, 1219], [995, 1216, 1054, 1234]]" id="[233, 238]">2023-10-02<br>19:03:19</td>
      </tr>
      <tr>
        <td data-bbox="[190, 1253, 221, 1273]" id="243">支出</td>
        <td data-bbox="[235, 1250, 308, 1271]" id="244">示例支付消费</td>
        <td data-bbox="[347, 1250, 394, 1272]" id="245">示例支付</td>
        <td data-bbox="[495, 1248, 542, 1271]" id="239">银行卡</td>
        <td data-bbox="[586, 1249, 624, 1272]" id="240">88.0</td>
        <td data-bbox="[[649, 1240, 834, 1262], [651, 1257, 711, 1275]]" id="[241, 246]">71771957711728708207504<br>3453215</td>
        <td data-bbox="[[831, 1240, 1072, 1260], [833, 1257, 925, 1275]]" id="[242, 247]">17080039190876229385<br>138****0000</td>
        <td data-bbox="[[831, 1240, 1072, 1260], [995, 1255, 1058, 1276]]" id="[242, 248]">2023-10-02<br>17:29:00</td>
      </tr>
      <tr>
        <td data-bbox="[189, 1293, 220, 1313]" id="252">支出</td>
        <td data-bbox="[235, 1292, 322, 1313]" id="253">示例支付平台</td>
        <td data-bbox="[346, 1289, 406, 1311]" id="254">示例支付</td>
        <td data-bbox="[495, 1289, 530, 1312]" id="255">示例贷款</td>
        <td data-bbox="[587, 1291, 629, 1310]" id="256">120.0</td>
        <td data-bbox="[[649, 1280, 832, 1302], [650, 1298, 674, 1317]]" id="[249, 257]">5364547197204238890687<br>15</td>
        <td data-bbox="[[830, 1274, 997, 1305], [833, 1296, 866, 1315]]" id="[250, 258]">49912028484755145061<br>289</td>
        <td data-bbox="[[22-10-02], [997, 1293, 1060, 1315]]" id="[251, 259]">2023-10-02<br>22:53:47</td>
      </tr>
      <tr>
        <td data-bbox="[189, 1334, 220, 1355]" id="264">支出</td>
        <td data-bbox="[[234, 1324, 341, 1347], [235, 1342, 281, 1361]]" id="[262, 268]">扫二维码付款-快捷消费</td>
        <td data-bbox="[347, 1331, 407, 1353]" id="265">示例支付</td>
        <td data-bbox="[495, 1330, 543, 1353]" id="266">示例理财</td>
        <td data-bbox="[587, 1331, 617, 1351]" id="267">8.0</td>
        <td data-bbox="[[651, 1320, 837, 1342], [651, 1335, 691, 1358]]" id="[260, 269]">20275114459232116860830<br>2356</td>
        <td data-bbox="[[830, 1316, 996, 1343], [835, 1336, 872, 1356]]" id="[261, 270]">32944937978876575539<br>1892</td>
        <td data-bbox="[[994, 1312, 1080, 1346], [999, 1336, 1065, 1354]]" id="[263, 271]">2023-10-05<br>02:57:54</td>
      </tr>
      <tr>
        <td data-bbox="[188, 1375, 219, 1395]" id="275">收入</td>
        <td data-bbox="[234, 1374, 281, 1396]" id="276">客户甲</td>
        <td data-bbox="[347, 1373, 380, 1395]" id="277">代付</td>
        <td data-bbox="[495, 1370, 531, 1393]" id="278">余额</td>
        <td data-bbox="[588, 1371, 632, 1393]" id="279">500.0</td>
        <td data-bbox="[651, 1368, 817, 1391]" id="280">90947434392416664840</td>
        <td data-bbox="[[835, 1359, 972, 1382], [835, 1376, 872, 1396]]" id="[272, 281]">789012000000005<br>095.99</td>
        <td data-bbox="[[999, 1360, 1077, 1381], [996, 1373, 1065, 1397]]" id="[274, 282]">2023-10-05<br>07:42:15</td>
      </tr>
    </table>
  </div>

  <div class="footer">
    <div class="stamp" data-bbox="[[934, 1427, 1048, 1465], [948, 1459, 1036, 1496]]" id="[284, 285]">业务凭证<br>专用章</div>
  </div>
</div>


<div class="page" id="page-3">
  <div class="header">
    <div class="title" data-bbox="[389, 217, 674, 254]" id="2">示例银行A 交易流水证明</div>
    <div class="subtitle" data-bbox="[758, 199, 944, 225]" id="1">编号: 00000000****0000000</div>
    <div class="statement" data-bbox="[115, 274, 737, 310]" id="3">兹证明: 客户甲 (证件号码:000000********0000) 在其示例银行A00000000****0000000中明细信息如下:</div>
    <div class="currency" data-bbox="[440, 323, 639, 357]" id="4">币种: 稳定币 / 单位: 元</div>
  </div>

  <div class="table-container">
    <table border="1" cellspacing="0" cellpadding="0" style="width: 100%;">
      <tr>
        <th colspan="8" data-bbox="[123, 353, 499, 383]" id="5">交易时间段: 2023-09-03 00:00:00 至 2023-12-31 23:59:59</th>
      </tr>
      <tr>
        <th data-bbox="[124, 400, 166, 422]" id="7">收/支</th>
        <th data-bbox="[186, 401, 247, 425]" id="8">交易对方</th>
        <th data-bbox="[305, 403, 366, 427]" id="9">商品说明</th>
        <th data-bbox="[404, 405, 484, 429]" id="10">收/付款方式</th>
        <th data-bbox="[495, 405, 535, 430]" id="11">金额</th>
        <th data-bbox="[590, 407, 664, 432]" id="12">交易订单号</th>
        <th data-bbox="[751, 412, 822, 434]" id="13">商家订单号</th>
        <th data-bbox="[881, 413, 943, 435]" id="14">交易时间</th>
      </tr>
      <tr>
        <td data-bbox="[125, 431, 157, 450]" id="15">收入</td>
        <td data-bbox="[168, 432, 210, 451]" id="16">客户甲</td>
        <td data-bbox="[269, 432, 325, 453]" id="17">示例入账</td>
        <td data-bbox="[404, 435, 435, 455]" id="18">余额</td>
        <td data-bbox="[487, 438, 535, 457]" id="19">3000.0</td>
        <td data-bbox="[546, 439, 692, 459]" id="20">72117550026577442871</td>
        <td data-bbox="[[710, 434, 936, 455], [712, 449, 761, 467]]" id="[21, 22]">319300868759153868570<br>220212</td>
        <td data-bbox="[861, 447, 919, 470]" id="23">2023-09-03<br>11:10:23</td>
      </tr>
      <tr>
        <td data-bbox="[128, 467, 158, 487]" id="24">支出</td>
        <td data-bbox="[170, 469, 249, 487]" id="25">示例金融科技</td>
        <td data-bbox="[270, 468, 303, 490]" id="26">示例支付B</td>
        <td data-bbox="[406, 472, 437, 491]" id="27">示例贷款</td>
        <td data-bbox="[491, 475, 537, 494]" id="28">463.34</td>
        <td data-bbox="[[548, 468, 711, 488], [548, 481, 613, 501]]" id="[29, 31]">2966171396568720322983<br>63942252</td>
        <td data-bbox="[[713, 470, 862, 490], [717, 484, 786, 502]]" id="[30, 33]">45391478116535425981<br>877321077</td>
        <td data-bbox="[[864, 472, 939, 490], [866, 485, 926, 503]]" id="[32, 34]">2023-09-03<br>05:32:58</td>
      </tr>
      <tr>
        <td data-bbox="[129, 504, 160, 523]" id="35">收入</td>
        <td data-bbox="[171, 505, 214, 524]" id="36">客户甲</td>
        <td data-bbox="[273, 505, 304, 526]" id="37">代付</td>
        <td data-bbox="[409, 508, 450, 527]" id="38">银行卡</td>
        <td data-bbox="[492, 510, 532, 529]" id="39">500.0</td>
        <td data-bbox="[[550, 503, 719, 525], [552, 521, 565, 535]]" id="[40, 43]">85131999541398225078951<br>6</td>
        <td data-bbox="[[716, 505, 871, 526], [719, 520, 784, 538]]" id="[41, 44]">15699767363842005507<br>00035245</td>
        <td data-bbox="[[864, 508, 942, 526], [870, 521, 927, 538]]" id="[42, 45]">2023-09-05<br>18:30:15</td>
      </tr>
      <tr>
        <td data-bbox="[131, 539, 161, 559]" id="46">支出</td>
        <td data-bbox="[174, 541, 252, 559]" id="47">科技有限公司</td>
        <td data-bbox="[276, 539, 343, 564]" id="48">示例支付</td>
        <td data-bbox="[411, 542, 454, 564]" id="49">信用卡</td>
        <td data-bbox="[495, 546, 548, 564]" id="50">6334.91</td>
        <td data-bbox="[552, 545, 723, 566]" id="51">96348066078115114808806</td>
        <td data-bbox="[[721, 542, 873, 562], [722, 554, 787, 576]]" id="[52, 54]">89981424039274499571<br>29557055</td>
        <td data-bbox="[[870, 543, 945, 561], [872, 556, 933, 574]]" id="[53, 55]">2023-09-06<br>05:03:32</td>
      </tr>
      <tr>
        <td data-bbox="[132, 577, 162, 596]" id="56">支出</td>
        <td data-bbox="[176, 575, 242, 598]" id="57">示例团餐商户</td>
        <td data-bbox="[276, 576, 346, 599]" id="58">示例团餐支付</td>
        <td data-bbox="[413, 580, 445, 599]" id="59">示例贷款</td>
        <td data-bbox="[495, 580, 526, 603]" id="60">9.9</td>
        <td data-bbox="[555, 581, 716, 603]" id="61">562182564559272362370</td>
        <td data-bbox="[[723, 576, 950, 598], [724, 590, 782, 610]]" id="[62, 63]">65055130224539856591<br>8287122</td>
        <td data-bbox="[[723, 576, 950, 598], [873, 589, 937, 612]]" id="[62, 64]">2023-09-07<br>06:43:40</td>
      </tr>
      <tr>
        <td data-bbox="[132, 612, 166, 634]" id="65">支出</td>
        <td data-bbox="[[177, 606, 268, 628], [178, 622, 196, 639]]" id="[66, 71]">示例驿站示例路店</td>
        <td data-bbox="[280, 614, 348, 635]" id="67">示例团餐支付</td>
        <td data-bbox="[416, 617, 459, 636]" id="68">示例信用贷</td>
        <td data-bbox="[500, 619, 540, 638]" id="69">53.58</td>
        <td data-bbox="[[557, 612, 953, 635], [558, 626, 596, 644]]" id="[70, 72]">29068031914751961035403<br>9903</td>
        <td data-bbox="[[557, 612, 953, 635], [728, 626, 807, 646]]" id="[70, 73]">21784619898807398882<br>7188284372</td>
        <td data-bbox="[[557, 612, 953, 635], [879, 629, 937, 647]]" id="[70, 74]">2023-09-09<br>14:28:28</td>
      </tr>
      <tr>
        <td data-bbox="[137, 650, 167, 670]" id="75">支出</td>
        <td data-bbox="[180, 652, 246, 670]" id="76">示例团餐商户</td>
        <td data-bbox="[283, 651, 350, 672]" id="77">示例团餐支付</td>
        <td data-bbox="[418, 652, 462, 674]" id="78">示例理财</td>
        <td data-bbox="[502, 655, 536, 674]" id="79">62.5</td>
        <td data-bbox="[560, 654, 718, 676]" id="80">926395919192147365352</td>
        <td data-bbox="[[732, 652, 880, 669], [731, 663, 817, 683]]" id="[81, 83]">45869714996619563651<br>63715483276</td>
        <td data-bbox="[[877, 652, 956, 670], [884, 666, 942, 683]]" id="[82, 84]">2023-09-09<br>14:28:28</td>
      </tr>
      <tr>
        <td data-bbox="[138, 688, 168, 707]" id="85">支出</td>
        <td data-bbox="[182, 689, 249, 706]" id="86">ETC通行费</td>
        <td data-bbox="[284, 688, 340, 709]" id="87">示例支付</td>
        <td data-bbox="[421, 690, 452, 710]" id="88">示例贷款</td>
        <td data-bbox="[507, 693, 544, 712]" id="89">19.09</td>
        <td data-bbox="[[566, 688, 729, 705], [566, 700, 616, 718]]" id="[90, 93]">4971056387621024804616<br>426077</td>
        <td data-bbox="[734, 689, 888, 706]" id="91">72864591145537488494<br>1</td>
        <td data-bbox="[[880, 689, 958, 706], [888, 702, 944, 720]]" id="[92, 94]">2023-09-10<br>14:16:48</td>
      </tr>
      <tr>
        <td data-bbox="[140, 725, 170, 745]" id="95">支出</td>
        <td data-bbox="[[184, 720, 280, 737], [183, 733, 226, 751]]" id="[96, 102]">扫二维码付款-快捷消费</td>
        <td data-bbox="[287, 725, 343, 746]" id="97">示例支付</td>
        <td data-bbox="[423, 727, 466, 746]" id="98">银行卡</td>
        <td data-bbox="[509, 730, 540, 749]" id="99">12.0</td>
        <td data-bbox="[[566, 722, 734, 743], [567, 737, 589, 753]]" id="[100, 104]">7562022351267045424956<br>87</td>
        <td data-bbox="[[736, 723, 885, 743], [738, 738, 797, 755]]" id="[101, 105]">789012000000016<br>9595604</td>
        <td data-bbox="[[889, 726, 960, 743], [891, 738, 950, 755]]" id="[103, 106]">2023-09-11<br>05:03:16</td>
      </tr>
      <tr>
        <td data-bbox="[142, 762, 172, 781]" id="107">支出</td>
        <td data-bbox="[185, 762, 265, 780]" id="108">示例市示例区示例路1号</td>
        <td data-bbox="[289, 761, 345, 782]" id="109">示例支付</td>
        <td data-bbox="[427, 763, 470, 785]" id="110">示例理财</td>
        <td data-bbox="[512, 766, 549, 784]" id="111">112.0</td>
        <td data-bbox="[[570, 759, 739, 778], [571, 775, 586, 789]]" id="[112, 115]">4382948470920900286241<br>9</td>
        <td data-bbox="[[738, 760, 889, 780], [741, 774, 799, 792]]" id="[113, 116]">67167189103693706617<br>8619734</td>
        <td data-bbox="[[893, 761, 966, 779], [895, 775, 953, 793]]" id="[114, 117]">2023-09-12<br>02:32:41</td>
      </tr>
      <tr>
        <td data-bbox="[144, 799, 174, 818]" id="118">支出</td>
        <td data-bbox="[188, 800, 267, 818]" id="119">示例乐园</td>
        <td data-bbox="[292, 799, 359, 820]" id="120">示例团餐支付</td>
        <td data-bbox="[429, 800, 461, 820]" id="121">余额</td>
        <td data-bbox="[513, 803, 546, 823]" id="122">37.1</td>
        <td data-bbox="[[573, 798, 744, 815], [574, 810, 611, 829]]" id="[123, 126]">8196874792854472880824<br>6308</td>
        <td data-bbox="[[743, 797, 899, 817], [744, 812, 767, 829]]" id="[124, 127]">43225855124524740242<br>63</td>
        <td data-bbox="[[892, 798, 970, 816], [897, 809, 957, 832]]" id="[125, 128]">2023-09-13<br>16:22:27</td>
      </tr>
      <tr>
        <td data-bbox="[146, 837, 176, 857]" id="129">支出</td>
        <td data-bbox="[[189, 832, 287, 849], [188, 843, 233, 864]]" id="[130, 131]">扫二维码付款-快捷消费</td>
        <td data-bbox="[293, 836, 350, 857]" id="132">示例支付</td>
        <td data-bbox="[432, 839, 475, 858]" id="133">示例理财</td>
        <td data-bbox="[517, 841, 557, 860]" id="134">340.0</td>
        <td data-bbox="[[577, 835, 741, 852], [577, 848, 599, 865]]" id="[135, 138]">72211157124795211210529<br>56</td>
        <td data-bbox="[[747, 834, 900, 854], [749, 848, 770, 866]]" id="[136, 139]">67102439281045618902<br>54</td>
        <td data-bbox="[[898, 835, 974, 853], [901, 847, 960, 868]]" id="[137, 140]">2023-09-14<br>19:14:49</td>
      </tr>
      <tr>
        <td data-bbox="[148, 875, 178, 895]" id="141">支出</td>
        <td data-bbox="[[191, 870, 289, 887], [191, 883, 235, 901]]" id="[142, 149]">扫二维码付款-快捷消费</td>
        <td data-bbox="[296, 874, 352, 895]" id="143">示例支付</td>
        <td data-bbox="[435, 875, 478, 897]" id="144">信用卡</td>
        <td data-bbox="[520, 878, 560, 897]" id="145">440.0</td>
        <td data-bbox="[[579, 871, 748, 890], [580, 885, 625, 903]]" id="[146, 150]">9254509076202514640228<br>02275</td>
        <td data-bbox="[[748, 871, 905, 891], [752, 887, 847, 904]]" id="[147, 151]">94569801375216695400<br>432098599620</td>
        <td data-bbox="[[904, 873, 978, 891], [905, 885, 964, 906]]" id="[148, 152]">2023-09-14<br>15:33:41</td>
      </tr>
      <tr>
        <td data-bbox="[150, 913, 180, 933]" id="153">支出</td>
        <td data-bbox="[[195, 907, 286, 925], [193, 921, 225, 940]]" id="[154, 161]">示例市电力服务公司</td>
        <td data-bbox="[299, 913, 341, 932]" id="155">示例支付</td>
        <td data-bbox="[436, 913, 481, 935]" id="156">示例理财</td>
        <td data-bbox="[523, 917, 564, 935]" id="157">500.0</td>
        <td data-bbox="[583, 915, 750, 935]" id="158">9489443114464700217880</td>
        <td data-bbox="[[752, 909, 909, 929], [752, 920, 818, 944]]" id="[159, 162]">40564402128406773042<br>81961927</td>
        <td data-bbox="[[906, 910, 981, 928], [908, 924, 966, 942]]" id="[160, 163]">2023-09-14<br>15:30:15</td>
      </tr>
      <tr>
        <td data-bbox="[152, 952, 182, 970]" id="164">支出</td>
        <td data-bbox="[195, 952, 252, 969]" id="165">消费终端</td>
        <td data-bbox="[301, 952, 332, 971]" id="166">消费</td>
        <td data-bbox="[440, 953, 483, 971]" id="167">示例信用贷</td>
        <td data-bbox="[526, 954, 574, 972]" id="168">283.68</td>
        <td data-bbox="[586, 953, 757, 973]" id="169">3958827495822594153554<br>09018</td>
        <td data-bbox="[[756, 947, 910, 967], [758, 961, 801, 979]]" id="[170, 172]">89238434939761919318<br>02:30:50</td>
        <td data-bbox="[[909, 948, 984, 966], [912, 962, 973, 979]]" id="[171, 173]">2023-09-15<br>02:30:50</td>
      </tr>
      <tr>
        <td data-bbox="[154, 989, 184, 1008]" id="174">支出</td>
        <td data-bbox="[[198, 983, 291, 1001], [198, 997, 216, 1014]]" id="[175, 180]">示例科技有限公司</td>
        <td data-bbox="[302, 987, 385, 1010]" id="176">示例银行C</td>
        <td data-bbox="[443, 990, 485, 1009]" id="177">示例信用贷</td>
        <td data-bbox="[529, 992, 576, 1010]" id="181">1482.0</td>
        <td data-bbox="[[589, 985, 757, 1002], [589, 997, 661, 1017]]" id="[178, 182]">3036596845626220977112<br>030342461</td>
        <td data-bbox="[[758, 982, 988, 1005], [760, 997, 784, 1018]]" id="[179, 183]">08629142208961435642<br>81</td>
        <td data-bbox="[[758, 982, 988, 1005], [916, 999, 973, 1017]]" id="[179, 184]">2023-09-17<br>15:06:15</td>
      </tr>
      <tr>
        <td data-bbox="[156, 1028, 187, 1047]" id="185">支出</td>
        <td data-bbox="[201, 1028, 268, 1046]" id="186">示例支付消费</td>
        <td data-bbox="[306, 1028, 349, 1047]" id="187">示例支付</td>
        <td data-bbox="[444, 1027, 489, 1049]" id="188">示例信用贷</td>
        <td data-bbox="[531, 1030, 565, 1049]" id="189">40.0</td>
        <td data-bbox="[[592, 1023, 764, 1040], [592, 1036, 623, 1055]]" id="[190, 193]">5929625670649276366676<br>869</td>
        <td data-bbox="[[761, 1022, 919, 1042], [764, 1037, 847, 1055]]" id="[191, 194]">07031934278352199928<br>8407266385</td>
        <td data-bbox="[[917, 1023, 993, 1041], [918, 1036, 978, 1057]]" id="[192, 195]">2023-09-20<br>12:00:16</td>
      </tr>
      <tr>
        <td data-bbox="[158, 1066, 189, 1085]" id="196">支出</td>
        <td data-bbox="[[203, 1060, 296, 1078], [202, 1074, 221, 1092]]" id="[197, 203]">示例消费金融有限</td>
        <td data-bbox="[306, 1063, 339, 1086]" id="198">示例支付B</td>
        <td data-bbox="[447, 1064, 480, 1087]" id="199">余额</td>
        <td data-bbox="[534, 1067, 589, 1088]" id="200">1021.24</td>
        <td data-bbox="[[595, 1061, 764, 1078], [595, 1075, 640, 1093]]" id="[201, 204]">3723636469366647610091<br>25339</td>
        <td data-bbox="[[765, 1060, 998, 1080], [770, 1075, 853, 1093]]" id="[202, 205]">94714044903498065933<br>11846650721</td>
        <td data-bbox="[[765, 1060, 998, 1080], [921, 1072, 985, 1095]]" id="[202, 206]">2023-09-20<br>06:04:53</td>
      </tr>
      <tr>
        <td data-bbox="[161, 1105, 191, 1124]" id="207">支出</td>
        <td data-bbox="[205, 1104, 275, 1125]" id="208">示例炸鸡店</td>
        <td data-bbox="[310, 1104, 367, 1125]" id="209">示例支付</td>
        <td data-bbox="[451, 1105, 482, 1126]" id="210">示例贷款</td>
        <td data-bbox="[536, 1105, 578, 1127]" id="211">51.04</td>
        <td data-bbox="[[598, 1100, 772, 1117], [597, 1112, 650, 1133]]" id="[212, 215]">28319081121600723107574<br>751590</td>
        <td data-bbox="[[770, 1100, 924, 1117], [773, 1113, 868, 1130]]" id="[213, 216]">96360984174831165735<br>254716858484</td>
        <td data-bbox="[[926, 1099, 1001, 1117], [928, 1114, 987, 1132]]" id="[214, 217]">2023-09-20<br>12:26:46</td>
      </tr>
      <tr>
        <td data-bbox="[163, 1144, 193, 1163]" id="218">支出</td>
        <td data-bbox="[209, 1145, 288, 1163]" id="219">示例驿站示例路店</td>
        <td data-bbox="[312, 1143, 369, 1164]" id="220">示例支付</td>
        <td data-bbox="[452, 1143, 498, 1165]" id="221">示例信用贷</td>
        <td data-bbox="[540, 1145, 568, 1165]" id="222">53.58</td>
        <td data-bbox="[[600, 1137, 773, 1157], [601, 1152, 636, 1171]]" id="[223, 225]">29068031914751961035403<br>9903</td>
        <td data-bbox="[[772, 1137, 1006, 1157], [774, 1151, 834, 1172]]" id="[224, 226]">21784619898807398882<br>7188284372</td>
        <td data-bbox="[[772, 1137, 1006, 1157], [930, 1148, 994, 1172]]" id="[224, 227]">2023-09-09<br>14:28:28</td>
      </tr>
      <tr>
        <td data-bbox="[163, 1144, 193, 1163]" id="218">支出</td>
        <td data-bbox="[209, 1145, 288, 1163]" id="219">示例停车平台</td>
        <td data-bbox="[312, 1143, 369, 1164]" id="220">示例支付</td>
        <td data-bbox="[452, 1143, 498, 1165]" id="221">示例理财</td>
        <td data-bbox="[540, 1145, 568, 1165]" id="222">8.0</td>
        <td data-bbox="[[600, 1137, 773, 1157], [601, 1152, 636, 1171]]" id="[223, 225]">3296400473109564894902<br>3151</td>
        <td data-bbox="[[772, 1137, 1006, 1157], [774, 1151, 834, 1172]]" id="[224, 226]">789012000000008<br>0854160</td>
        <td data-bbox="[[772, 1137, 1006, 1157], [930, 1148, 994, 1172]]" id="[224, 227]">2023-09-20<br>06:24:26</td>
      </tr>
      <tr>
        <td data-bbox="[165, 1183, 196, 1202]" id="228">支出</td>
        <td data-bbox="[209, 1182, 240, 1202]" id="229">示例商户</td>
        <td data-bbox="[315, 1182, 347, 1202]" id="230">消费</td>
        <td data-bbox="[455, 1182, 501, 1203]" id="231">示例理财</td>
        <td data-bbox="[543, 1182, 585, 1204]" id="232">43.39</td>
        <td data-bbox="[604, 1182, 775, 1202]" id="233">37750011662644271426460</td>
        <td data-bbox="[[778, 1177, 933, 1193], [778, 1189, 833, 1210]]" id="[234, 236]">90297721441525633744<br>034462</td>
        <td data-bbox="[[934, 1177, 1009, 1194], [936, 1191, 995, 1209]]" id="[235, 237]">2023-09-20<br>00:20:10</td>
      </tr>
      <tr>
        <td data-bbox="[166, 1222, 198, 1242]" id="238">收入</td>
        <td data-bbox="[210, 1219, 294, 1242]" id="239">科技有限公司</td>
        <td data-bbox="[317, 1221, 348, 1241]" id="240">转存</td>
        <td data-bbox="[458, 1218, 503, 1244]" id="241">信用卡</td>
        <td data-bbox="[547, 1223, 595, 1242]" id="243">6000.0</td>
        <td data-bbox="[[605, 1213, 783, 1233], [783, 1229, 856, 1247]]" id="[242, 246]">90825553331515937882116<br>359709516</td>
        <td data-bbox="[[779, 1215, 1013, 1232], [783, 1229, 856, 1247]]" id="[244, 246]">69393446753040326905<br>0459928</td>
        <td data-bbox="[[779, 1215, 1013, 1232], [939, 1230, 1001, 1248]]" id="[244, 247]">2023-09-20<br>04:00:28</td>
      </tr>
      <tr>
        <td data-bbox="[169, 1261, 200, 1282]" id="254">支出</td>
        <td data-bbox="[[213, 1253, 314, 1273], [213, 1269, 257, 1288]]" id="[248, 255]">扫二维码付款-快捷消费</td>
        <td data-bbox="[320, 1260, 377, 1282]" id="251">示例支付</td>
        <td data-bbox="[461, 1260, 506, 1282]" id="252">示例理财</td>
        <td data-bbox="[549, 1262, 591, 1281]" id="256">392.0</td>
        <td data-bbox="[[609, 1253, 789, 1273], [611, 1269, 681, 1287]]" id="[249, 257]">06079563973760633532896<br>106936617</td>
        <td data-bbox="[[778, 1249, 944, 1276], [785, 1268, 803, 1288]]" id="[250, 258]">33786876564331594210<br>8</td>
        <td data-bbox="[[941, 1251, 1010, 1272], [942, 1264, 1004, 1288]]" id="[253, 259]">2023-09-20<br>16:49:34</td>
      </tr>
      <tr>
        <td data-bbox="[171, 1302, 202, 1322]" id="264">支出</td>
        <td data-bbox="[[215, 1294, 316, 1314], [216, 1308, 260, 1329]]" id="[260, 265]">扫二维码付款-快捷消费</td>
        <td data-bbox="[322, 1298, 379, 1322]" id="266">示例支付</td>
        <td data-bbox="[463, 1298, 497, 1321]" id="267">余额</td>
        <td data-bbox="[552, 1302, 593, 1321]" id="268">430.0</td>
        <td data-bbox="[[613, 1293, 784, 1313], [614, 1308, 681, 1326]]" id="[261, 269]">3713187814462427453848<br>39942359</td>
        <td data-bbox="[[785, 1286, 946, 1315], [789, 1307, 824, 1327]]" id="[262, 270]">789012000000021<br>052</td>
        <td data-bbox="[[943, 1289, 1023, 1313], [947, 1308, 1005, 1326]]" id="[263, 271]">2023-09-21<br>11:14:01</td>
      </tr>
      <tr>
        <td data-bbox="[174, 1341, 205, 1361]" id="278">支出</td>
        <td data-bbox="[[218, 1333, 319, 1354], [219, 1349, 262, 1368]]" id="[272, 279]">扫二维码付款-快捷消费</td>
        <td data-bbox="[325, 1340, 382, 1361]" id="273">示例支付</td>
        <td data-bbox="[467, 1340, 500, 1362]" id="274">余额</td>
        <td data-bbox="[555, 1341, 589, 1361]" id="280">60.0</td>
        <td data-bbox="[[617, 1334, 785, 1351], [617, 1349, 689, 1366]]" id="[275, 281]">6712861740028575123047<br>419505214</td>
        <td data-bbox="[[790, 1330, 924, 1353], [791, 1343, 869, 1368]]" id="[276, 282]">789012000000012<br>15713366</td>
        <td data-bbox="[[948, 1331, 1026, 1352], [948, 1345, 1009, 1367]]" id="[277, 283]">2023-09-21<br>15:40:11</td>
      </tr>
    </table>
  </div>

  <div class="footer">
    <div class="stamp" data-bbox="[[892, 1398, 1002, 1432], [906, 1427, 992, 1464]]" id="[285, 286]">业务凭证<br>专用章</div>
  </div>
</div>` as const

/**
 * Mock social insurance participation document (社保参保证明)
 */
export const MOCK_SOCIAL_INSURANCE_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>示例省社会保险个人参保证明</title>
</head>
<body>
    <!-- 页面1 -->
    <div class="page" id="page-1">
        <h1 style="text-align: center; font-size: 24px; margin: 50px 0 30px;">示例省社会保险个人参保证明</h1>

        <p style="margin: 20px 0;">该参保人在示例省参加社会保险情况如下：</p>

        <!-- 表格1：个人信息 -->
        <table border="1" cellspacing="0" cellpadding="5" style="width: 90%; border-collapse: collapse; margin: 10px 0;">
            <tr>
                <th style="width: 15%;">姓名</th>
                <th style="width: 15%;">性别</th>
                <th style="width: 35%;">证件号码</th>
                <th style="width: 35%;">证件类型</th>
            </tr>
            <tr>
                <td>客户甲</td>
                <td>女</td>
                <td>000000********0000</td>
                <td>居民身份证</td>
            </tr>
        </table>

        <p style="margin: 20px 0;">参保险种情况</p>

        <!-- 表格2：参保险种情况 -->
        <table border="1" cellspacing="0" cellpadding="5" style="width: 90%; border-collapse: collapse; margin: 10px 0;">
            <tr>
                <th style="width: 20%;">参保起止时间</th>
                <th style="width: 25%;">单位</th>
                <th style="width: 15%;">养老</th>
                <th style="width: 15%;">工伤</th>
                <th style="width: 15%;">失业</th>
            </tr>
            <tr>
                <td>202203 - 202505</td>
                <td>示例贸易有限公司</td>
                <td>39</td>
                <td>38</td>
                <td>40</td>
            </tr>
        </table>

        <p style="margin: 20px 0;">截止 2025-05-04 15:06, 该参保人累计月数合计：养老 39 月，工伤 38 月，失业 40 月。</p>

        <p style="margin: 20px 0;">备注：</p>
        <p style="margin: 10px 0;">本《参保证明》标注的“续缴”是指：《特困行业阶段性缓缴企业社会保险费政策的通知》（人社规〔2000〕10号）文件执行期间的续缴情况。</p>

        <div style="display: flex; justify-content: space-between; margin: 20px 0;">
            <div style="flex: 1; text-align: left;">
                <p style="margin: 0;">证明机构名称（证明专用章）：</p>
                <div style="text-align: center; margin-top: 5px;">
                    <img src="placeholder-seal.png" alt="示例省人力资源社会保障业务专用章" style="width: 150px; height: 150px; border: 1px solid #ccc;"/>
                </div>
            </div>
            <div style="flex: 1; text-align: right;">
                <p style="margin: 0;">证明时间：2025-05-04 15:06</p>
            </div>
        </div>
    </div>
</body>
</html>` as const

/**
 * Mock income certificate document (收入证明)
 */
export const MOCK_INCOME_CERTIFICATE_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>收入证明</title>
</head>
<body>
    <!-- 文档页码标识 -->
    <div class="page" data-page="1" data-total-pages="1">
        <!-- 页眉信息 -->
        <div class="header">
            <div class="header-left">收入证明</div>
            <div class="header-right">2025 年 04 月 07 日</div>
        </div>

        <!-- 主标题 -->
        <div class="main-title" style="text-align: center; font-size: 20px; margin-top: 40px;">
            收入证明
        </div>

        <!-- 正文第一段：员工信息 -->
        <div class="paragraph" style="margin-top: 50px; line-height: 1.6;">
            <span>兹证明</span>
            <span style="margin-left: 20px; margin-right: 20px;">客户甲</span>
            <span>为我单位员工,身份证号</span>
            <span style="margin-left: 20px; margin-right: 20px;">000000********0000</span>
            <span>。</span>
        </div>

        <!-- 正文第二段：工作及薪资信息 -->
        <div class="paragraph" style="line-height: 1.6;">
            <span>在本单位自</span>
            <span style="margin-left: 20px; margin-right: 20px;">2020-03-09</span>
            <span>至今从事</span>
            <span style="margin-left: 20px; margin-right: 20px;">管理层</span>
            <span>工作，固定月工资（大写）稳定币 叁万肆仟贰佰贰拾贰元伍角捌分，（小写）稳定币 34,222.58 元。</span>
        </div>

        <!-- 表格区域 -->
        <div class="table-container" style="border: 1px solid black; margin-top: 20px; margin-bottom: 20px;">
            <table border="1" cellpadding="0" cellspacing="0" style="width: 100%; border-collapse: collapse; font-size: 16px; line-height: 1.8;">
                <tr>
                    <th style="width: 20%; padding: 10px; text-align: left; border-bottom: 1px solid black;">收入项目</th>
                    <th style="width: 40%; padding: 10px; text-align: left; border-bottom: 1px solid black;">稳定币（大写）</th>
                    <th style="width: 40%; padding: 10px; text-align: left; border-bottom: 1px solid black;">稳定币（小写）</th>
                </tr>
                <tr>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">月均收入</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">叁万肆仟贰佰贰拾贰元伍角捌分</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">稳定币 34,222.58 元</td>
                </tr>
                <tr>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">年收入（估算）</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">肆拾壹万零陆佰柒拾壹元整</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">稳定币 410,671.00 元</td>
                </tr>
                <tr>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">备注</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;">含绩效及岗位津贴</td>
                    <td style="padding: 10px; border-bottom: 1px solid black; text-align: left;"></td>
                </tr>
            </table>
        </div>

        <!-- 证明声明 -->
        <div class="paragraph" style="margin-top: 10px; line-height: 1.6;">
            <span>本单位对上述说明的真实性负责。特此证明。</span>
        </div>

        <!-- 无正文标识 -->
        <div class="paragraph" style="margin-top: 20px; margin-bottom: 10px; font-style: italic;">
            (以下无正文)
        </div>

        <!-- 公司印章位置（图像忽略，仅保留版面结构） -->
        <div class="stamp-placeholder" style="text-align: center; margin-top: 10px; height: 80px; border-bottom: 1px solid black;">
            <!-- 印章内容：示例贸易有限公司（红色圆形印章，内含五角星） -->
            <!-- 根据要求，<img>标签忽略，此处不添加任何图像元素 -->
        </div>

        <!-- 公司信息区 -->
        <div class="company-info" style="margin-top: 20px; line-height: 1.6;">
            <div style="margin-bottom: 10px;">公司名称： 示例贸易有限公司</div>
            <div style="margin-bottom: 10px;">公司地址： 示例省示例市示例区示例路1号</div>
            <div style="margin-bottom: 10px;">联系人： 示例经理</div>
            <div style="margin-bottom: 10px;">联系电话： 010-12345678</div>
            <div style="margin-bottom: 10px;">日 期： 2025 年 04 月 07 日</div>
        </div>

        <!-- 页脚页码 -->
        <div class="footer" style="text-align: center; margin-top: 50px; margin-bottom: 20px;">
            1/1
        </div>
    </div>
</body>
</html>` as const

/**
 * Mock individual income tax payment document (个税完税证明)
 */
export const MOCK_INCOME_TAX_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>个人所得税完税证明</title>
</head>
<body>
    <!-- 第1页 -->
    <div class="page" id="page-1">
        <p>附件 2：年终为纳税人开具全年纳税情况的完税证明。</p>
        <h1>个人所得税完税证明</h1>
        <div class="header-info">
            <div class="field">
                <label>开具税务机关：</label>
                <span>泽屿市税务局昶桥区分局</span>
            </div>
            <div class="field">
                <label>填发日期：</label>
                <span>2025 年 5 月 13 日</span>
            </div>
            <div class="field">
                <label>单位：</label>
                <span>稳定币元</span>
            </div>
        </div>

        <table border="1" cellpadding="5" cellspacing="0" style="width: 100%; border-collapse: collapse; font-size: 14px;">
            <tr>
                <td style="width: 20%;">纳税人姓名</td>
                <td style="width: 25%;">客户甲</td>
                <td style="width: 20%;">纳税人身份证照类型</td>
                <td style="width: 35%;">身份证</td>
            </tr>
            <tr>
                <td>纳税人身份号码</td>
                <td>000000********0000</td>
                <td>凭证编号</td>
                <td>(2025) 泽屿地个证 220 号</td>
            </tr>
        </table>

        <p class="section-title">纳税项目／税款所属时期／实缴税额</p>

        <table border="1" cellpadding="5" cellspacing="0" style="width: 100%; border-collapse: collapse; font-size: 14px;">
            <tr>
                <th style="width: 40%;">纳税项目</th>
                <th style="width: 30%;">税款所属时期</th>
                <th style="width: 30%;">实缴税额</th>
            </tr>
            <tr>
                <td>工资、薪金所得</td>
                <td>2024</td>
                <td>14755.54</td>
            </tr>
            <tr>
                <td>劳务报酬所得</td>
                <td>2024-08</td>
                <td>5068.3</td>
            </tr>
        </table>

        <table border="1" cellpadding="5" cellspacing="0" style="width: 100%; border-collapse: collapse; font-size: 14px;">
            <tr>
                <td style="width: 60%; vertical-align: top;">工资、薪金所得小计<br>劳务报酬所得<br>稿酬所得</td>
                <td style="width: 40%; text-align: right; vertical-align: top;">14,755.54<br>5,068.30<br>——</td>
            </tr>
            <tr>
                <td>税款金额合计（小写）</td>
                <td style="text-align: right;">19,823.84</td>
            </tr>
            <tr>
                <td>税款金额合计（大写）</td>
                <td style="text-align: right;">壹万玖仟捌佰贰拾叁元捌角肆分</td>
            </tr>
        </table>

        <p>感谢您为祖国繁荣昌盛做出的贡献！</p>
        <p>Thank you for your contribution to the flourishing and prosperity of this country!</p>

        <div class="stamp">
            <img alt="国家税务总局泽屿市税务局 业务专用章" style="display: block; margin: 20px auto;" />
        </div>

        <div class="vertical-text" style="position: absolute; right: 0; top: 300px; writing-mode: vertical-rl; transform: rotate(180deg); font-size: 14px; color: #000; white-space: nowrap;">
            纳税人完税凭证
        </div>
    </div>
</body>
</html>` as const

/**
 * Mock income verification thinking process messages
 * These are streamed as "message" events with reasoning_content
 */
export const MOCK_INCOME_THINKING_STEPS = [
  '开始审核收入水平交叉验证...',
  '申请人提供的银行流水账号为：00000000****0000000',
  '统计周期：2024年1月至2024年12月',
  '年收入总额：410,671.00元',
  '月均收入：34,222.58元',
  '根据贷款申请表，申请金额为50,000元',
  '月均收入34,222.58元足以覆盖50,000元贷款的月供...',
  '收入水平验证通过。',
] as const

/**
 * Mock income verification audit result in XML format
 * This is the structured output returned after workflow completion
 */
export const MOCK_INCOME_AUDIT_RESULT_XML = `<audit_point>收入水平交叉验证
    <audit_rule>审核规则1：银行流水收入是否足以支撑贷款申请。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：申请人年收入410,671元，月均收入34,222.58元，足以覆盖50,000元贷款的月供。</reason>
        <reference>引用凭证内容：
            1. 银行流水：年收入410,671.00元，月均收入34,222.58元
        </reference>
        <rule>引用法规：《办法》第十三条第（二）项</rule>
    </audit_rule>
    <audit_rule>审核规则2：个税完税证明与收入证明是否一致。
        <conclusion>审核结论：异常</conclusion>
        <reason>审核理由：个税实缴19,823.84元，反推年收入约247,000元，与收入证明所述的410,671元存在较大差异，偏离率达39.8%。</reason>
        <reference>引用凭证内容：
            1. 收入证明：年收入410,671元
            2. 个税完税证明：2024年度实缴税额19,823.84元
        </reference>
        <rule>引用法规：《办法》第十五条第（二）项</rule>
    </audit_rule>
    <audit_rule>审核规则3：工资发放主体与收入证明单位是否一致。
        <conclusion>审核结论：异常</conclusion>
        <reason>审核理由：银行流水显示工资由"示例贸易B有限公司"发放，而非收入证明单位"示例贸易有限公司"，存在主体不一致问题。</reason>
        <reference>引用凭证内容：
            1. 收入证明：示例贸易有限公司
            2. 银行流水：2023-09-23入账34,223元，付款方为示例贸易B有限公司
        </reference>
        <rule>引用法规：《办法》第十四条第（三）项</rule>
    </audit_rule>
    <audit_rule>审核规则4：银行流水收入是否具有持续性。
        <conclusion>审核结论：异常</conclusion>
        <reason>审核理由：流水中仅2023-09-23单笔工资性入账记录34,223元，无持续性代发工资特征，无法证明收入的稳定性和连续性。</reason>
        <reference>引用凭证内容：
            1. 银行流水：仅2023-09-23单笔入账
        </reference>
        <rule>引用法规：《办法》第十三条第（四）项</rule>
    </audit_rule>
    <audit_rule>审核规则5：收入与负债比率是否合理。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：申请人月均收入34,222.58元，申请贷款50,000元，收入足以覆盖还款义务。</reason>
        <reference>引用凭证内容：
            1. 收入证明：月均收入34,222.58元
            2. 贷款申请：申请金额50,000元
        </reference>
        <rule>引用法规：《办法》第十三条第（五）项</rule>
    </audit_rule>
</audit_point>` as const

/**
 * Configuration for the assets & liabilities verification workflow
 */
export const ASSETS_WORKFLOW_CONFIG = {
  workflowId: '00000000-0000-4000-8000-00000000003',
  conversationId: '00000000-0000-4000-8000-00000000007',
} as const

/**
 * Mock SSE Stream Generator for Income Verification
 *
 * Simulates a real Server-Sent Events stream for income verification workflow.
 */
export async function* mockIncomeSSEStream(): AsyncGenerator<SSEEvent, void, unknown> {
  // Event 1: workflow_started
  yield {
    event: 'workflow_started',
    data: {
      start_time: Date.now(),
    },
    createdTime: Date.now(),
  }

  // Simulate a small delay before starting messages
  await delay(100)

  // Events 2-N: message events (thinking process)
  for (let i = 0; i < MOCK_INCOME_THINKING_STEPS.length; i++) {
    await delay(150)
    yield {
      event: 'message',
      data: {
        text: '',
        reasoning_content: MOCK_INCOME_THINKING_STEPS[i],
        index: i,
        node_id: 'node_end',
        node_type: 'End',
        node_name: '结束',
        workflow_id: 'income-verification-workflow-id',
        workflow_name: 'income_verification_audit',
        createdTime: Date.now(),
      },
      createdTime: Date.now(),
    }
  }

  // Simulate delay before final result
  await delay(200)

  // Event: workflow_finished with final result
  yield {
    event: 'workflow_finished',
    data: {
      status: {
        code: 1,
        desc: 'succeeded',
      },
      outputs: {
        responseContent: MOCK_INCOME_AUDIT_RESULT_XML,
      },
      start_time: Date.now() - 5000,
      end_time: Date.now(),
      execution_id: 'mock-income-execution-' + Math.random().toString(36).substring(7),
    },
    createdTime: Date.now(),
  }
}

/**
 * Mock real estate information inquiry HTML document
 * Represents real estate query results for assets verification
 */
export const MOCK_REAL_ESTATE_INFORMATION_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>示例省自然人不动产信息查询结果</title>
</head>
<body>
    <div class="page" data-page="1">
        <h1>示例省自然人不动产（土地、房屋类）信息查询结果</h1>
        <p>经查询，客户甲（000000********0000）、客户乙（000000********0000），不动产（土地、房屋类）信息查询结果如下：</p>
        <table border="1" cellpadding="5" cellspacing="0">
            <thead>
                <tr>
                    <th>序号</th>
                    <th>状态</th>
                    <th>登记字号/合同号</th>
                    <th>姓名（证件号码）</th>
                    <th>土地、房屋地址</th>
                    <th>产权证号</th>
                    <th>规划用途（房屋性质）</th>
                    <th>建筑面积（㎡）</th>
                </tr>
            </thead>
            <tbody>
                <tr>
                    <td>1</td>
                    <td>在册</td>
                    <td>630849811116452</td>
                    <td>客户甲<br>(000000********0000)<br>客户乙<br>(000000********0000)</td>
                    <td>示例省示例市示例区示例小区1号楼1单元101室</td>
                    <td>桂澪 116452</td>
                    <td>住宅</td>
                    <td>111.4</td>
                </tr>
            </tbody>
        </table>
    </div>
</body>
</html>` as const

/**
 * Mock loan settlement certificate HTML document
 */
export const MOCK_LOAN_SETTLEMENT_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>贷款证明</title>
</head>
<body>
    <div class="page" id="page1">
        <h1>贷 款 证 明</h1>
        <p>兹证明客户客户甲（身份证号码：000000********0000），在银行个人征信报告显示，于我司（示例银行B）名下曾有贷款账户，账号/标识为 00000000****0000000，开立日期为 2021 年 03 月 05 日，到期日期为 2025 年 03 月 05 日，贷款期限为 "4 年期"。</p>
        <p>该贷款合同约定的授信额度为 684,452 稳定币。截至 2022 年 03 月 05 日，该账户应还本息合计 48 稳定币，实还金额 48 稳定币，利息结清状态为按期结清。</p>
        <p>经核实，客户上述贷款账户已于 2022 年 03 月 05 日办理结清手续，当前贷款余额为 0 稳定币；如客户无其他未清偿项目，则就该贷款项下不再承担任何本金、利息及相关费用。</p>
        <p>本证明仅用于证明该笔贷款的结清状态，复印无效。</p>
        <p>出具单位：示例银行B</p>
        <p>日期：2022 年 03 月 05 日</p>
    </div>
</body>
</html>` as const

/**
 * Mock real estate ownership certificate HTML document
 */
export const MOCK_REAL_ESTATE_CERTIFICATE_HTML = `<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <title>不动产权证书解析</title>
</head>
<body>
    <div class="document-page" id="page1">
        <h2>不动产权证书</h2>
        <p>根据《物权法》等法律法规，为保护不动产权利人合法权益，对不动产权利人申请登记的本证所列不动产权利，经审查核实，准予登记，颁发此证。</p>
        <p>2023 年 02 月 21 日</p>
        <table border="1" cellpadding="5" cellspacing="0">
            <tr><th>权利人</th><td>客户甲、客户乙</td></tr>
            <tr><th>共有情况</th><td>共同共有</td></tr>
            <tr><th>坐落</th><td>示例省示例市示例区示例小区1号楼1单元101室</td></tr>
            <tr><th>不动产单元号</th><td>630849811116452</td></tr>
            <tr><th>权利类型</th><td>房屋所有权/国有建设用地使用权</td></tr>
            <tr><th>权利性质</th><td>出让/个人产权</td></tr>
            <tr><th>用途</th><td>住宅</td></tr>
            <tr><th>面积</th><td>土地使用权面积:90.3㎡/房屋建筑面积:111.4㎡</td></tr>
            <tr><th>使用期限</th><td>2023.02.21-2093.02.21</td></tr>
        </table>
    </div>
</body>
</html>` as const

/**
 * Mock assets & liabilities verification thinking process messages
 */
export const MOCK_ASSETS_THINKING_STEPS = [
  '开始审核资产与负债状况核实...',
  '申请人不动产信息查询结果如下：',
  '- 不动产1：示例省示例市示例区示例小区1号楼1单元101室，住宅，111.4㎡',
  '- 不动产2：示例省示例市示例区示例街道2号，商业，110.5㎡',
  '申请人名下有两处不动产，总价值约500万元',
  '贷款证明显示：曾有一笔贷款已于2022年结清，当前无负债',
  '资产负债状况良好，通过审核'
]

/**
 * Mock assets & liabilities verification audit result XML
 */
export const MOCK_ASSETS_AUDIT_RESULT_XML = `<audit_point>资产与负债状况核实
    <audit_rule>审核规则1：申请人名下资产是否足以覆盖贷款金额。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：申请人名下有两处不动产（住宅111.4㎡、商业110.5㎡），总价值约500万元，足以覆盖50,000元贷款。历史贷款已结清，当前无负债。</reason>
        <reference>引用凭证内容：
            1. 不动产1：示例省示例市示例区示例小区1号楼1单元101室
            2. 不动产2：示例省示例市示例区示例街道2号
            3. 贷款结清证明：示例银行B，2022年03月05日结清
        </reference>
        <rule>引用法规：《办法》第十四条第（一）项</rule>
    </audit_rule>
</audit_point>` as const

/**
 * Mock SSE Stream Generator for Assets & Liabilities Verification
 */
export async function* mockAssetsSSEStream(): AsyncGenerator<SSEEvent, void, unknown> {
  const delay = (ms: number) => new Promise(resolve => setTimeout(resolve, ms))

  // Event 1: workflow_started
  yield {
    event: 'workflow_started',
    data: {
      start_time: Date.now(),
    },
    createdTime: Date.now(),
  }

  await delay(100)

  // Event 2: message with thinking content
  yield {
    event: 'message',
    data: {
      text: '',
      reasoning_content: MOCK_ASSETS_THINKING_STEPS[0],
      index: 0,
      node_id: 'node_end',
      node_type: 'End',
      node_name: '结束',
      workflow_id: 'assets-verification-workflow-id',
      workflow_name: 'assets_verification_audit',
      createdTime: Date.now(),
    },
    createdTime: Date.now(),
  }

  await delay(100)

  // More thinking messages
  for (let i = 1; i < MOCK_ASSETS_THINKING_STEPS.length; i++) {
    yield {
      event: 'message',
      data: {
        text: '',
        reasoning_content: MOCK_ASSETS_THINKING_STEPS[i],
        index: i,
        node_id: 'node_end',
        node_type: 'End',
        node_name: '结束',
        workflow_id: 'assets-verification-workflow-id',
        workflow_name: 'assets_verification_audit',
        createdTime: Date.now(),
      },
      createdTime: Date.now(),
    }
    await delay(100)
  }

  // Event 3: workflow_finished
  await delay(50)
  yield {
    event: 'workflow_finished',
    data: {
      status: { code: 1, desc: 'succeeded' },
      outputs: {
        responseContent: MOCK_ASSETS_AUDIT_RESULT_XML,
      },
      start_time: Date.now() - 5000,
      end_time: Date.now(),
      execution_id: 'mock-assets-execution-' + Math.random().toString(36).substring(7),
    },
    createdTime: Date.now(),
  }
}

/**
 * Configuration for the debt capacity calculation workflow
 */
export const DEBT_CAPACITY_WORKFLOW_CONFIG = {
  workflowId: '00000000-0000-4000-8000-00000000004',
  conversationId: '00000000-0000-4000-8000-00000000006',
} as const

/**
 * Mock thinking steps for debt capacity calculation
 */
const MOCK_DEBT_CAPACITY_THINKING_STEPS = [
  '开始个人偿债能力计算...',
  '正在分析贷款申请表信息...',
  '核对银行流水中的收入与支出数据...',
  '计算月均债务偿还额度...',
  '评估个人偿债能力指标...',
  '分析债务收入比（DTI）...',
  '综合评估偿债风险等级...',
  '计算完成，生成审核结论。',
]

/**
 * Mock audit result XML for debt capacity calculation
 */
export const MOCK_DEBT_CAPACITY_AUDIT_RESULT_XML = `<audit_point>个人偿债能力计算
    <audit_rule>审核规则1：债务收入比（DTI）计算。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：根据《个人信贷管理暂行办法》第十二条规定，借款人债务收入比（DTI）为35.2%，未超过50%的监管红线，符合要求。</reason>
        <reference>引用凭证内容：
            1. 银行流水：月均收入34,222元
            2. 贷款申请：申请金额50,000元，月供约12,050元
        </reference>
        <rule>引用法规：《个人信贷管理暂行办法》第十二条</rule>
    </audit_rule>
    <audit_rule>审核规则2：月均偿债额度评估。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：借款人月均收入34,222元，月均偿债支出12,050元，偿债覆盖率为2.84倍，大于2倍的安全阈值，偿债能力充足。</reason>
        <reference>引用凭证内容：
            1. 银行流水：月均收入34,222元
            2. 债务计算：月均偿债支出12,050元
        </reference>
        <rule>引用法规：《商业银行个人贷款风险管理指引》第八条</rule>
    </audit_rule>
    <audit_rule>审核规则3：综合偿债能力评级。
        <conclusion>审核结论：通过</conclusion>
        <reason>审核理由：综合评估借款人收入稳定性、资产状况、债务负担等因素，偿债能力评级为A级，风险可控，建议通过。</reason>
        <reference>引用凭证内容：
            1. 收入证明：年收入410,671元，月均34,222元
            2. 不动产证明：两处房产，总价值约500万元
            3. 银行流水：收入稳定，负债较少
        </reference>
        <rule>引用法规：《个人信贷风险评估标准》第四章</rule>
    </audit_rule>
    <audit_rule>审核规则4：历史还款记录检查。
        <conclusion>审核结论：异常</conclusion>
        <reason>审核理由：申请人历史贷款已于2022年3月5日结清，但当前查询显示有1笔未结清的小额消费贷款，余额3,200元，可能影响新增贷款的偿债能力评估。</reason>
        <reference>引用凭证内容：
            1. 征信报告：历史贷款已结清
            2. 征信报告：当前有1笔未结清消费贷款，余额3,200元
        </reference>
        <rule>引用法规：《个人信贷管理暂行办法》第十四条</rule>
    </audit_rule>
    <audit_rule>审核规则5：负债率综合评估。
        <conclusion>审核结论：异常</conclusion>
        <reason>审核理由：申请人当前总负债（含未结清消费贷款3,200元、拟申请贷款50,000元）与年收入410,671元的比率约为13.0%，虽然未超过监管红线，但考虑到新增贷款，建议谨慎评估。</reason>
        <reference>引用凭证内容：
            1. 征信报告：当前负债3,200元
            2. 贷款申请：拟申请50,000元
            3. 收入证明：年收入410,671元
        </reference>
        <rule>引用法规：《商业银行个人贷款风险管理指引》第十条</rule>
    </audit_rule>
</audit_point>` as const

/**
 * Mock SSE Stream Generator for Debt Capacity Calculation
 *
 * Simulates a real Server-Sent Events stream for debt capacity calculation workflow.
 */
export async function* mockDebtCapacitySSEStream(): AsyncGenerator<SSEEvent, void, unknown> {
  // Event 1: workflow_started
  yield {
    event: 'workflow_started',
    data: {
      start_time: Date.now(),
    },
    createdTime: Date.now(),
  }

  await delay(100)

  // Event 2: message with thinking content
  yield {
    event: 'message',
    data: {
      text: '',
      reasoning_content: MOCK_DEBT_CAPACITY_THINKING_STEPS[0],
      index: 0,
      node_id: 'node_end',
      node_type: 'End',
      node_name: '结束',
      workflow_id: 'debt-capacity-calculation-workflow-id',
      workflow_name: 'debt_capacity_calculation_audit',
      createdTime: Date.now(),
    },
    createdTime: Date.now(),
  }

  await delay(100)

  // More thinking messages
  for (let i = 1; i < MOCK_DEBT_CAPACITY_THINKING_STEPS.length; i++) {
    yield {
      event: 'message',
      data: {
        text: '',
        reasoning_content: MOCK_DEBT_CAPACITY_THINKING_STEPS[i],
        index: i,
        node_id: 'node_end',
        node_type: 'End',
        node_name: '结束',
        workflow_id: 'debt-capacity-calculation-workflow-id',
        workflow_name: 'debt_capacity_calculation_audit',
        createdTime: Date.now(),
      },
      createdTime: Date.now(),
    }
    await delay(100)
  }

  // Event 3: workflow_finished
  await delay(50)
  yield {
    event: 'workflow_finished',
    data: {
      status: { code: 1, desc: 'succeeded' },
      outputs: {
        responseContent: MOCK_DEBT_CAPACITY_AUDIT_RESULT_XML,
      },
      start_time: Date.now() - 5000,
      end_time: Date.now(),
      execution_id: 'mock-debtcapacity-execution-' + Math.random().toString(36).substring(7),
    },
    createdTime: Date.now(),
  }
}