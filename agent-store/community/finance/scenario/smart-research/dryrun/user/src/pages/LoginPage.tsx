import { useEffect, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Form, Input, Button, message, Typography, Spin } from 'antd';
import { UserOutlined, LockOutlined, RobotOutlined, ThunderboltOutlined, ApiOutlined, DatabaseOutlined } from '@ant-design/icons';
import { login } from '../services/auth';
import { version as APP_VERSION } from '../../package.json';
import { useAppStore } from '../store/appStore';
import { useConversationStore } from '../store/conversationStore';
import { fetchPlatformStats, type PlatformStats } from '../services/resources';

const { Title, Text } = Typography;

/** 登录页 — 左右分屏。左：品牌叙事；右：登录表单。登录后按角色跳：admin→管理后台，业务→用户聊天主页。
*  多岗位用户：第一步登录返回 selectRole → 自动用第一个岗位重登（用户无感，不弹选岗 Modal）。 */
export default function LoginPage() {
  const [loading, setLoading] = useState(false);
  const [stats, setStats] = useState<PlatformStats | null>(null);
  const nav = useNavigate();
  const setSessionState = useAppStore((s) => s.setSessionState);
  const initAppData = useAppStore((s) => s.initAppData);

  // 加载平台统计（登录页左栏展示五类资源计数，PUBLIC 无需登录）
  useEffect(() => { fetchPlatformStats().then(setStats); }, []);

  /** 实际登录逻辑：不区分岗位——多岗用户自动用第一个岗位进入（不弹选择）。 */
  const doLogin = async (username: string, password: string, roleId?: string) => {
    const result = await login(username, password, roleId);
    if (result.type === 'selectRole') {
      // 多岗位：自动用第一个岗位重登（去岗位化，不弹选择 Modal）
      const firstRoleId = result.roles[0]?.id;
      if (!firstRoleId) throw new Error('账号未绑定可用岗位');
      return doLogin(username, password, firstRoleId);
    }
    const session = result.session;
    setSessionState(session);
    await initAppData();
    await useConversationStore.getState().initThreads();
    message.success(`欢迎，${session.username}`);
    // 按角色跳转：admin → 管理后台（根 /），业务角色 → 用户聊天主页（user 的 /）
    if (session.roleId === 'admin') {
      window.location.href = '/';
    } else {
      nav('/', { replace: true });
    }
  };

  const onFinish = async (values: { username: string; password: string }) => {
    setLoading(true);
    try {
      await doLogin(values.username, values.password);
    } catch (e: any) {
      message.error(e.message || '登录失败');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div style={{ minHeight: '100vh', display: 'flex' }}>
      {/* 左栏：品牌叙事 */}
      <div style={{
        flex: 1, padding: '64px 72px', background: 'linear-gradient(135deg, #f4f8f7 0%, #eaf1f0 100%)',
        display: 'flex', flexDirection: 'column', justifyContent: 'center',
      }}>
{/* FRC UI 2026-10-08：青绿英文眉题 + 主标题放大 + 副标题加深，标题区三级分层 */}
        <div style={{ display: 'flex', alignItems: 'center', gap: 8, marginBottom: 10 }}>
          <span style={{ fontSize: 13, fontWeight: 600, color: 'var(--sem-primary)', letterSpacing: 1.5 }}>FIN-REPORT-CREATOR</span>
          <span style={{ fontSize: 11, fontWeight: 600, letterSpacing: 0.5, color: 'var(--sem-primary)', background: 'var(--sem-primary-tint)', borderRadius: 999, padding: '1px 8px' }}>v{APP_VERSION}</span>
        </div>
        <Title level={2} style={{ marginBottom: 4, fontSize: 34 }}>金融研调报告工具</Title>
        <Text style={{ fontSize: 14, color: 'var(--sem-text-secondary)' }}>Powered by openJiuwen</Text>

        {/* 平台资源统计（DB 真实数据，PUBLIC 接口拉取） */}
        <div style={{ marginTop: 24, maxWidth: 520 }}>
          {!stats ? (
            <Spin size="small" />
          ) : (
            <div style={{ display: 'grid', gridTemplateColumns: 'repeat(4, 1fr)', gap: 10 }}>
              {[
                { icon: <RobotOutlined />, label: '智能体', count: stats.agents.count },
                { icon: <ThunderboltOutlined />, label: '技能', count: stats.skills.count },
                { icon: <ApiOutlined />, label: 'MCP', count: stats.mcps.count },
                { icon: <DatabaseOutlined />, label: '知识库', count: stats.kbs.count },
              ].map((it) => (
                <div key={it.label} style={{ background: '#fff', borderRadius: 8, padding: '14px 8px', textAlign: 'center', border: '1px solid var(--sem-border)' }}>
                  <div style={{ color: 'var(--sem-primary)', fontSize: 18 }}>{it.icon}</div>
                  <div style={{ fontSize: 22, fontWeight: 700, color: 'var(--sem-text-strong)', lineHeight: 1.2, marginTop: 4 }}>{it.count}</div>
                  <div style={{ fontSize: 12, color: 'var(--sem-text-secondary)' }}>{it.label}</div>
                </div>
              ))}
            </div>
          )}
        </div>

        <div style={{ margin: '32px 0 0', color: 'var(--sem-text-secondary)', fontSize: 15, lineHeight: 1.8, maxWidth: 480 }}>
          配置即发布，编排即上线。三步搭建智能体，多源检索、分章撰写、溯源质检全链路自动化，从 SOP 描述到可交付的研调报告 —— 始于金融研调工具 Fin-Report-Creator。
        </div>
      </div>

      {/* 右栏：登录表单（放大，占满高度居中；FRC UI 2026-10-08：表单列加宽，整体右移） */}
      <div style={{
        flex: '0 0 520px', display: 'flex', flexDirection: 'column',
        alignItems: 'center', justifyContent: 'center', background: '#fff', padding: '0 60px',
      }}>
        <div style={{ width: '100%', maxWidth: 400 }}>
          <Title level={3} style={{ marginBottom: 4 }}>欢迎回来</Title>
<Text style={{ fontSize: 14, color: 'var(--sem-text-secondary)' }}>登录金融研调报告工具</Text>

          <Form onFinish={onFinish} size="large" style={{ marginTop: 28 }} initialValues={{ username: '', password: '' }}>
            <Form.Item name="username" rules={[{ required: true, message: '请输入用户名' }]}>
              <Input prefix={<UserOutlined />} placeholder="用户名" autoFocus />
            </Form.Item>
            <Form.Item name="password" rules={[{ required: true, message: '请输入密码' }]}>
              <Input.Password prefix={<LockOutlined />} placeholder="密码" />
            </Form.Item>
            <Form.Item style={{ marginBottom: 0 }}>
              <Button type="primary" htmlType="submit" loading={loading} block size="large">登录</Button>
            </Form.Item>
          </Form>

          <div style={{ color: 'var(--sem-text-secondary)', fontSize: 12, lineHeight: 2, textAlign: 'center', marginTop: 20, padding: '12px 0', borderTop: '1px solid var(--sem-divider)' }}>
            演示环境请使用平台分配的账号
          </div>
        </div>
      </div>
    </div>
  );
}
