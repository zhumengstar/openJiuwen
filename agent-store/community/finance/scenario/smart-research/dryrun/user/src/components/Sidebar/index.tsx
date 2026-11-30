import { useState } from 'react';
import { Layout, Button, Avatar, Tooltip } from 'antd';
import {
  MessageOutlined, LogoutOutlined, RobotOutlined, DesktopOutlined, ThunderboltOutlined,
  MenuFoldOutlined, MenuUnfoldOutlined,
} from '@ant-design/icons';
import { useNavigate, useLocation } from 'react-router-dom';
import { useAppStore } from '../../store/appStore';
import { useConversationStore } from '../../store/conversationStore';
import ThreadList from './ThreadList';

const { Sider } = Layout;

/** 管理面地址（lead-agent 同源静态托管：管理面部署在根路径 /，本应用在 /user/ 子路径）。 */
const ADMIN_APP_HOME = '/';

/**
 * 左侧公共侧栏 — 固定不随视图切换重载。
 * 菜单：聊天 / 智能体（其余技能/MCP/工具/知识库已屏蔽，历史会话在下方）。
 * 不区分岗位——所有用户用同一套资源，不显示岗位名/切换。
 * FRC UI 2026-10-08：顶部改品牌区（产品名+英文眉题）+ 带边框收起/展开按钮（替代骑缝圆钮）；
 * 导航选中态青绿浅底块、间距增大；底部独立账户区（青绿头像+退出登录）。收缩状态存 localStorage。
 */
const COLLAPSED_KEY = 'user_sidebar_collapsed';

