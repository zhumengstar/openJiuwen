import { describe, it, expect } from 'vitest';
import { getApplicationList } from '../applications';
import type { Application, ApplicationStatus } from '@/types/application';

describe('applications API', () => {
  describe('getApplicationList', () => {
    it('should return 10 application records', async () => {
      const result = await getApplicationList();

      expect(result.data).toHaveLength(10);
      expect(result.total).toBe(10);
    });

    it('should return applications sorted by submit time (newest first)', async () => {
      const result = await getApplicationList();

      // 验证时间降序
      for (let i = 0; i < result.data.length - 1; i++) {
        const current = new Date(result.data[i].submitTime);
        const next = new Date(result.data[i + 1].submitTime);
        expect(current.getTime()).toBeGreaterThanOrEqual(next.getTime());
      }
    });

    it('should include 客户甲 record with correct data', async () => {
      const result = await getApplicationList();
      const customerA = result.data.find(app => app.applicantName === '客户甲');

      expect(customerA).toBeDefined();
      expect(customerA?.applicationNumber).toBe('CR0000000002');
      expect(customerA?.applicantIdNumber).toBe('000000********0000');
      expect(customerA?.loanType).toBe('个人信用贷');
      expect(customerA?.applicationAmount).toBe(50000);
      expect(customerA?.status).toBe('待审核');
      expect(customerA?.currentHandler).toBe('MJU');
      expect(customerA?.isHighlight).toBe(true);
    });

    it('should filter by status', async () => {
      const status: ApplicationStatus = '待补件';
      const result = await getApplicationList({ status });

      expect(result.data.length).toBeGreaterThan(0);
      result.data.forEach(app => {
        expect(app.status).toBe(status);
      });
    });

    it('should search by applicant name', async () => {
      const result = await getApplicationList({ search: '客户甲' });

      expect(result.data).toHaveLength(1);
      expect(result.data[0].applicantName).toBe('客户甲');
      expect(result.data[0].applicationNumber).toBe('CR0000000002');
    });

    it('should search by application number', async () => {
      const result = await getApplicationList({ search: 'CR0000000002' });

      expect(result.data).toHaveLength(1);
      expect(result.data[0].applicationNumber).toBe('CR0000000002');
    });

    it('should search case-insensitively', async () => {
      const result = await getApplicationList({ search: 'cr0000000002' });

      expect(result.data).toHaveLength(1);
      expect(result.data[0].applicationNumber).toBe('CR0000000002');
    });

    it('should return empty array when no matches found', async () => {
      const result = await getApplicationList({ search: '不存在的申请人' });

      expect(result.data).toHaveLength(0);
      expect(result.total).toBe(0);
    });

    it('should combine status filter and search', async () => {
      const result = await getApplicationList({
        status: '待审核',
        search: '客户甲'
      });

      expect(result.data).toHaveLength(1);
      expect(result.data[0].applicantName).toBe('客户甲');
      expect(result.data[0].status).toBe('待审核');
    });

    it('should support pagination', async () => {
      const page1 = await getApplicationList({ page: 1, pageSize: 5 });
      const page2 = await getApplicationList({ page: 2, pageSize: 5 });

      expect(page1.data).toHaveLength(5);
      expect(page2.data).toHaveLength(5);
      expect(page1.data[0].applicationNumber).not.toBe(page2.data[0].applicationNumber);
    });

    it('should return correct pagination metadata', async () => {
      const result = await getApplicationList({ page: 1, pageSize: 5 });

      expect(result.page).toBe(1);
      expect(result.pageSize).toBe(5);
      expect(result.total).toBe(10);
      expect(result.totalPages).toBe(2);
    });

    it('should return all records when pageSize is larger than total', async () => {
      const result = await getApplicationList({ page: 1, pageSize: 20 });

      expect(result.data).toHaveLength(10);
      expect(result.totalPages).toBe(1);
    });

    it('should return application with all required fields', async () => {
      const result = await getApplicationList();
      const app = result.data[0];

      expect(app).toHaveProperty('applicationNumber');
      expect(app).toHaveProperty('applicantName');
      expect(app).toHaveProperty('applicantIdNumber');
      expect(app).toHaveProperty('loanType');
      expect(app).toHaveProperty('applicationAmount');
      expect(app).toHaveProperty('status');
      expect(app).toHaveProperty('submitTime');
      expect(app).toHaveProperty('currentHandler');
      expect(app).toHaveProperty('isHighlight');
    });

    it('should include different statuses in demo data', async () => {
      const result = await getApplicationList();
      const statuses = new Set(result.data.map(app => app.status));

      // 验证至少有3种不同状态
      expect(statuses.size).toBeGreaterThanOrEqual(3);
    });

    it('should include both individual and enterprise loan types', async () => {
      const result = await getApplicationList();
      const loanTypes = new Set(result.data.map(app => app.loanType));

      expect(loanTypes.has('个人信用贷')).toBe(true);
      expect(loanTypes.has('企业信贷')).toBe(true);
    });

    it('should format amounts as numbers not strings', async () => {
      const result = await getApplicationList();

      result.data.forEach(app => {
        expect(typeof app.applicationAmount).toBe('number');
        expect(app.applicationAmount).toBeGreaterThan(0);
      });
    });

    it('should have valid submit time format', async () => {
      const result = await getApplicationList();

      result.data.forEach(app => {
        const date = new Date(app.submitTime);
        expect(date.toString()).not.toBe('Invalid Date');
      });
    });
  });
});
