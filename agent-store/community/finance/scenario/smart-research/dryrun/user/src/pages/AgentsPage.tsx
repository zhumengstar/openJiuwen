import { useNavigate } from 'react-router-dom';
import { Card, Tag, Empty, Typography, Button } from 'antd';
import { MessageOutlined } from '@ant-design/icons';
import { useAppStore } from '../store/appStore';
import { useConversationStore } from '../store/conversationStore';
import AgentIcon from '../components/AgentIcon';

const { Title } = Typography;

/** 智能体列表页 — 卡片清晰布局：图标+名称+状态 / 描述 / 标签 / 对话按钮。 */
export default function AgentsPage() {
  const nav = useNavigate();
  const { agents } = useAppStore();
  const { createThread, setCurrentThread, upsertThread } = useConversationStore();

  const startChat = (agentId: string) => {
    const agent = agents.find((a) => a.agentId === agentId);
    if (!agent) return;
    // 2026-09-07 调整：对话按钮一律新开该智能体的全新会话直接进其视图（writing 碎片=三栏式写作页），
    // 不复用最近会话（原"继续对话复用 conversationId"取消——被打断的报告仍可从侧栏历史会话进入，
    // reportRecovery 断线恢复机制按会话维度照常生效）；发消息直连该 agent 不走意图识别
    // （sendConversation 对已绑定 agent_type 的会话带 agentType 直连）。
    const t = createThread();
    t.agent_type = agentId;
    t.agent_name = agent.displayName;
    upsertThread(t);
    setCurrentThread(t.id);
    nav('/');  // MainView 读 currentThreadId 显示该智能体视图
  };

  return (
    <div style={{ height: '100%', boxSizing: 'border-box', overflowY: 'auto', padding: '24px 32px' }}>
      <div style={{ maxWidth: 1100, margin: '0 auto' }}>
      {/* FRC UI U05/G01：标题与数量分层 + 页头说明 */}
      <Title level={4} style={{ margin: 0 }}>智能体</Title>
      <div style={{ fontSize: 13, color: 'var(--sem-text-secondary)', marginTop: 6, marginBottom: 16 }}>
        共 {agents.length} 个 · 选择智能体，开始新的研调对话。
      </div>

      {agents.length === 0 ? (
        // 空态：图放大 + 提示文字加深（.ant-empty-description 全局规则）
        <Empty description="暂无可用智能体" styles={{ image: { height: 120 } }} style={{ marginTop: 80 }} />
      ) : (
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(300px, 1fr))', gap: 16 }}>
          {agents.map((agent) => {
            return (
              <Card
                key={agent.agentId}
                bordered={false}
                // FRC UI U05：卡片明确细边框 + 更大内间距
                style={{ borderRadius: 8, display: 'flex', flexDirection: 'column', border: '1px solid var(--sem-border)' }}
                bodyStyle={{ display: 'flex', flexDirection: 'column', height: '100%', padding: 20 }}
                hoverable
              >
                {/* 头部：图标 + 名称 + 在线状态 */}
                <div style={{ display: 'flex', alignItems: 'center', gap: 12, marginBottom: 12 }}>
                  <AgentIcon displayName={agent.displayName} color_family={agent.color_family} size={44} />
                  <div style={{ flex: 1, minWidth: 0 }}>
                    <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
                      <span style={{ fontSize: 16, fontWeight: 600, overflow: 'hidden', textOverflow: 'ellipsis', whiteSpace: 'nowrap' }}>{agent.displayName}</span>
                      <Tag color={agent.status === 'online' ? 'green' : 'default'} style={{ fontSize: 11, margin: 0, flexShrink: 0 }}>
                        {agent.status === 'online' ? '在线' : '离线'}
                      </Tag>
                    </div>
                    <div style={{ fontSize: 11, color: 'var(--sem-text-tertiary)', marginTop: 2 }}>{agent.agentId}</div>
                  </div>
                </div>

                {/* 描述 */}
                <div style={{ fontSize: 13, color: 'var(--sem-text-secondary)', lineHeight: 1.6, minHeight: 42, marginBottom: 12, flex: 1 }}>
                  {agent.short_desc || agent.description || '暂无描述'}
                </div>

                {/* 标签 */}
                {(agent.tags?.length ?? 0) > 0 && (
                  <div style={{ marginBottom: 12, display: 'flex', gap: 4, flexWrap: 'wrap' }}>
                    {(agent.tags || []).slice(0, 4).map((t) => (
                      <Tag key={t} style={{ borderRadius: 4, fontSize: 11, margin: 0, background: 'var(--sem-divider)', color: 'var(--sem-text-strong)', borderColor: 'var(--sem-border)' }}>{t}</Tag>
                    ))}
                  </div>
                )}

                {/* 操作按钮（独立底部，不混内容）；FRC UI U05：统一青绿、加高点击区域 */}
                <Button
                  type="primary"
                  size="large"
                  block
                  icon={<MessageOutlined />}
                  onClick={() => startChat(agent.agentId)}
                  disabled={agent.status !== 'online'}
                >
                  对话
                </Button>
              </Card>
            );
          })}
        </div>
      )}
      </div>
    </div>
  );
}
