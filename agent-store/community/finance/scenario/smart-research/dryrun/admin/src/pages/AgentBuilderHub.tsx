import { useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { Card, Row, Col, Space, Button } from 'antd';
import {
  ThunderboltOutlined, ApiOutlined,
  ExperimentOutlined, DatabaseOutlined, ArrowLeftOutlined, RobotOutlined,
} from '@ant-design/icons';
import McpManage from './McpManage';
import SkillManage from './SkillManage';
import ModelConfig from './ModelConfig';
import KnowledgeBase from './KnowledgeBase';
import AgentManage from './AgentManage';

const TAB_KEYS = ['agents', 'skills', 'mcp', 'models', 'knowledge'] as const;
type View = 'hub' | (typeof TAB_KEYS)[number];

// FRC UI A07：资源卡图标统一青绿 + 浅青绿底（原 Skill 紫 / MCP 青 / 模型金 / 知识库绿 各自为政）
const CARDS = [
  { view: 'agents', title: '智能体列表', desc: '查看、编辑与删除已发布的报告智能体', icon: <RobotOutlined /> },
  { view: 'skills', title: 'Skill 管理', desc: '管理写作 Skill（章节写作能力）', icon: <ThunderboltOutlined /> },
  { view: 'mcp', title: 'MCP 服务', desc: '管理 MCP 工具服务', icon: <ApiOutlined /> },
  { view: 'models', title: '模型配置', desc: '管理可用 LLM 模型', icon: <ExperimentOutlined /> },
  { view: 'knowledge', title: '知识库', desc: '管理检索知识库', icon: <DatabaseOutlined /> },
] as const;

export default function AgentBuilderHub() {
  // 支持 ?tab=skills|mcp|models|knowledge 深链（向导「去管理」等入口直跳对应资源页）
  const [searchParams, setSearchParams] = useSearchParams();
  const tabParam = searchParams.get('tab');
  const [view, setView] = useState<View>(TAB_KEYS.find((k) => k === tabParam) ?? 'hub');

  const goto = (v: View) => {
    setView(v);
    setSearchParams(v === 'hub' ? {} : { tab: v }, { replace: true });
  };

  if (view !== 'hub') {
    return (
      <div>
        <div style={{ marginBottom: 12 }}>
          <Button type="text" icon={<ArrowLeftOutlined />} onClick={() => goto('hub')}>
            返回资源管理
          </Button>
        </div>
        {view === 'agents' && <AgentManage />}
        {view === 'skills' && <SkillManage />}
        {view === 'mcp' && <McpManage />}
        {view === 'models' && <ModelConfig />}
        {view === 'knowledge' && <KnowledgeBase />}
      </div>
    );
  }

  return (
    <div>
      {/* FRC UI A07：标题字级增大、说明加深、下方间距增加 */}
      <div style={{ marginBottom: 20 }}>
        <h2 style={{ margin: 0, fontSize: 22, fontWeight: 700, color: 'var(--sem-text-strong)' }}>资源管理</h2>
        <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13, marginTop: 6 }}>
          管理报告智能体与其依赖的 Skill、MCP、模型与知识库
        </div>
      </div>
      <Row gutter={[16, 16]}>
        {CARDS.map((c) => (
          <Col xs={24} sm={12} lg={8} key={c.view}>
            <Card
              hoverable
              onClick={() => goto(c.view as View)}
              style={{ height: '100%', borderRadius: 8, border: '1px solid var(--sem-border)' }}
            >
              <Space direction="vertical" size="small" style={{ width: '100%' }}>
                <div style={{
                  width: 48, height: 48, borderRadius: 8,
                  background: 'var(--sem-primary-tint)',
                  display: 'flex', alignItems: 'center', justifyContent: 'center',
                }}>
                  <span style={{ fontSize: 24, color: 'var(--sem-primary)' }}>{c.icon}</span>
                </div>
                <div style={{ fontSize: 16, fontWeight: 600 }}>{c.title}</div>
                <div style={{ color: 'var(--sem-text-secondary)', fontSize: 13 }}>{c.desc}</div>
              </Space>
            </Card>
          </Col>
        ))}
      </Row>
    </div>
  );
}
