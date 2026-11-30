import { Result, Tag } from 'antd';

/**
 * 成功页（第 3 步后的 sentinel）：发布完成提示。
 * 动作按钮（去对话页试用 / 返回修改 / 创建新的）统一放在向导底部操作栏。
 */

interface Props {
  name: string;
  agentId?: string;
}

export default function StepSuccess({ name, agentId }: Props) {
  return (
    <Result
      status="success"
      title="智能体发布成功！"
      subTitle={
        <div>
          <p>智能体 <Tag color="blue">{name}</Tag> 已发布并注册路由</p>
          {agentId && <p style={{ color: 'var(--sem-text-secondary)', fontSize: 13 }}>Agent ID: {agentId}</p>}
          <p style={{ color: 'var(--sem-text-secondary)', fontSize: 13 }}>
            现在可以在对话页选择该智能体进行报告写作；也可随时从「历史编排」继续维护。
          </p>
        </div>
      }
    />
  );
}
