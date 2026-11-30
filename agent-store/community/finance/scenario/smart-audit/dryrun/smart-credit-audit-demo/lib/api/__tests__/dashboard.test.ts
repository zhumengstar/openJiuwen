import { describe, it, expect, vi, beforeEach } from 'vitest';
import { getStatistics } from '../dashboard';

// Mock Supabase client
vi.mock('@/lib/supabase/client', () => ({
  supabase: {
    from: vi.fn(),
  },
}));

describe('Dashboard API', () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  describe('getStatistics', () => {
    it('应该返回正确的统计数据', async () => {
      const { supabase } = await import('@/lib/supabase/client');

      // Mock 材料录入审核待审核数据
      const mockReviewData = [
        { id: 1, stage: '材料录入审核', status: '待审核' },
        { id: 2, stage: '材料录入审核', status: '待审核' },
      ];

      // Mock 信贷业务审批待审批数据
      const mockApprovalData = [
        { id: 3, stage: '信贷业务审批', status: '待审批' },
        { id: 4, stage: '信贷业务审批', status: '待审批' },
      ];

      // Mock 规则配置数据
      const mockRulesData = Array.from({ length: 132 }, (_, i) => ({ id: i + 1 }));

      // Mock 材料上传录入待补件数据
      const mockUploadData = [
        { id: 5, stage: '材料上传录入', status: '待补件' },
      ];

      (supabase.from as any).mockImplementation((table: string) => ({
        select: (...selectArgs: unknown[]) => {
          // rules count 查询：select('*', {count:'exact',head:true}) 直接 await 出 count
          if (table === 'rules') {
            return Promise.resolve({ count: 132, error: null });
          }
          return {
            eq: (col: string, val: string) => ({
              eq: (col2: string, val2: string) => {
                if (val === '材料录入审核' && val2 === '待审核') {
                  return Promise.resolve({ data: mockReviewData, error: null });
                }
                if (val === '信贷业务审批' && val2 === '待审批') {
                  return Promise.resolve({ data: mockApprovalData, error: null });
                }
                if (val === '材料上传录入' && val2 === '待补件') {
                  return Promise.resolve({ data: mockUploadData, error: null });
                }
                return Promise.resolve({ data: [], error: null });
              },
            }),
          };
        },
      }));

      const stats = await getStatistics();

      expect(stats).toEqual({
        review: {
          title: '材料录入审核',
          role: '录审专员',
          count: 2,
          label: '待审核',
          link: '/review',
        },
        approval: {
          title: '信贷业务审批',
          role: '审批专家',
          count: 2,
          label: '待审批',
          link: '/approval',
        },
        rules: {
          title: '规则配置管理',
          role: '业务专家',
          count: 132,
          label: '已',
          link: '/rules',
        },
        upload: {
          title: '材料上传录入',
          role: '客户经理',
          count: 1,
          label: '待补件',
          link: '/upload',
        },
      });
    });

    it('应该处理数据库错误', async () => {
      const { supabase } = await import('@/lib/supabase/client');

      (supabase.from as any).mockImplementation(() => ({
        select: () => ({
          eq: () => ({
            eq: () => Promise.resolve({ data: null, error: new Error('Database error') }),
          }),
        }),
      }));

      await expect(getStatistics()).rejects.toThrow('Database error');
    });

    it('应该处理空数据情况', async () => {
      const { supabase } = await import('@/lib/supabase/client');

      (supabase.from as any).mockImplementation(() => ({
        select: () => ({
          eq: () => ({
            eq: () => Promise.resolve({ data: [], error: null }),
          }),
        }),
      }));

      const stats = await getStatistics();

      expect(stats.review.count).toBe(0);
      expect(stats.approval.count).toBe(0);
      expect(stats.upload.count).toBe(0);
    });
  });
});
