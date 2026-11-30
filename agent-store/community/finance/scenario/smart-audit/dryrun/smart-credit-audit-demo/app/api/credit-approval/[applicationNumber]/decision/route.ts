import { NextRequest, NextResponse } from 'next/server';
import type { ApprovalDecisionSubmit } from '@/types/credit-approval';

/**
 * POST /api/credit-approval/[applicationNumber]/decision
 * 提交信贷审批决定
 */
export async function POST(
  request: NextRequest,
  { params }: { params: Promise<{ applicationNumber: string }> }
) {
  try {
    const { applicationNumber } = await params;
    const body = await request.json();

    const decisionData: ApprovalDecisionSubmit = {
      applicationNumber,
      decision: body.decision,
      approver: body.approver || '审批专家 YHN',
      approvalTime: new Date().toISOString(),
      reason: body.reason,
      overrideReason: body.overrideReason,
    };

    // 演示模式：仅返回成功响应，不实际保存
    console.log('Approval decision submitted:', decisionData);

    return NextResponse.json({
      success: true,
      message: '审批决定已提交',
      data: decisionData,
    });
  } catch (error) {
    console.error('Error submitting approval decision:', error);
    return NextResponse.json(
      { error: '提交失败', details: error instanceof Error ? error.message : '未知错误' },
      { status: 500 }
    );
  }
}
