interface ApplicantInfo {
  applicantName: string
  idNumber: string
  phone: string
  loanType: string
  amount: number
  term: number
  monthlyIncome: number
  purpose: string
  employer: string
}

interface ApplicantInfoCardProps {
  applicant: ApplicantInfo
}

/**
 * 申请人信息内容
 *
 * 三列网格展示9个字段
 */
export function ApplicantInfoCard({ applicant }: ApplicantInfoCardProps) {
  const fields = [
    { label: '申请人', value: applicant.applicantName },
    { label: '证件号', value: applicant.idNumber },
    { label: '手机', value: applicant.phone },
    { label: '贷款类型', value: applicant.loanType },
    { label: '申请金额', value: `${applicant.amount.toLocaleString()}元` },
    { label: '贷款期限', value: `${applicant.term}个月` },
    { label: '月收入', value: `${applicant.monthlyIncome.toLocaleString()}元` },
    { label: '贷款用途', value: applicant.purpose },
    { label: '工作单位', value: applicant.employer },
  ]

  return (
    <div className="grid grid-cols-3 gap-x-8 gap-y-3">
      {fields.map((field) => (
        <div key={field.label} className="flex items-center gap-2">
          <span className="text-sm text-muted-foreground whitespace-nowrap">{field.label}:</span>
          <span className="text-sm text-foreground font-medium">{field.value}</span>
        </div>
      ))}
    </div>
  )
}
