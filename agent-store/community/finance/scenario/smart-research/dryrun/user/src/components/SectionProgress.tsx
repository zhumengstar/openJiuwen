import React from 'react';
import { Tag, Typography } from 'antd';
import {
  CheckCircleOutlined, LoadingOutlined, ClockCircleOutlined,
} from '@ant-design/icons';

const { Text } = Typography;

/**
 * 节进度状态
 *   wait     — 等待中（灰色）
 *   process  — 正在起草（蓝色+旋转）
 *   finish   — 已完成（绿色+勾）
 *
 * 接口预留 X ThoughtChain 映射：
 *   { title, status } → ThoughtChain items[{ title, status: 'pending'|'loading'|'success' }]
 */
export interface SectionProgressItem {
  key: string;
  title: string;
  status: 'wait' | 'process' | 'finish';
  /** 可选：当前节已生成的内容预览 */
  content?: string;
}

export interface SectionProgressProps {
  sections: SectionProgressItem[];
  /** 是否正在流式输出（整体 loading 态） */
  loading?: boolean;
  style?: React.CSSProperties;
}

/**
 * 报告写作进度组件。
 * 用于显示 Pregel 工作流中每个节的起草状态。
 * 当后端 SSE 发送 pregel_node_start/chunk/end 事件时更新节状态。
 */
const SectionProgress: React.FC<SectionProgressProps> = ({ sections, loading, style }) => {
  if (!sections || sections.length === 0) {
    if (loading) {
      return (
        <div style={{ padding: '16px 0', textAlign: 'center', ...style }}>
          <LoadingOutlined style={{ fontSize: 18, color: 'var(--sem-primary)', marginRight: 8 }} spin />
          <Text type="secondary">正在准备报告...</Text>
        </div>
      );
    }
    return null;
  }

  return (
    <div style={{ padding: '8px 0', ...style }}>
      {sections.map((section) => {
        const icon = section.status === 'finish'
          ? <CheckCircleOutlined style={{ color: 'var(--sem-success)' }} />
          : section.status === 'process'
            ? <LoadingOutlined style={{ color: 'var(--sem-primary)' }} spin />
            : <ClockCircleOutlined style={{ color: 'var(--sem-border)' }} />;

        const tagColor = section.status === 'finish' ? 'success'
          : section.status === 'process' ? 'processing'
          : 'default';

        return (
          <div
            key={section.key}
            style={{
              display: 'flex',
              alignItems: 'flex-start',
              gap: 8,
              padding: '6px 0',
              borderBottom: '1px solid var(--sem-divider)',
            }}
          >
            <span style={{ marginTop: 2, flexShrink: 0 }}>{icon}</span>
            <div style={{ flex: 1, minWidth: 0 }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
                <Text strong style={{ fontSize: 13 }}>{section.title}</Text>
                <Tag color={tagColor} style={{ fontSize: 11, lineHeight: '18px' }}>
                  {section.status === 'finish' ? '完成' : section.status === 'process' ? '起草中' : '等待'}
                </Tag>
              </div>
              {section.content && (
                <Text
                  type="secondary"
                  style={{
                    fontSize: 12,
                    display: 'block',
                    marginTop: 4,
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-word',
                  }}
                >
                  {section.content.length > 120
                    ? section.content.slice(0, 120) + '...'
                    : section.content}
                </Text>
              )}
            </div>
          </div>
        );
      })}
    </div>
  );
};

export default SectionProgress;