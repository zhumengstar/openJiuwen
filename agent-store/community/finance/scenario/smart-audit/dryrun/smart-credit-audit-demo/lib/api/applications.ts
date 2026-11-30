import type {
  Application,
  ApplicationStatus,
  ApplicationListParams,
  ApplicationListResponse,
} from '@/types/application';

/**
 * Demo data: 10 application records - 严格匹配测试规范
 * 基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md 第8章
 */
const DEMO_APPLICATIONS: Application[] = [
  // 第1行：客户甲（高亮行）⭐
  {
    applicationNumber: 'CR0000000002',
    applicantName: '客户甲',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 50000,
    currentStage: '材料录入审核',
    status: '待审核',
    submitTime: '2026-01-26T09:32:00',
    currentHandler: 'MJU',
    isHighlight: true,
  },
  // 第2行：客户戊
  {
    applicationNumber: 'CR0000000003',
    applicantName: '客户戊',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 80000,
    currentStage: '信贷业务审批',
    status: '审批中',
    submitTime: '2026-01-26T09:15:00',
    currentHandler: 'YHN',
    isHighlight: false,
  },
  // 第3行：客户寅
  {
    applicationNumber: 'CR0000000012',
    applicantName: '客户寅',
    applicantIdNumber: '000000********0000',
    loanType: '企业信贷',
    applicationAmount: 500000,
    currentStage: '材料录入审核',
    status: '待审核',
    submitTime: '2026-01-26T08:47:00',
    currentHandler: 'RFV',
    isHighlight: false,
  },
  // 第4行：客户辛
  {
    applicationNumber: 'CR0000000013',
    applicantName: '客户辛',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 30000,
    currentStage: '材料上传录入',
    status: '待补件',
    submitTime: '2026-01-25T17:22:00',
    currentHandler: 'MJU',
    isHighlight: false,
  },
  // 第5行：QRS
  {
    applicationNumber: 'CR0000000014',
    applicantName: 'QRS',
    applicantIdNumber: '000000********0000',
    loanType: '企业信贷',
    applicationAmount: 800000,
    currentStage: '信贷业务审批',
    status: '待审核',
    submitTime: '2026-01-25T16:08:00',
    currentHandler: 'YHN',
    isHighlight: false,
  },
  // 第6行：客户丁
  {
    applicationNumber: 'CR0000000015',
    applicantName: '客户丁',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 45000,
    currentStage: '信贷业务审批',
    status: '已批准',
    submitTime: '2026-01-25T14:33:00',
    currentHandler: 'YHN',
    isHighlight: false,
  },
  // 第7行：WXY
  {
    applicationNumber: 'CR0000000016',
    applicantName: 'WXY',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 60000,
    currentStage: '材料上传录入',
    status: '待补件',
    submitTime: '2026-01-25T11:20:00',
    currentHandler: 'MJU',
    isHighlight: false,
  },
  // 第8行：ZAB
  {
    applicationNumber: 'CR0000000017',
    applicantName: 'ZAB',
    applicantIdNumber: '000000********0000',
    loanType: '企业信贷',
    applicationAmount: 350000,
    currentStage: '材料上传录入',
    status: '录入中',
    submitTime: '2026-01-25T10:45:00',
    currentHandler: 'MJU',
    isHighlight: false,
  },
  // 第9行：CDE
  {
    applicationNumber: 'CR0000000018',
    applicantName: 'CDE',
    applicantIdNumber: '000000********0000',
    loanType: '个人信用贷',
    applicationAmount: 100000,
    currentStage: '信贷业务审批',
    status: '已批准',
    submitTime: '2026-01-24T16:58:00',
    currentHandler: 'YHN',
    isHighlight: false,
  },
  // 第10行：客户亥
  {
    applicationNumber: 'CR0000000019',
    applicantName: '客户亥',
    applicantIdNumber: '000000********0000',
    loanType: '企业信贷',
    applicationAmount: 680000,
    currentStage: '材料录入审核',
    status: '审批中',
    submitTime: '2026-01-24T15:12:00',
    currentHandler: 'RFV',
    isHighlight: false,
  },
];

/**
 * Get application list with filtering, search, and pagination
 */
export async function getApplicationList(
  params: ApplicationListParams = {}
): Promise<ApplicationListResponse> {
  const {
    status,
    search,
    page = 1,
    pageSize = 10,
  } = params;

  // Filter by status
  let filtered = DEMO_APPLICATIONS;
  if (status) {
    filtered = filtered.filter(app => app.status === status);
  }

  // Search by applicant name or application number (case-insensitive)
  if (search) {
    const searchLower = search.toLowerCase();
    filtered = filtered.filter(
      app =>
        app.applicantName.toLowerCase().includes(searchLower) ||
        app.applicationNumber.toLowerCase().includes(searchLower)
    );
  }

  // Calculate pagination
  const total = filtered.length;
  const totalPages = Math.ceil(total / pageSize);
  const start = (page - 1) * pageSize;
  const end = start + pageSize;
  const data = filtered.slice(start, end);

  // Simulate async API call
  await new Promise(resolve => setTimeout(resolve, 100));

  return {
    data,
    total,
    page,
    pageSize,
    totalPages,
  };
}

/**
 * Get application by application number
 */
export async function getApplicationByNumber(
  applicationNumber: string
): Promise<Application | null> {
  const application = DEMO_APPLICATIONS.find(
    app => app.applicationNumber === applicationNumber
  );

  // Simulate async API call
  await new Promise(resolve => setTimeout(resolve, 50));

  return application || null;
}

/**
 * Update application status (Demo: simulated)
 */
export async function updateApplicationStatus(
  applicationNumber: string,
  status: ApplicationStatus,
  handler?: string
): Promise<void> {
  // Demo: simulate updating application status
  await new Promise(resolve => setTimeout(resolve, 200));

  // Update in-memory data
  const application = DEMO_APPLICATIONS.find(
    app => app.applicationNumber === applicationNumber
  );

  if (application) {
    application.status = status;
    if (handler) {
      application.currentHandler = handler;
    }
  }

  console.log('Demo: Updated application status', {
    applicationNumber,
    status,
    handler,
    timestamp: new Date().toISOString(),
  });
}
