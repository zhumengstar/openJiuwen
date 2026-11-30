import { ApplicationSummary as ApplicationSummaryType } from '@/types/credit-approval'

interface ApplicationSummaryProps {
  data: ApplicationSummaryType
}

export function ApplicationSummary({ data }: ApplicationSummaryProps) {
  return (
    <div
      className="bg-white border border-gray-200 rounded-lg p-6 mb-6"
      data-testid="application-summary"
    >
      <h2 className="text-lg font-semibold text-gray-900 mb-4">📄 申请信息</h2>

      <div className="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-4 gap-6">
        <div>
          <div className="text-sm text-gray-500 mb-1">申请人</div>
          <div className="text-base font-medium text-gray-900">{data.applicantName}</div>
        </div>

        <div>
          <div className="text-sm text-gray-500 mb-1">证件号码</div>
          <div className="text-base font-medium text-gray-900">{data.applicantIdNumber}</div>
        </div>

        <div>
          <div className="text-sm text-gray-500 mb-1">申请金额</div>
          <div className="text-lg font-semibold text-blue-600">
            {data.applicationAmount.toLocaleString()}元
          </div>
        </div>

        <div>
          <div className="text-sm text-gray-500 mb-1">申请期限</div>
          <div className="text-base font-medium text-gray-900">{data.applicationTerm}个月</div>
        </div>

        <div>
          <div className="text-sm text-gray-500 mb-1">贷款用途</div>
          <div className="text-base font-medium text-gray-900">{data.loanPurpose}</div>
        </div>

        <div>
          <div className="text-sm text-gray-500 mb-1">申请日期</div>
          <div className="text-base font-medium text-gray-900">{data.applicationDate}</div>
        </div>
      </div>
    </div>
  )
}
