/**
 * 数据库 Schema 验证测试（不需要真实数据库）
 * 验证 SQL 文件的语法和结构
 */

import { describe, it, expect } from 'vitest';
import { readFileSync } from 'fs';
import { join } from 'path';

describe('数据库 Schema 验证', () => {
  const schemaPath = join(process.cwd(), 'supabase', 'schema.sql');
  const seedPath = join(process.cwd(), 'supabase', 'seed.sql');

  it('schema.sql 文件应该存在', () => {
    const schema = readFileSync(schemaPath, 'utf-8');
    expect(schema).toBeTruthy();
    expect(schema.length).toBeGreaterThan(0);
  });

  it('seed.sql 文件应该存在', () => {
    const seed = readFileSync(seedPath, 'utf-8');
    expect(seed).toBeTruthy();
    expect(seed.length).toBeGreaterThan(0);
  });

  describe('Schema 应该包含所有 13 张表', () => {
    const schema = readFileSync(schemaPath, 'utf-8');

    it('应该包含 roles 表', () => {
      expect(schema).toContain('CREATE TABLE roles');
    });

    it('应该包含 users 表', () => {
      expect(schema).toContain('CREATE TABLE users');
    });

    it('应该包含 stages 表', () => {
      expect(schema).toContain('CREATE TABLE stages');
    });

    it('应该包含 statuses 表', () => {
      expect(schema).toContain('CREATE TABLE statuses');
    });

    it('应该包含 applications 表', () => {
      expect(schema).toContain('CREATE TABLE applications');
    });

    it('应该包含 material_types 表', () => {
      expect(schema).toContain('CREATE TABLE material_types');
    });

    it('应该包含 materials 表', () => {
      expect(schema).toContain('CREATE TABLE materials');
    });

    it('应该包含 material_files 表', () => {
      expect(schema).toContain('CREATE TABLE material_files');
    });

    it('应该包含 ocr_results 表', () => {
      expect(schema).toContain('CREATE TABLE ocr_results');
    });

    it('应该包含 validation_results 表', () => {
      expect(schema).toContain('CREATE TABLE validation_results');
    });

    it('应该包含 operation_logs 表', () => {
      expect(schema).toContain('CREATE TABLE operation_logs');
    });

    it('应该包含 rejection_reasons 表', () => {
      expect(schema).toContain('CREATE TABLE rejection_reasons');
    });

    it('应该包含 notifications 表', () => {
      expect(schema).toContain('CREATE TABLE notifications');
    });
  });

  describe('Schema 应该定义外键关系', () => {
    const schema = readFileSync(schemaPath, 'utf-8');

    it('users.role_id 应该引用 roles', () => {
      expect(schema).toContain('REFERENCES roles(id)');
    });

    it('statuses.stage_id 应该引用 stages', () => {
      expect(schema).toContain('REFERENCES stages(id)');
    });

    it('applications 应该引用 stages 和 statuses', () => {
      expect(schema).toContain('current_stage_id UUID NOT NULL REFERENCES stages(id)');
      expect(schema).toContain('current_status_id UUID NOT NULL REFERENCES statuses(id)');
    });

    it('materials 应该引用 applications 和 material_types', () => {
      expect(schema).toContain('application_id UUID NOT NULL REFERENCES applications(id) ON DELETE CASCADE');
      expect(schema).toContain('material_type_id UUID NOT NULL REFERENCES material_types(id)');
    });

    it('material_files 应该引用 materials', () => {
      expect(schema).toContain('material_id UUID NOT NULL REFERENCES materials(id) ON DELETE CASCADE');
    });

    it('ocr_results 应该引用 material_files', () => {
      expect(schema).toContain('file_id UUID NOT NULL REFERENCES material_files(id) ON DELETE CASCADE');
    });

    it('validation_results 应该引用 materials', () => {
      expect(schema).toContain('material_id UUID NOT NULL REFERENCES materials(id) ON DELETE CASCADE');
    });
  });

  describe('Schema 应该包含索引优化', () => {
    const schema = readFileSync(schemaPath, 'utf-8');

    it('应该为 users 创建 role_id 索引', () => {
      expect(schema).toContain('CREATE INDEX idx_users_role_id');
    });

    it('应该为 applications 创建必要索引', () => {
      expect(schema).toContain('CREATE INDEX idx_applications_number');
      expect(schema).toContain('CREATE INDEX idx_applications_stage');
      expect(schema).toContain('CREATE INDEX idx_applications_status');
    });

    it('应该为 materials 创建必要索引', () => {
      expect(schema).toContain('CREATE INDEX idx_materials_application');
      expect(schema).toContain('CREATE INDEX idx_materials_type');
    });

    it('应该为 operation_logs 创建必要索引', () => {
      expect(schema).toContain('CREATE INDEX idx_operation_logs_application');
      expect(schema).toContain('CREATE INDEX idx_operation_logs_operator');
    });
  });

  describe('Seed 数据应该包含演示数据', () => {
    const seed = readFileSync(seedPath, 'utf-8');

    it('应该插入 4 个角色', () => {
      expect(seed).toContain('客户经理');
      expect(seed).toContain('录审专员');
      expect(seed).toContain('审批专家');
      expect(seed).toContain('业务专家');
    });

    it('应该插入 4 个用户', () => {
      expect(seed).toContain('MJU');
      expect(seed).toContain('RFV');
      expect(seed).toContain('YHN');
      expect(seed).toContain('员工甲');
    });

    it('应该插入 3 个阶段', () => {
      expect(seed).toContain('材料录入审核');
      expect(seed).toContain('业务审批');
      expect(seed).toContain('审批完成');
    });

    it('应该插入主演示数据（客户甲）', () => {
      expect(seed).toContain('CR0000000002');
      expect(seed).toContain('客户甲');
      expect(seed).toContain('000000********0000');
      expect(seed).toContain('000000******0000');
      expect(seed).toContain('50000');
    });

    it('应该插入 10 条申请记录', () => {
      const applicationCount = (seed.match(/CR\d{10}/g) || []).length;
      expect(applicationCount).toBeGreaterThanOrEqual(10);
    });

    it('应该插入 客户甲 的 5 项材料', () => {
      expect(seed).toContain('c0000005-0000-0000-0000-000000000005');
    });

    it('应该插入银行流水的 3 页文件', () => {
      expect(seed).toContain('银行流水-第1页.jpg');
      expect(seed).toContain('银行流水-第2页.jpg');
      expect(seed).toContain('银行流水-第3页.jpg');
    });

    it('应该插入 OCR 解析结果', () => {
      expect(seed).toContain('示例银行A');
      expect(seed).toContain('field_value');
    });

    it('应该插入校验结果', () => {
      expect(seed).toContain('图像完整性');
      expect(seed).toContain('照片反光导致部分内容无法识别');
    });

    it('应该插入操作日志', () => {
      expect(seed).toContain('创建申请');
      expect(seed).toContain('上传材料');
      expect(seed).toContain('上传银行流水');
    });

    // 注：rejection_reasons 表为运行时数据表，seed 中不预置打回原因
  });

  describe('TypeScript 类型定义', () => {
    const typesPath = join(process.cwd(), 'types', 'database.ts');
    const types = readFileSync(typesPath, 'utf-8');

    it('应该导出 Database 类型', () => {
      expect(types).toContain('export interface Database');
    });

    it('应该包含所有 13 张表的类型定义', () => {
      expect(types).toContain('roles:');
      expect(types).toContain('users:');
      expect(types).toContain('stages:');
      expect(types).toContain('statuses:');
      expect(types).toContain('applications:');
      expect(types).toContain('material_types:');
      expect(types).toContain('materials:');
      expect(types).toContain('material_files:');
      expect(types).toContain('ocr_results:');
      expect(types).toContain('validation_results:');
      expect(types).toContain('operation_logs:');
      expect(types).toContain('rejection_reasons:');
      expect(types).toContain('notifications:');
    });

    it('应该定义 Row、Insert、Update 类型', () => {
      expect(types).toContain('Row:');
      expect(types).toContain('Insert:');
      expect(types).toContain('Update:');
    });

    it('应该导出便捷类型', () => {
      expect(types).toContain('export type Role =');
      expect(types).toContain('export type User =');
      expect(types).toContain('export type Application =');
      expect(types).toContain('export type Material =');
    });

    it('应该定义关联查询类型', () => {
      expect(types).toContain('ApplicationWithRelations');
      expect(types).toContain('MaterialWithRelations');
      expect(types).toContain('UserWithRole');
    });
  });
});
