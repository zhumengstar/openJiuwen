import { getApplicationByNumber, getMaterialsByApplicationNumber, getMaterialProgress } from '@/lib/api/materials'
import { MaterialReviewClient } from './material-review-client'

export default async function MaterialReviewPage({
  params,
}: {
  params: Promise<{ applicationNumber: string }>
}) {
  // Next.js 16: params is a Promise, must await first
  const { applicationNumber } = await params

  // Fetch data on server side
  const application = await getApplicationByNumber(applicationNumber)
  const materials = await getMaterialsByApplicationNumber(applicationNumber)
  const progress = getMaterialProgress(materials)

  return (
    <MaterialReviewClient
      application={application}
      materials={materials}
      progress={progress}
    />
  )
}
