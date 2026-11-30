import { NextRequest, NextResponse } from 'next/server';
import { getCreditApprovalData } from '@/lib/api/credit-approval.server';

/**
 * GET /api/credit-approval/[applicationNumber]
 * 获取指定申请编号的信贷审批数据
 */
export async function GET(
  request: NextRequest,
  { params }: { params: Promise<{ applicationNumber: string }> }
) {
  try {
    const { applicationNumber } = await params;

    // 验证申请编号格式
    if (!applicationNumber || !/^CR\d{10}$/.test(applicationNumber)) {
      return NextResponse.json(
        { error: '无效的申请编号格式' },
        { status: 400 }
      );
    }

    // 使用服务端API获取数据
    const data = await getCreditApprovalData(applicationNumber);

    return NextResponse.json(data, {
      status: 200,
      headers: {
        'Cache-Control': 'private, max-age=60',
      },
    });
  } catch (error) {
    console.error('Error reading credit approval data:', error);

    if (error instanceof SyntaxError) {
      return NextResponse.json(
        { error: 'JSON数据格式错误', details: error.message },
        { status: 500 }
      );
    }

    if (error instanceof Error && error.message.includes('找不到')) {
      return NextResponse.json(
        { error: '申请数据不存在' },
        { status: 404 }
      );
    }

    return NextResponse.json(
      { error: '服务器内部错误' },
      { status: 500 }
    );
  }
}
