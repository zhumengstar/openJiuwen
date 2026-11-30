import { useState, useEffect } from 'react';
import { Card, Tag, Empty, Spin, Typography, Button } from 'antd';
import { ToolOutlined, ApiOutlined, ThunderboltOutlined, DatabaseOutlined, DownloadOutlined } from '@ant-design/icons';
import { fetchSkills, fetchMcps, fetchKbs, fetchTools } from '../services/resources';

const { Title } = Typography;

type ResourceType = 'skill' | 'mcp' | 'tool' | 'kb';

const META: Record<ResourceType, { title: string; icon: any; fetch: () => Promise<any[]> }> = {
  skill: { title: '技能', icon: <ThunderboltOutlined />, fetch: fetchSkills },
  mcp: { title: 'MCP 服务', icon: <ApiOutlined />, fetch: fetchMcps },
  tool: { title: '工具', icon: <ToolOutlined />, fetch: fetchTools },
  kb: { title: '知识库', icon: <DatabaseOutlined />, fetch: fetchKbs },
};

/** 资源展示页（技能/MCP/工具/知识库，只读卡片列表，空态展示）。不区分岗位——所有用户看全部资源。 */
export default function ResourcesPage({ type }: { type: ResourceType }) {
  const meta = META[type];
  const [list, setList] = useState<any[] | null>(null);

  useEffect(() => {
    setList(null);
    meta.fetch().then(setList);
  }, [type]);

  return (
    <div style={{ padding: '24px 32px', maxWidth: 1000, margin: '0 auto' }}>
      <Title level={4} style={{ marginBottom: 16 }}>
        {meta.icon} {meta.title}
        <span style={{ fontSize: 13, color: 'var(--sem-text-secondary)', fontWeight: 400, marginLeft: 8 }}>
          · 全部可见
        </span>
      </Title>

      {list === null ? (
        <div style={{ textAlign: 'center', padding: 80 }}><Spin /></div>
      ) : list.length === 0 ? (
        <Empty description={`暂无${meta.title}`} style={{ marginTop: 80 }} />
      ) : (
        <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fill, minmax(280px, 1fr))', gap: 16 }}>
          {list.map((item) => (
            <Card key={item.name || item.id} bordered={false} style={{ borderRadius: 8 }} hoverable>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 8 }}>
                <span style={{ fontSize: 16, fontWeight: 600 }}>{item.name || item.id}</span>
                {'status' in item && item.status && (
                  <Tag color={item.status === 'published' || item.status === 'connected' || item.status === 'active' ? 'green' : 'default'} style={{ fontSize: 11 }}>
                    {item.status === 'connected' ? '已连接' : item.status === 'published' ? '已发布' : item.status === 'active' ? '可用' : item.status}
                  </Tag>
                )}
                {'enabled' in item && (
                  <Tag color={item.enabled ? 'green' : 'default'} style={{ fontSize: 11 }}>
                    {item.enabled ? '已启用' : '未启用'}
                  </Tag>
                )}
              </div>
              <div style={{ fontSize: 13, color: 'var(--sem-text-secondary)', minHeight: 40 }}>
                {item.description || item.desc || '暂无描述'}
              </div>
              {'transport' in item && (
                <div style={{ marginTop: 8 }}>
                  <Tag style={{ fontSize: 11 }}>{item.transport}</Tag>
                </div>
              )}
              {'storeType' in item && (
                <div style={{ marginTop: 8 }}>
                  <Tag style={{ fontSize: 11 }}>{item.storeType}</Tag>
                  {item.docCount > 0 && <Tag style={{ fontSize: 11 }}>{item.docCount} 文档</Tag>}
                </div>
              )}
              {'agentIds' in item && item.agentIds?.length > 0 && (
                <div style={{ marginTop: 8, fontSize: 11, color: 'var(--sem-text-secondary)' }}>
                  归属智能体：{item.agentIds.join('、')}
                </div>
              )}
              {/* 工具：下载按钮(给人下载,后端 /api/tools/{name}/download) */}
              {type === 'tool' && item.downloadUrl && (
                <div style={{ marginTop: 8 }}>
                  <Button size="small" type="primary" icon={<DownloadOutlined />} href={item.downloadUrl}>
                    下载{item.fileType ? ` (${item.fileType})` : ''}
                  </Button>
                </div>
              )}
            </Card>
          ))}
        </div>
      )}
    </div>
  );
}
