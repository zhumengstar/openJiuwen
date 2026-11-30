/**
 * Application status types
 */
export type ApplicationStatus =
  | '待审核'
  | '审批中'
  | '待补件'
  | '已批准'
  | '录入中'
  | '材料待补件'
  | '材料审核中'
  | '材料已通过'
  | '业务审批中'
  | '审批已通过'
  | '审批已拒绝'
  | '已放款'
  | '已关闭';

/**
 * Loan types
 */
export type LoanType = '个人信用贷' | '企业信贷';

/**
 * Application record
 */
export interface Application {
  applicationNumber: string;
  applicantName: string;
  applicantIdNumber: string;
  loanType: LoanType;
  applicationAmount: number;
  currentStage?: string;
  status: ApplicationStatus;
  submitTime: string;
  currentHandler?: string;
  isHighlight?: boolean;
  loanPurpose?: string;
}

/**
 * Application list query parameters
 */
export interface ApplicationListParams {
  status?: ApplicationStatus;
  search?: string;
  page?: number;
  pageSize?: number;
}

/**
 * Application list response
 */
export interface ApplicationListResponse {
  data: Application[];
  total: number;
  page: number;
  pageSize: number;
  totalPages: number;
}