export default function Sidebar() {
  const nav = useNavigate();
  const location = useLocation();
  const { session, agents, logout } = useAppStore();
  const { currentThreadId, setCurrentThread } = useConversationStore();
  const [collapsed, setCollapsed] = useState(() => localStorage.getItem(COLLAPSED_KEY) === '1');

  const onCollapse = (c: boolean) => {
    setCollapsed(c);
    localStorage.setItem(COLLAPSED_KEY, c ? '1' : '0');
  };

  // 点「聊天」= 清空当前会话回欢迎页（不建空会话，发消息才创建）
  const onChat = () => {
    setCurrentThread(null);
    nav('/');
  };

  const menuItems = [
    { icon: <MessageOutlined />, label: '聊天', onClick: onChat, active: location.pathname === '/' },
    { icon: <RobotOutlined />, label: '智能体', path: '/agents', active: location.pathname.startsWith('/agents') },
    { icon: <ThunderboltOutlined />, label: '我的模型', path: '/models', active: location.pathname.startsWith('/models') },
  ];

  return (
    <Sider
      collapsible
      collapsed={collapsed}
      onCollapse={onCollapse}
      trigger={null}
      width={240}
      collapsedWidth={64}
      theme="light"
      style={{ height: '100vh', borderRight: '1px solid var(--sem-divider)', flexShrink: 0, overflow: 'visible', position: 'relative' }}
    >
      <div style={{ display: 'flex', flexDirection: 'column', height: '100%' }}>
        {/* 顶部：品牌区（产品名+英文眉题）+ 带边框收起/展开按钮。height:64 与 MainView 两栏标题栏对齐 */}
        <div style={{ height: 64, boxSizing: 'border-box', padding: collapsed ? 0 : '0 12px 0 16px', borderBottom: '1px solid var(--sem-divider)', display: 'flex', alignItems: 'center', justifyContent: collapsed ? 'center' : 'space-between', gap: 8 }}>
          {!collapsed && (
            <div style={{ overflow: 'hidden', flex: 1, minWidth: 0 }}>
              <div style={{ fontSize: 14, fontWeight: 700, color: 'var(--sem-text-strong)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>金融研调报告工具</div>
              <div style={{ fontSize: 10, fontWeight: 500, color: 'var(--sem-primary)', letterSpacing: 0.8, whiteSpace: 'nowrap' }}>FIN-REPORT-CREATOR</div>
            </div>
          )}
          <Tooltip title={collapsed ? '展开侧栏' : '收起侧栏'} placement="right">
            <Button
              type="text"
              size="small"
              icon={collapsed ? <MenuUnfoldOutlined /> : <MenuFoldOutlined />}
              onClick={() => onCollapse(!collapsed)}
              style={{
                flexShrink: 0,
                border: '1px solid var(--sem-border)', borderRadius: 6,
                color: 'var(--sem-text-secondary)',
              }}
            />
          </Tooltip>
        </div>

        {/* 导航菜单（聊天/智能体/我的模型）：选中青绿浅底块，间距增大；收缩时仅图标+右侧悬浮提示 */}
        <div style={{ padding: '12px 8px', display: 'flex', flexDirection: 'column', gap: 4 }}>
          {menuItems.map((it) => {
            const btn = (
              <Button
                key={it.label}
                type="text"
                icon={it.icon}
                block
                style={{
                  textAlign: 'left', justifyContent: collapsed ? 'center' : 'flex-start',
                  paddingInline: collapsed ? 0 : undefined,
                  height: 38, borderRadius: 8,
                  background: it.active ? 'var(--sem-primary-tint)' : 'transparent',
                  color: it.active ? 'var(--sem-primary)' : 'var(--sem-text-strong)',
                  fontWeight: it.active ? 600 : 400,
                }}
                onClick={it.onClick || (() => nav(it.path!))}
              >
                {collapsed ? '' : it.label}
              </Button>
            );
            return collapsed ? <Tooltip key={it.label} title={it.label} placement="right">{btn}</Tooltip> : btn;
          })}
        </div>

        {/* 历史会话列表（仅聊天相关；收缩时隐藏列表留白） */}
        <div style={{ flex: 1, overflow: 'auto', borderTop: '1px solid var(--sem-divider)', paddingTop: 4 }}>
          {!collapsed && (
            <>
              <div style={{ padding: '4px 16px 2px', fontSize: 11, color: 'var(--sem-text-secondary)', fontWeight: 600 }}>历史会话</div>
              <ThreadList currentId={currentThreadId} agents={agents} />
            </>
          )}
        </div>

        {/* 底部：独立账户区——青绿头像+用户名（展开态）、退出登录（admin 另有"访问后台"直达管理面） */}
        <div style={{
          padding: '8px 8px', borderTop: '1px solid var(--sem-divider)',
          display: 'flex', flexDirection: 'column', gap: 4,
        }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: 8, justifyContent: collapsed ? 'center' : 'flex-start', padding: collapsed ? '4px 0' : '4px 8px' }}>
            <Avatar size={collapsed ? 28 : 30} style={{ background: 'var(--sem-primary)', flexShrink: 0, fontSize: 13 }}>
              {(session?.username || '?').slice(0, 1)}
            </Avatar>
            {!collapsed && (
              <div style={{ overflow: 'hidden', flex: 1, minWidth: 0 }}>
                <div style={{ fontSize: 13, fontWeight: 600, color: 'var(--sem-text-strong)', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' }}>
                  {session?.username || '未登录'}
                </div>
              </div>
            )}
          </div>
          <div style={{ display: 'flex', flexDirection: collapsed ? 'column' : 'row', gap: 2 }}>
            <Tooltip title="退出登录" placement="right">
              <Button type="text" icon={<LogoutOutlined />} style={{ flex: 1, textAlign: 'left', justifyContent: collapsed ? 'center' : 'flex-start', paddingInline: collapsed ? 0 : undefined }} onClick={logout}>
                {collapsed ? '' : '退出登录'}
              </Button>
            </Tooltip>
            {session?.username === 'admin' && (
              <Tooltip title="访问后台" placement={collapsed ? 'right' : 'top'}>
                <Button
                  type="text" icon={<DesktopOutlined />}
                  style={{ justifyContent: collapsed ? 'center' : 'flex-start', textAlign: 'left', paddingInline: collapsed ? 0 : undefined, color: 'var(--sem-primary)' }}
                  onClick={() => window.open(ADMIN_APP_HOME, '_blank')}
                >
                  {collapsed ? '' : '访问后台'}
                </Button>
              </Tooltip>
            )}
          </div>
        </div>
      </div>
    </Sider>
  );
}
