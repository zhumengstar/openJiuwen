import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Table, Tag, Button, Tooltip, Popconfirm, Space, message } from 'antd';
import { ReloadOutlined, MessageOutlined, InfoCircleOutlined, EditOutlined, DeleteOutlined, BookOutlined } from '@ant-design/icons';
import PageContainer from '../components/PageContainer';
import { aggregateByBusinessAgent } from '../utils/agentLedger';
import { fetchAgents, deregisterAgent } from '../services/agent';
import { listAgents, deleteAgent } from '../services/agentBuilderApi';
import type { AgentDefSummary } from '../services/agentBuilderApi';
import { markTemplate } from '../services/agentTemplateApi';
import { fetchTokenStats } from '../services/resources';
import { agentStatusText, AGENT_STATUS_MAP } from '../utils/statusMap';
import type { AgentEntry } from '../types';

const STATUS_COLOR: Record<string, string> = { online: 'green', suspect: 'orange', dead: 'red', offline: 'default' };
const STATUS_TEXT: Record<string, string> = AGENT_STATUS_MAP;

/** 用户面前端地址（lead-agent 同源静态托管：static/user/ → /user/）。管理面部署在根路径 /。 */
const USER_APP_HOME = '/user/';

/** 精简列表：一行一个智能体（不按实例展开），隐藏调用/负载等运行指标，只留业务信息 + Token 消耗。 */
export default function AgentManage() {
  const nav = useNavigate();
  const [agents, setAgents] = useState<AgentEntry[]>([]);
  const [tokenByAgent, setTokenByAgent] = useState<Map<string, number>>(new Map());
  /** 自由写作智能体的 agentId 集（2026-10-09）：不可删除，按钮据此禁用。
   *  来源是 builder def 的 summary.freeWriting —— 运行时注册表 AgentEntry 没有这个标志。 */
  const [freeWritingIds, setFreeWritingIds] = useState<Set<string>>(new Set());
  const [loading, setLoading] = useState(true);

  const load = async () => {
    setLoading(true);
    const [all, ts, defs] = await Promise.all([
      fetchAgents(), fetchTokenStats(), listAgents().catch(() => [] as AgentDefSummary[]),
    ]);
    setAgents(all.filter((a) => a.status !== 'offline'));
    // 账本 agent_id 带执行角色前缀（writer-/deepagent-/collector-，见 utils/agentLedger）→
    // 先按业务智能体归集，否则 map 的键（带前缀）永远匹配不上注册表 agentId，整列显示「—」。
    setTokenByAgent(new Map(
      aggregateByBusinessAgent(ts?.byAgent || [], new Set(all.map((a) => a.agentId)))
        .map((a) => [a.agentId, a.tokens]),
    ));
    setFreeWritingIds(new Set(defs.filter((d) => d.freeWriting).map((d) => d.agentId)));
    setLoading(false);
  };
  useEffect(() => { load(); }, []);

  /** 编辑：找到该运行时智能体对应的向导定义，跳转向导回灌续编（?edit=<definitionId>） */
  const onEdit = async (r: AgentEntry) => {
    const defs = await listAgents().catch(() => []);
    const def = defs.find((d) => d.agentId === r.agentId);
    if (!def) {
      message.warning('该智能体非「智能体创建」编排生成，暂不支持编辑');
      return;
    }
    nav(`/agents?edit=${def.id}`);
  };

  /** 删除：有向导定义走三连删（注销注册+删路由规则+删定义），无定义（内置/子智能体）仅注销运行时注册 */
  const onDelete = async (r: AgentEntry) => {
    // 兜底：自由写作不可删（按钮已禁用，这里防按钮之外的触发路径）
    if (freeWritingIds.has(r.agentId)) {
      message.warning('自由写作智能体全局唯一，不可删除');
      return;
    }
    try {
      const defs = await listAgents().catch(() => [] as AgentDefSummary[]);
      const def = defs.find((d) => d.agentId === r.agentId);
      if (def) {
        await deleteAgent(def.id);
      } else {
        const ok = await deregisterAgent(r.agentId, r.endpoint);
        if (!ok) { message.error('注销失败，请重试'); return; }
      }
    } catch (err: any) {
      // 后端对「不允许删」返回 409（不是 500），消息原样带出
      message.error(err?.response?.data?.error || err?.message || '删除失败');
      return;
    }
    message.success('已删除');
    load();
  };

  /** 标记为模板：仅框架构建且已发布的智能体（有 agent_definitions 行 + status=published） */
  const onMarkTemplate = async (r: AgentEntry) => {
    // 兜底：自由写作不可作模板（模板的用途是新建，而它全局唯一不允许新建）
    if (freeWritingIds.has(r.agentId)) {
      message.warning('自由写作智能体全局唯一，不能作模板新建');
      return;
    }
    try {
      const defs = await listAgents().catch(() => []);
      const def = defs.find((d) => d.agentId === r.agentId && d.status === 'published');
      if (!def) {
        message.warning('仅已发布智能体支持标记为模板');
        return;
      }
      await markTemplate(def.id);
      message.success('已标记为模板，可在「智能体创建 → 自定义模板」中选用');
    } catch (err: any) {
      message.error(err?.response?.data?.error || err?.message || '标记失败');
    }
  };

  const columns: any[] = [
    {
      title: '报告智能体', dataIndex: 'displayName', width: 200,
      render: (v: string) => <strong>{v}</strong>,
    },
    { title: '版本', dataIndex: 'version', width: 90, render: (v: string) => v || null },
    { title: '状态', dataIndex: 'status', width: 90, render: (s: string) => <Tag color={STATUS_COLOR[s]}>{STATUS_TEXT[s] || s}</Tag> },
    {
      title: (
        <span>
          消耗Token{' '}
          <Tooltip title="近 7 天该智能体 LLM 调用 Token 累计（token_usage 统计，仅含代理通道，直连调用未计入）">
            <InfoCircleOutlined style={{ color: 'var(--sem-text-secondary)' }} />
          </Tooltip>
        </span>
      ),
      width: 130,
      align: 'right' as const,
      // 默认按消耗 Token 降序，可点击表头切换升/降序
      sorter: (a: AgentEntry, b: AgentEntry) => (tokenByAgent.get(a.agentId) || 0) - (tokenByAgent.get(b.agentId) || 0),
      defaultSortOrder: 'descend' as const,
      render: (_: any, r: AgentEntry) => {
        const tokens = tokenByAgent.get(r.agentId);
        return tokens != null ? tokens.toLocaleString() : <span style={{ color: 'var(--sem-text-secondary)' }}>—</span>;
      },
    },
    {
      // FRC UI A08：描述列去省略号，占满剩余宽度自然换行完整显示
      title: '描述', dataIndex: 'description',
      render: (v: string) => v || <span style={{ color: 'var(--sem-text-secondary)' }}>未填写</span>,
    },
    {
      title: '操作', width: 200,
      render: (_: any, r: AgentEntry) => (
        <Space size={4}>
          <Tooltip title="新开该智能体的写作会话（跳转用户面）">
            {/* 带参跳转：用户面识别 startAgent 后新开三栏写作会话直接绑定该智能体（等同欢迎页@agent），
                不裸跳 /user/（会被 persist 恢复成最近会话） */}
            <Button size="small" icon={<MessageOutlined />} onClick={() => {
              window.location.href = `${USER_APP_HOME}?startAgent=${encodeURIComponent(r.agentId)}&startAgentName=${encodeURIComponent(r.displayName || '')}`;
            }}>对话</Button>
          </Tooltip>
          <Tooltip title="编辑">
            <Button size="small" icon={<EditOutlined />} onClick={() => onEdit(r)} />
          </Tooltip>
          {r.endpoint?.startsWith('internal://example.internal/') && !freeWritingIds.has(r.agentId) && (
            // 自由写作不给「标记为模板」：模板的用途是「用它新建一个智能体」，而自由写作全局唯一、
            // 不允许新建 —— 选了它只会在预热 build 时被 409 拒。直接不提供入口，省掉一条死路。
            <Tooltip title="标记为模板（已发布智能体可作模板复用）">
              <Button size="small" icon={<BookOutlined />} onClick={() => onMarkTemplate(r)} />
            </Tooltip>
          )}
          {freeWritingIds.has(r.agentId) ? (
            // 禁用而非隐藏：让用户看得出「有意不让删」。外层 span 是 antd 的既有要求——
            // disabled 的 Button 不派发鼠标事件，Tooltip 收不到 hover。
            <Tooltip title="自由写作智能体全局唯一，不可删除">
              <span style={{ display: 'inline-block' }}>
                <Button size="small" danger icon={<DeleteOutlined />} disabled />
              </span>
            </Tooltip>
          ) : (
            <Popconfirm
              title="删除该智能体"
              description="将注销注册；向导创建的还会删除其路由规则与定义，不可恢复。"
              okText="删除" okType="danger" cancelText="取消"
              onConfirm={() => onDelete(r)}
            >
              <Button size="small" danger icon={<DeleteOutlined />} />
            </Popconfirm>
          )}
        </Space>
      ),
    },
  ];

  return (
    <PageContainer
      title="智能体列表"
      extra={<Button icon={<ReloadOutlined />} onClick={load}>刷新</Button>}
    >
      <Table
        loading={loading} dataSource={agents} rowKey="endpoint" size="small"
        tableLayout="fixed"
        pagination={{ pageSize: 10, showSizeChanger: true, pageSizeOptions: ['10', '20', '50'], showTotal: (t) => `共 ${t} 个智能体` }}
        columns={columns}
      />
    </PageContainer>
  );
}
