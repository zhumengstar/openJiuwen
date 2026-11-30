/**
 * API Route: Generate Rejection Reason
 * POST /api/credit-approval/[applicationNumber]/generate-rejection-reason
 */

import { NextRequest } from 'next/server'
import { generateRejectionReasonFromRules } from '@/lib/api/credit-approval.server'

export async function POST(
  request: NextRequest,
  { params }: { params: Promise<{ applicationNumber: string }> }
) {
  try {
    const { applicationNumber } = await params
    const body = await request.json()
    const { exceptionRules } = body

    const reason = await generateRejectionReasonFromRules(exceptionRules)

    return Response.json({ reason })
  } catch (error) {
    console.error('Error generating rejection reason:', error)
    return Response.json(
      { error: 'Failed to generate rejection reason' },
      { status: 500 }
    )
  }
}
