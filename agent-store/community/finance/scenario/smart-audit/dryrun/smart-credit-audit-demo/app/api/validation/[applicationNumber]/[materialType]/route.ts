import { NextRequest, NextResponse } from 'next/server'
import validationResults from '@/lib/data/validation-results.json'

export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ applicationNumber: string; materialType: string }> }
) {
  const { applicationNumber, materialType } = await params

  // Decode material type (e.g., "银行流水" -> "银行流水")
  const decodedMaterialType = decodeURIComponent(materialType)

  // Get validation data
  const appData = validationResults[applicationNumber as keyof typeof validationResults]

  if (!appData) {
    return NextResponse.json(
      { error: 'Application not found' },
      { status: 404 }
    )
  }

  const materialData = appData[decodedMaterialType as keyof typeof appData]

  if (!materialData) {
    return NextResponse.json(
      { error: 'Material not found' },
      { status: 404 }
    )
  }

  return NextResponse.json(materialData)
}
