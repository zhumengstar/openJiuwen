/**
 * 数据库集成测试
 * 测试 13 张表的结构和种子数据
 */

import { describe, it, expect, beforeAll } from 'vitest';
import { createClient } from '@supabase/supabase-js';
import type { Database } from '../../types/database';

// Supabase 配置（需要设置环境变量）
const supabaseUrl = process.env.SUPABASE_URL || 'http://localhost:54321';
const supabaseKey = process.env.SUPABASE_ANON_KEY || 'test-key';

const supabase = createClient<Database>(supabaseUrl, supabaseKey);

// 环境守卫：本测试需要真实 Supabase 服务（含 seed 数据）。
// 无服务时跳过；启动方式：supabase start && supabase db reset（supabase/schema.sql + seed.sql）
const hasSupabase = await fetch(`${supabaseUrl}/rest/v1/`, {
  method: 'GET',
  signal: AbortSignal.timeout(3000),
})
  .then((res) => res.ok)
  .catch(() => false);

const maybeDescribe = hasSupabase ? describe : describe.skip;

maybeDescribe('数据库 Schema 测试', () => {
  describe('表 1: roles - 角色表', () => {
    it('应该包含 4 个角色', async () => {
      const { data, error } = await supabase.from('roles').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(4);

      const roleNames = data?.map(r => r.role_name) || [];
      expect(roleNames).toContain('客户经理');
      expect(roleNames).toContain('录审专员');
      expect(roleNames).toContain('审批专家');
      expect(roleNames).toContain('业务专家');
    });

    it('应该有正确的字段结构', async () => {
      const { data } = await supabase.from('roles').select('*').limit(1).single();

      expect(data).toHaveProperty('id');
      expect(data).toHaveProperty('role_name');
      expect(data).toHaveProperty('description');
      expect(data).toHaveProperty('created_at');
    });
  });

  describe('表 2: users - 用户表', () => {
    it('应该包含 4 个用户', async () => {
      const { data, error } = await supabase.from('users').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(4);

      const userNames = data?.map(u => u.name) || [];
      expect(userNames).toContain('MJU');
      expect(userNames).toContain('RFV');
      expect(userNames).toContain('YHN');
      expect(userNames).toContain('员工甲');
    });

    it('应该正确关联角色', async () => {
      const { data } = await supabase
        .from('users')
        .select('*, roles(*)')
        .eq('name', 'MJU')
        .single();

      expect(data?.roles?.role_name).toBe('客户经理');
    });
  });

  describe('表 3: stages - 审核阶段表', () => {
    it('应该包含 3 个阶段', async () => {
      const { data, error } = await supabase.from('stages').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(3);

      const stageNames = data?.map(s => s.stage_name) || [];
      expect(stageNames).toContain('材料录入审核');
      expect(stageNames).toContain('业务审批');
      expect(stageNames).toContain('审批完成');
    });

    it('应该有正确的排序', async () => {
      const { data } = await supabase
        .from('stages')
        .select('*')
        .order('sort_order', { ascending: true });

      expect(data?.[0]?.stage_name).toBe('材料录入审核');
      expect(data?.[1]?.stage_name).toBe('业务审批');
      expect(data?.[2]?.stage_name).toBe('审批完成');
    });
  });

  describe('表 4: statuses - 状态表', () => {
    it('应该包含 9 个状态', async () => {
      const { data, error } = await supabase.from('statuses').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(9);
    });

    it('应该正确关联阶段', async () => {
      const { data } = await supabase
        .from('statuses')
        .select('*, stages(*)')
        .eq('status_name', '待审核');

      expect(data?.[0]?.stages?.stage_name).toBe('材料录入审核');
    });

    it('应该包含所有必需状态', async () => {
      const { data } = await supabase.from('statuses').select('status_name');

      const statusNames = data?.map(s => s.status_name) || [];
      expect(statusNames).toContain('待审核');
      expect(statusNames).toContain('审核中');
      expect(statusNames).toContain('待补件');
      expect(statusNames).toContain('审核通过');
      expect(statusNames).toContain('已打回');
    });
  });

  describe('表 5: applications - 申请表', () => {
    it('应该包含 10 条申请记录', async () => {
      const { data, error } = await supabase.from('applications').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(10);
    });

    it('应该包含主演示数据（客户甲）', async () => {
      const { data } = await supabase
        .from('applications')
        .select('*')
        .eq('application_number', 'CR0000000002')
        .single();

      expect(data?.applicant_name).toBe('客户甲');
      expect(data?.id_number).toBe('000000********0000');
      expect(data?.bank_account).toBe('00000000****0000000');
      expect(data?.application_amount).toBe(50000);
      expect(data?.application_type).toBe('个人信贷');
    });

    it('应该正确关联当前状态', async () => {
      const { data } = await supabase
        .from('applications')
        .select('*, statuses(*)')
        .eq('application_number', 'CR0000000002')
        .single();

      expect(data?.statuses).toBeDefined();
    });
  });

  describe('表 6: material_types - 材料类型表', () => {
    it('应该包含 8 种材料类型', async () => {
      const { data, error } = await supabase.from('material_types').select('*');

      expect(error).toBeNull();
      expect(data).toHaveLength(8);
    });

    it('应该包含所有必需材料类型', async () => {
      const { data } = await supabase.from('material_types').select('type_name');

      const typeNames = data?.map(t => t.type_name) || [];
      expect(typeNames).toContain('身份证');
      expect(typeNames).toContain('银行流水');
      expect(typeNames).toContain('收入证明');
      expect(typeNames).toContain('房产证明');
    });

    it('应该区分个人和企业材料', async () => {
      const { data: personal } = await supabase
        .from('material_types')
        .select('*')
        .eq('applicable_type', '个人信贷');

      const { data: enterprise } = await supabase
        .from('material_types')
        .select('*')
        .eq('applicable_type', '企业信贷');

      expect(personal!.length).toBeGreaterThan(0);
      expect(enterprise!.length).toBeGreaterThan(0);
    });
  });

  describe('表 7: materials - 材料记录表', () => {
    it('应该包含客户甲的 8 项材料', async () => {
      const { data } = await supabase
        .from('materials')
        .select('*, applications!inner(*)')
        .eq('applications.application_number', 'CR0000000002');

      expect(data).toHaveLength(8);
    });

    it('应该有 7 项已通过材料', async () => {
      const { data } = await supabase
        .from('materials')
        .select('*, applications!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('validation_status', '通过');

      expect(data).toHaveLength(7);
    });

    it('应该有 1 项待审核银行流水', async () => {
      const { data } = await supabase
        .from('materials')
        .select('*, applications!inner(*), material_types!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('material_types.type_name', '银行流水')
        .eq('validation_status', '待审核');

      expect(data).toHaveLength(1);
    });
  });

  describe('表 8: material_files - 材料文件表', () => {
    it('应该包含银行流水的 3 页文件', async () => {
      const { data: material } = await supabase
        .from('materials')
        .select('id, applications!inner(*), material_types!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('material_types.type_name', '银行流水')
        .single();

      const { data: files } = await supabase
        .from('material_files')
        .select('*')
        .eq('material_id', material!.id);

      expect(files).toHaveLength(3);
    });

    it('应该有正确的页码排序', async () => {
      const { data: material } = await supabase
        .from('materials')
        .select('id, applications!inner(*), material_types!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('material_types.type_name', '银行流水')
        .single();

      const { data: files } = await supabase
        .from('material_files')
        .select('*')
        .eq('material_id', material!.id)
        .order('page_number', { ascending: true });

      expect(files?.[0]?.page_number).toBe(1);
      expect(files?.[1]?.page_number).toBe(2);
      expect(files?.[2]?.page_number).toBe(3);
    });
  });

  describe('表 9: ocr_results - OCR 解析结果表', () => {
    it('应该包含银行流水的 OCR 结果', async () => {
      const { data: material } = await supabase
        .from('materials')
        .select('id, applications!inner(*), material_types!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('material_types.type_name', '银行流水')
        .single();

      const { data: files } = await supabase
        .from('material_files')
        .select('id')
        .eq('material_id', material!.id);

      const fileIds = files?.map(f => f.id) || [];

      const { data: ocrResults } = await supabase
        .from('ocr_results')
        .select('*')
        .in('file_id', fileIds);

      expect(ocrResults!.length).toBeGreaterThan(0);
    });

    it('应该包含结构化解析数据', async () => {
      const { data } = await supabase
        .from('ocr_results')
        .select('*')
        .limit(1)
        .single();

      expect(data?.parsed_data).toBeDefined();
      expect(typeof data?.parsed_data).toBe('object');
    });
  });

  describe('表 10: validation_results - 校验结果表', () => {
    it('应该包含银行流水的校验结果', async () => {
      const { data: material } = await supabase
        .from('materials')
        .select('id, applications!inner(*), material_types!inner(*)')
        .eq('applications.application_number', 'CR0000000002')
        .eq('material_types.type_name', '银行流水')
        .single();

      const { data: validations } = await supabase
        .from('validation_results')
        .select('*')
        .eq('material_id', material!.id);

      expect(validations!.length).toBeGreaterThan(0);
    });

    it('应该包含规则校验详情', async () => {
      const { data } = await supabase
        .from('validation_results')
        .select('*')
        .limit(1)
        .single();

      expect(data).toHaveProperty('rule_name');
      expect(data).toHaveProperty('rule_result');
      expect(data).toHaveProperty('error_message');
    });
  });

  describe('表 11: operation_logs - 操作日志表', () => {
    it('应该记录操作日志', async () => {
      const { data, error } = await supabase
        .from('operation_logs')
        .select('*')
        .limit(10);

      expect(error).toBeNull();
      expect(data!.length).toBeGreaterThan(0);
    });

    it('应该关联操作人和申请', async () => {
      const { data } = await supabase
        .from('operation_logs')
        .select('*, users(*), applications(*)')
        .limit(1)
        .single();

      expect(data?.users).toBeDefined();
      expect(data?.applications).toBeDefined();
    });
  });

  describe('表 12: rejection_reasons - 打回原因表', () => {
    it('应该定义打回原因类型', async () => {
      const { data, error } = await supabase
        .from('rejection_reasons')
        .select('*');

      expect(error).toBeNull();
      expect(data!.length).toBeGreaterThan(0);
    });

    it('应该关联材料类型', async () => {
      const { data } = await supabase
        .from('rejection_reasons')
        .select('*, material_types(*)')
        .limit(1);

      expect(data!.length).toBeGreaterThan(0);
    });
  });

  describe('表 13: notifications - 通知表', () => {
    it('应该包含通知记录', async () => {
      const { data, error } = await supabase
        .from('notifications')
        .select('*');

      expect(error).toBeNull();
      expect(data).toBeDefined();
    });

    it('应该关联接收人', async () => {
      const { data } = await supabase
        .from('notifications')
        .select('*, users(*)')
        .limit(1);

      expect(data).toBeDefined();
    });
  });
});
