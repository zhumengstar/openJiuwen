'use client';

import { useState, useEffect } from 'react';
import { useRouter } from 'next/navigation';
import { format } from 'date-fns';
import { zhCN } from 'date-fns/locale';
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '@/components/ui/table';
import { Input } from '@/components/ui/input';
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select';
import { Button } from '@/components/ui/button';
import { getApplicationList } from '@/lib/api/applications';
import type { Application, ApplicationStatus } from '@/types/application';

const STATUS_COLORS: Record<ApplicationStatus, string> = {
  '待审核': 'bg-blue-100 text-blue-800',
  '审批中': 'bg-yellow-100 text-yellow-800',
  '待补件': 'bg-orange-100 text-orange-800',
  '已批准': 'bg-green-100 text-green-800',
  '录入中': 'bg-indigo-100 text-indigo-800',
  '材料待补件': 'bg-yellow-100 text-yellow-800',
  '材料审核中': 'bg-blue-100 text-blue-800',
  '材料已通过': 'bg-green-100 text-green-800',
  '业务审批中': 'bg-purple-100 text-purple-800',
  '审批已通过': 'bg-green-100 text-green-800',
  '审批已拒绝': 'bg-red-100 text-red-800',
  '已放款': 'bg-emerald-100 text-emerald-800',
  '已关闭': 'bg-gray-100 text-gray-800',
};

export function ApplicationTable() {
  const router = useRouter();
  const [applications, setApplications] = useState<Application[]>([]);
  const [total, setTotal] = useState(0);
  const [loading, setLoading] = useState(true);
  const [searchTerm, setSearchTerm] = useState('');
  const [statusFilter, setStatusFilter] = useState<ApplicationStatus | 'all'>('all');
  const [page, setPage] = useState(1);
  const [pageSize] = useState(10);
  const [totalPages, setTotalPages] = useState(1);

  useEffect(() => {
    loadApplications();
  }, [searchTerm, statusFilter, page]);

  const loadApplications = async () => {
    setLoading(true);
    try {
      const result = await getApplicationList({
        search: searchTerm || undefined,
        status: statusFilter === 'all' ? undefined : statusFilter,
        page,
        pageSize,
      });
      setApplications(result.data);
      setTotal(result.total);
      setTotalPages(result.totalPages);
    } catch (error) {
      console.error('Failed to load applications:', error);
    } finally {
      setLoading(false);
    }
  };

  const handleSearch = (value: string) => {
    setSearchTerm(value);
    setPage(1); // Reset to first page on search
  };

  const handleStatusFilter = (value: string) => {
    setStatusFilter(value as ApplicationStatus | 'all');
    setPage(1); // Reset to first page on filter
  };

  const handleClearSearch = () => {
    setSearchTerm('');
    setPage(1);
  };

  const handleViewDetail = (applicationNumber: string) => {
    router.push(`/material-review/${applicationNumber}`);
  };

  const formatAmount = (amount: number) => {
    return amount.toLocaleString('zh-CN');
  };

  const formatDate = (dateString: string) => {
    return format(new Date(dateString), 'yyyy-MM-dd HH:mm', { locale: zhCN });
  };

  return (
    <div className="space-y-4">
      {/* Filters */}
      <div className="flex gap-4">
        <div className="flex-1">
          <Input
            placeholder="搜索申请人姓名或编号"
            value={searchTerm}
            onChange={(e) => handleSearch(e.target.value)}
            className="max-w-sm"
          />
        </div>
        <Select value={statusFilter} onValueChange={handleStatusFilter}>
          <SelectTrigger className="w-[180px]" aria-label="状态筛选">
            <SelectValue placeholder="选择状态" />
          </SelectTrigger>
          <SelectContent>
            <SelectItem value="all">全部状态</SelectItem>
            <SelectItem value="材料待补件">材料待补件</SelectItem>
            <SelectItem value="材料审核中">材料审核中</SelectItem>
            <SelectItem value="材料已通过">材料已通过</SelectItem>
            <SelectItem value="业务审批中">业务审批中</SelectItem>
            <SelectItem value="审批已通过">审批已通过</SelectItem>
            <SelectItem value="审批已拒绝">审批已拒绝</SelectItem>
            <SelectItem value="已放款">已放款</SelectItem>
            <SelectItem value="已关闭">已关闭</SelectItem>
          </SelectContent>
        </Select>
        {searchTerm && (
          <Button variant="outline" onClick={handleClearSearch}>
            清空
          </Button>
        )}
      </div>

      {/* Table */}
      <div className="border rounded-lg">
        <Table>
          <TableHeader>
            <TableRow>
              <TableHead>申请编号</TableHead>
              <TableHead>申请人</TableHead>
              <TableHead>类型</TableHead>
              <TableHead className="text-right">申请金额</TableHead>
              <TableHead>当前阶段</TableHead>
              <TableHead>状态</TableHead>
              <TableHead>更新时间</TableHead>
              <TableHead className="text-center">操作</TableHead>
            </TableRow>
          </TableHeader>
          <TableBody>
            {loading ? (
              <TableRow>
                <TableCell colSpan={8} className="text-center py-8 text-gray-500">
                  加载中...
                </TableCell>
              </TableRow>
            ) : applications.length === 0 ? (
              <TableRow>
                <TableCell colSpan={8} className="text-center py-8 text-gray-500">
                  未找到匹配的申请记录
                </TableCell>
              </TableRow>
            ) : (
              applications.map((app) => (
                <TableRow
                  key={app.applicationNumber}
                  className={app.isHighlight ? 'bg-yellow-50' : ''}
                >
                  <TableCell className="font-medium">{app.applicationNumber}</TableCell>
                  <TableCell>{app.applicantName}</TableCell>
                  <TableCell>{app.loanType}</TableCell>
                  <TableCell className="text-right">{formatAmount(app.applicationAmount)}</TableCell>
                  <TableCell>{app.currentStage || '材料录入审核'}</TableCell>
                  <TableCell>
                    <span
                      className={`status-badge inline-flex items-center px-2.5 py-0.5 rounded-full text-xs font-medium ${
                        STATUS_COLORS[app.status]
                      }`}
                    >
                      {app.status}
                    </span>
                  </TableCell>
                  <TableCell>{formatDate(app.submitTime)}</TableCell>
                  <TableCell className="text-center">
                    <Button
                      variant="link"
                      size="sm"
                      onClick={() => handleViewDetail(app.applicationNumber)}
                    >
                      查看
                    </Button>
                  </TableCell>
                </TableRow>
              ))
            )}
          </TableBody>
        </Table>
      </div>

      {/* Pagination */}
      <div className="flex items-center justify-between">
        <div className="text-sm text-gray-500">
          共 {total} 条记录
        </div>
        <div className="flex gap-2">
          <Button
            variant="outline"
            size="sm"
            onClick={() => setPage(p => Math.max(1, p - 1))}
            disabled={page === 1 || loading}
          >
            上一页
          </Button>
          <div className="flex items-center gap-2 text-sm">
            第 {page} / {totalPages} 页
          </div>
          <Button
            variant="outline"
            size="sm"
            onClick={() => setPage(p => Math.min(totalPages, p + 1))}
            disabled={page === totalPages || loading}
          >
            下一页
          </Button>
        </div>
      </div>
    </div>
  );
}
