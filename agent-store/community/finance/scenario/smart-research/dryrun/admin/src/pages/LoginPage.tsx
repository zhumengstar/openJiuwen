import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { Form, Input, Button, message, Typography } from 'antd';
import { UserOutlined, LockOutlined } from '@ant-design/icons';
import { login } from '../services/auth';

const { Title, Text } = Typography;

/**
 * admin 登录页 — 统一登录入口（与 user 端同接口、同 localStorage key）。
 * 登录后按角色跳：admin → 管理后台首页（/）；非 admin（含多岗业务用户）→ 用户端（/user/）。
 * 非 admin 业务用户登录时后端返回 selectRoleRequired，跳 user 端登录。
 */
export default function LoginPage() {
  const [loading, setLoading] = useState(false);
  const nav = useNavigate();

  const onFinish = async (values: { username: string; password: string }) => {
    setLoading(true);
    try {
      const result = await login(values.username, values.password);
      if (result.type === 'selectRole') {
        // 非 admin 业务用户 → 交 user 端登录
        message.info('该账号为业务用户，已跳转用户端登录');
        window.location.href = '/user/';
        return;
      }
      const session = result.session;
      message.success(`欢迎，${session.username}`);
      // admin → 管理后台首页；非 admin（单岗业务用户）→ 用户端
      if (session.roleId === 'admin') {
        nav('/', { replace: true });
      } else {
        window.location.href = '/user/';
      }
    } catch (e: any) {
      message.error(e.message || '登录失败');
    } finally {
      setLoading(false);
    }
  };

  return (
    <div style={{ minHeight: '100vh', display: 'flex', alignItems: 'center', justifyContent: 'center', background: 'linear-gradient(135deg, #f8fbff 0%, #eef2ff 100%)' }}>
      <div style={{ width: 380, background: '#fff', padding: '40px 40px 28px', borderRadius: 12, boxShadow: '0 4px 24px rgba(0,0,0,0.08)' }}>
        <Title level={3} style={{ marginBottom: 4 }}>管理后台</Title>
        <Text type="secondary" style={{ fontSize: 14 }}>金融研调报告工具 · 管理员登录</Text>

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
          演示环境请使用 demo_user 登录，密码由部署方单独提供，请勿写入仓库或前端代码
        </div>

        <div style={{ textAlign: 'center', marginTop: 8 }}>
          <a href="/user/" style={{ fontSize: 13, color: 'var(--sem-text-secondary)' }}>用户端 →</a>
        </div>
      </div>
    </div>
  );
}
