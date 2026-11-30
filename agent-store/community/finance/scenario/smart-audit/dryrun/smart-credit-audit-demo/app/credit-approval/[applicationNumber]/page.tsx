import { getCreditApprovalData } from '@/lib/api/credit-approval.server'
import { CreditApprovalClient } from './credit-approval-client'

interface PageProps {
  params: Promise<{
    applicationNumber: string
  }>
}

export default async function CreditApprovalPage({ params }: PageProps) {
  const { applicationNumber } = await params
  const data = await getCreditApprovalData(applicationNumber)

  return <CreditApprovalClient data={data} applicationNumber={applicationNumber} />
}
