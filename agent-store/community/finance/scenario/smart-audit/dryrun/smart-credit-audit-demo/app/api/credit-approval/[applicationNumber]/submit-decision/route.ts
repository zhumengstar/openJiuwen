/**
 * API Route: Submit Approval Decision
 * POST /api/credit-approval/[applicationNumber]/submit-decision
 */

import { NextRequest } from 'next/server'
import { submitApprovalDecision } from '@/lib/api/credit-approval.server'
import type { ApprovalDecisionSubmit } from '@/types/credit-approval'

export async function POST(
  request: NextRequest,
  { params }: { params: Promise<{ applicationNumber: string }> }
) {
  try {
    const { applicationNumber } = await params
    const body = (await request.json()) as Omit<ApprovalDecisionSubmit, 'applicationNumber'>

    const result = await submitApprovalDecision(applicationNumber, body)

    return Response.json(result)
  } catch (error) {
    console.error('Error submitting approval decision:', error)
    return Response.json(
      { error: 'Failed to submit approval decision' },
      { status: 500 }
    )
  }
}
