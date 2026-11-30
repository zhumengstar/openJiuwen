import { useEffect, useState } from 'react';
import { Button, Descriptions, Drawer, Modal, Popconfirm, Space, Table, Tag, Tooltip, Typography, message } from 'antd';
import { DeleteOutlined, FormOutlined, ThunderboltOutlined } from '@ant-design/icons';
import * as agentApi from '../../services/agentBuilderApi';
import type { AgentDefDetail, AgentDefSummary } from '../../services/agentBuilderApi';
import { fmtTime } from '../../utils/fmtTime';

const { Text } = Typography;

/**
 * 历史编排：Modal 列表 + Drawer 详情（迁移自旧 AgentBuilder）。
 * 「继续编排」（仅 draft）把 definitionJson 反向灌入向导（onResume），复用已有 entity id 绕过预热 build；
 * 「重新发布」/「删除」沿用旧行为（publish 幂等 / 注销注册+删规则+删行）。
 */

interface Props {
  open: boolean;
  onClose: () => void;
  onResume: (detail: AgentDefDetail) => void;
}

export default function HistoryDrawer({ open, onClose, onResume }: Props) {
  const [list, setList] = useState<AgentDefSummary[]>([]);
  const [loading, setLoading] = useState(false);
  const [detail, setDetail] = useState<AgentDefDetail | null>(null);
  const [detailOpen, setDetailOpen] = useState(false);

  const loadList = async () => {
    setLoading(true);
    try {
      setList((await agentApi.listAgents()) || []);
    } catch {
      setList([]);
    }
    setLoading(false);
  };

  useEffect(() => {
    if (open) void loadList();
  }, [open]);

  const viewDetail = async (id: string) => {
    try {
      setDetail(await agentApi.getAgent(id));
      setDetailOpen(true);
    } catch (err: any) {
      message.error(err.message || '获取任务详情失败');
    }
  };

  const republish = async () => {
    if (!detail) return;
    try {
      const next = await agentApi.publishAgent(detail.id, detail.agentName);
      message.success('重新发布成功');
      setDetail(next);          // publish 幂等，返回最新 detail
      void loadList();
    } catch (err: any) {
      message.error(err.message || '重新发布失败');
    }
  };

  const removeAgent = async () => {
    if (!detail) return;
    try {
      await agentApi.deleteAgent(detail.id);
      message.success('已删除');
      setDetailOpen(false);
      void loadList();
    } catch (err: any) {
      message.error(err.message || '删除失败');
    }
  };

  const historyChapters = (() => {
    if (!detail?.definitionJson) return [] as string[];
    try {
      const def = JSON.parse(detail.definitionJson);
      return ((def?.template?.sections || []) as Array<{ name: string }>).map((s) => s.name);
    } catch {
      return [] as string[];
    }
  })();

  // 自由写作智能体不可删（2026-10-09 用户定「全局唯一 + 不允许删除」）。
  // 判据取 def.freeWriting —— 与后端护栏（AgentBuilderService.delete）同源，不硬编码 agentId。
  // 后端才是权威（端点直接可打也拦得住）；这里只是不让用户白点一次、拿到一句报错。
  const detailFreeWriting = (() => {
    if (!detail?.definitionJson) return false;
    try {
      return JSON.parse(detail.definitionJson)?.freeWriting === true;
    } catch {
      return false;
    }
  })();

  return (
    <>
      <Modal title="历史编排任务" open={open} onCancel={onClose} footer={null} width={900}>
        <Table
          rowKey="id"
          loading={loading}
          dataSource={list}
          pagination={false}
          size="small"
          onRow={(r) => ({ onClick: () => viewDetail(r.id), style: { cursor: 'pointer' } })}
          columns={[
            { title: '报告名', dataIndex: 'agentName', render: (v: string) => <strong>{v}</strong> },
            { title: 'Agent ID', dataIndex: 'agentId', width: 200 },
            { title: '类型', dataIndex: 'reportType', width: 90 },
            {
              title: '状态', dataIndex: 'status', width: 90,
              render: (v: string) => <Tag color={v === 'published' ? 'green' : 'default'}>{v}</Tag>,
            },
            { title: '版本', dataIndex: 'version', width: 70 },
            // FRC UI A06：时间「月日 时分」单行显示
            { title: '创建时间', dataIndex: 'createdAt', width: 110, render: (v: string) => fmtTime(v) },
          ]}
        />
      </Modal>

      <Drawer title="编排任务详情" open={detailOpen} onClose={() => setDetailOpen(false)} width={640}>
        {detail && (
          <>
            <Descriptions column={1} size="small" bordered>
              <Descriptions.Item label="报告名">{detail.agentName}</Descriptions.Item>
              <Descriptions.Item label="Agent ID">{detail.agentId}</Descriptions.Item>
              <Descriptions.Item label="类型">{detail.reportType}</Descriptions.Item>
              <Descriptions.Item label="状态">
                <Tag color={detail.status === 'published' ? 'green' : 'default'}>{detail.status}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="版本">{detail.version}</Descriptions.Item>
              <Descriptions.Item label="创建时间">{fmtTime(detail.createdAt)}</Descriptions.Item>
              <Descriptions.Item label="更新人">{detail.createdBy}</Descriptions.Item>
              <Descriptions.Item label="更新时间">{fmtTime(detail.updatedAt)}</Descriptions.Item>
            </Descriptions>
            <div style={{ marginTop: 16 }}>
              <Text strong>章节概览</Text>
              <div style={{ marginTop: 8 }}>
                {historyChapters.length === 0
                  ? <Text type="secondary" style={{ fontSize: 12 }}>无章节</Text>
                  : historyChapters.map((c, i) => <Tag key={i} color="blue" style={{ marginBottom: 4 }}>{c}</Tag>)}
              </div>
            </div>
            <div style={{ marginTop: 16 }}>
              <Text strong>Agent 定义 JSON</Text>
              <pre style={{
                marginTop: 8, maxHeight: 320, overflow: 'auto',
                background: 'var(--sem-divider)', padding: 12, borderRadius: 4,
                fontSize: 12, fontFamily: 'monospace', whiteSpace: 'pre-wrap',
              }}>
                {detail.definitionJson}
              </pre>
            </div>
            <Space style={{ marginTop: 16 }}>
              {detail.status === 'draft' && (
                <Button
                  type="primary" icon={<FormOutlined />}
                  onClick={() => {
                    if (!detail.definitionJson) {
                      message.error('该任务无定义数据，无法继续编排');
                      return;
                    }
                    onResume(detail);
                  }}
                >
                  继续编排
                </Button>
              )}
              <Button onClick={republish} icon={<ThunderboltOutlined />}>重新发布</Button>
              {detailFreeWriting ? (
                // 禁用而非隐藏：让用户看得出「这是有意不让删」，不是按钮丢了。
                // 外层 span 是 antd 的既有要求——disabled 的 Button 不派发鼠标事件，Tooltip 收不到 hover。
                <Tooltip title="自由写作智能体全局唯一，不可删除">
                  <span style={{ display: 'inline-block' }}>
                    <Button danger icon={<DeleteOutlined />} disabled>删除</Button>
                  </span>
                </Tooltip>
              ) : (
                <Popconfirm
                  title="删除该智能体"
                  description="将注销注册并删除其路由规则，不可恢复。"
                  okText="删除" okType="danger" cancelText="取消"
                  onConfirm={removeAgent}
                >
                  <Button danger icon={<DeleteOutlined />}>删除</Button>
                </Popconfirm>
              )}
            </Space>
          </>
        )}
      </Drawer>
    </>
  );
}
