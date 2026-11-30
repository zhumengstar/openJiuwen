import React, { useState } from 'react';
import { Outlet, Link, useLocation, useNavigate } from 'react-router-dom';
import {
  LayoutDashboard,
  Briefcase,
  ArrowLeftRight,
  TrendingUp,
  Scale,
  Wallet,
  FileText,
  Menu,
  X,
  ChevronLeft,
  ChevronRight,
  ChevronDown,
  Settings,
  LogOut,
  UserCog,
  ListOrdered,
  User,
} from 'lucide-react';
import { clsx } from 'clsx';
import authService from '../services/authService';

interface SubMenuItem {
  path: string;
  label: string;
}

interface MenuItem {
  path: string;
  icon: React.ElementType;
  label: string;
  subMenu?: SubMenuItem[];
}

// 根据角色获取菜单
const getMenuItems = (role: string | undefined): MenuItem[] => {
  const baseMenu: MenuItem[] = [
    { path: '/', icon: LayoutDashboard, label: '首页仪表盘' },
    { path: '/portfolios', icon: Briefcase, label: '投资组合管理' },
    { path: '/transactions', icon: ArrowLeftRight, label: '交易管理' },
    { path: '/valuations', icon: TrendingUp, label: '估值管理' },
    { path: '/pension-payments', icon: Wallet, label: '养老金支付' },
    { path: '/reports', icon: FileText, label: '报表中心' },
  ];
  
  // 管理员、会计经办员可以看到对账管理
  if (role === 'admin' || role === 'accountant') {
    baseMenu.push({
      path: '/reconciliations',
      icon: Scale,
      label: '对账管理',
      subMenu: [
        { path: '/reconciliations', label: '对账记录' },
        { path: '/reconciliations/position', label: '头寸核对' },
      ]
    });
  }
  
  // 管理员、指令管理员可以看到我的指令
  if (role === 'admin' || role === 'instruction_admin') {
    baseMenu.push({ path: '/instructions', icon: ListOrdered, label: '我的指令' });
  }
  
  return baseMenu;
};

const MainLayout: React.FC = () => {
  const [collapsed, setCollapsed] = useState(false);
  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [showUserMenu, setShowUserMenu] = useState(false);
  const [expandedMenu, setExpandedMenu] = useState<string | null>('对账管理');
  const location = useLocation();
  const navigate = useNavigate();
  
  const currentUser = authService.getCachedUser();
  
  // 根据角色获取菜单
  const menuItems = getMenuItems(currentUser?.role);

  const handleLogout = async () => {
    try {
      await authService.logout();
    } catch (error) {
      console.error('登出失败:', error);
    }
    navigate('/login');
  };

  const getRoleName = (role: string | undefined) => {
    const roleMap: Record<string, string> = {
      admin: '系统管理员',
      instruction_admin: '指令管理员',
      accountant: '会计经办员',
    };
    return roleMap[role || ''] || role || '未知';
  };

  return (
    <div className="min-h-screen bg-gray-50">
      {/* Mobile Header */}
      <div className="lg:hidden fixed top-0 left-0 right-0 h-16 bg-[#1a365d] text-white z-40 flex items-center justify-between px-4">
        <div className="flex items-center space-x-3">
          <div className="w-8 h-8 bg-white/20 rounded-lg flex items-center justify-center font-bold">
            AAS
          </div>
          <span className="font-semibold text-lg">托管账务系统</span>
        </div>
        <button
          onClick={() => setMobileMenuOpen(!mobileMenuOpen)}
          className="p-2 hover:bg-white/10 rounded-lg transition-colors"
        >
          {mobileMenuOpen ? <X size={24} /> : <Menu size={24} />}
        </button>
      </div>

      {/* Sidebar */}
      <aside
        className={clsx(
          'fixed top-0 left-0 h-full bg-[#1a365d] text-white z-30 transition-all duration-300',
          'hidden lg:block',
          collapsed ? 'w-20' : 'w-64',
          mobileMenuOpen ? 'block' : 'hidden lg:block'
        )}
      >
        {/* Logo */}
        <div className="h-16 flex items-center justify-between px-4 border-b border-white/10">
          {!collapsed && (
            <div className="flex items-center space-x-3">
              <div className="w-8 h-8 bg-white/20 rounded-lg flex items-center justify-center font-bold">
                AAS
              </div>
              <span className="font-semibold text-lg">托管账务系统</span>
            </div>
          )}
          {collapsed && (
            <div className="w-8 h-8 bg-white/20 rounded-lg flex items-center justify-center font-bold mx-auto">
              AAS
            </div>
          )}
        </div>

        {/* Navigation */}
        <nav className="p-4 space-y-1">
          {menuItems.map((item) => {
            const isActive = location.pathname === item.path;
            const hasSubMenu = item.subMenu && item.subMenu.length > 0;
            const isExpanded = expandedMenu === item.label;
            
            // 检查是否有子菜单项被选中
            const isSubMenuActive = hasSubMenu && item.subMenu?.some(sub => location.pathname === sub.path);
            
            if (hasSubMenu && !collapsed) {
              return (
                <div key={item.path}>
                  <button
                    onClick={() => setExpandedMenu(isExpanded ? null : item.label)}
                    className={clsx(
                      'w-full flex items-center justify-between space-x-3 px-4 py-3 rounded-lg transition-all duration-200',
                      isActive || isSubMenuActive
                        ? 'bg-white/20 text-white'
                        : 'text-white/70 hover:bg-white/10 hover:text-white'
                    )}
                  >
                    <div className="flex items-center space-x-3">
                      <item.icon size={20} className="flex-shrink-0" />
                      <span className="font-medium">{item.label}</span>
                    </div>
                    <ChevronDown 
                      size={16} 
                      className={clsx('transition-transform', isExpanded && 'rotate-180')} 
                    />
                  </button>
                  {isExpanded && (
                    <div className="ml-4 mt-1 space-y-1">
                      {item.subMenu?.map((sub) => (
                        <Link
                          key={sub.path}
                          to={sub.path}
                          onClick={() => setMobileMenuOpen(false)}
                          className={clsx(
                            'block px-4 py-2 rounded-lg text-sm transition-all duration-200',
                            location.pathname === sub.path
                              ? 'bg-white/20 text-white font-medium'
                              : 'text-white/60 hover:bg-white/10 hover:text-white'
                          )}
                        >
                          {sub.label}
                        </Link>
                      ))}
                    </div>
                  )}
                </div>
              );
            }
            
            return (
              <Link
                key={item.path}
                to={item.path}
                onClick={() => setMobileMenuOpen(false)}
                className={clsx(
                  'flex items-center space-x-3 px-4 py-3 rounded-lg transition-all duration-200',
                  isActive || isSubMenuActive
                    ? 'bg-white/20 text-white shadow-lg'
                    : 'text-white/70 hover:bg-white/10 hover:text-white'
                )}
              >
                <item.icon size={20} className="flex-shrink-0" />
                {!collapsed && <span className="font-medium">{item.label}</span>}
                {hasSubMenu && !collapsed && (
                  <ChevronDown size={16} className="ml-auto" />
                )}
              </Link>
            );
          })}
        </nav>

        {/* Admin Menu */}
        {currentUser?.role === 'admin' && (
          <div className="px-4 pt-4 border-t border-white/10">
            {!collapsed && <div className="text-xs text-white/50 mb-2 px-4">系统管理</div>}
            <Link
              to="/users"
              className={clsx(
                'flex items-center space-x-3 px-4 py-3 rounded-lg transition-all duration-200',
                location.pathname === '/users'
                  ? 'bg-white/20 text-white shadow-lg'
                  : 'text-white/70 hover:bg-white/10 hover:text-white'
              )}
            >
              <UserCog size={20} className="flex-shrink-0" />
              {!collapsed && <span className="font-medium">账号管理</span>}
            </Link>
          </div>
        )}

        {/* Collapse Button */}
        <button
          onClick={() => setCollapsed(!collapsed)}
          className="absolute bottom-20 lg:bottom-4 right-4 w-8 h-8 bg-white/10 hover:bg-white/20 rounded-lg flex items-center justify-center transition-colors"
        >
          {collapsed ? <ChevronRight size={16} /> : <ChevronLeft size={16} />}
        </button>
      </aside>

      {/* Mobile Menu Overlay */}
      {mobileMenuOpen && (
        <div
          className="lg:hidden fixed inset-0 bg-black/50 z-20"
          onClick={() => setMobileMenuOpen(false)}
        />
      )}

      {/* Main Content */}
      <main
        className={clsx(
          'min-h-screen pt-16 lg:pt-0 transition-all duration-300',
          collapsed ? 'lg:ml-20' : 'lg:ml-64'
        )}
      >
        {/* Top Header */}
        <div className="bg-white border-b px-6 py-3 flex items-center justify-between">
          <div className="text-sm text-gray-500">
            欢迎使用 AAS 托管账务管理系统
          </div>
          <div className="relative">
            <button
              onClick={() => setShowUserMenu(!showUserMenu)}
              className="flex items-center gap-2 px-3 py-2 rounded-lg hover:bg-gray-100 transition-colors"
            >
              <div className="w-8 h-8 bg-[#1a365d] rounded-full flex items-center justify-center text-white text-sm">
                {currentUser?.username?.[0]?.toUpperCase() || 'U'}
              </div>
              <div className="text-left hidden sm:block">
                <div className="text-sm font-medium">{currentUser?.real_name}</div>
                <div className="text-xs text-gray-500">{getRoleName(currentUser?.role || '')}</div>
              </div>
            </button>

            {/* User Menu Dropdown */}
            {showUserMenu && (
              <>
                <div
                  className="fixed inset-0 z-10"
                  onClick={() => setShowUserMenu(false)}
                />
                <div className="absolute right-0 mt-2 w-56 bg-white rounded-lg shadow-lg border z-20">
                  <div className="p-3 border-b">
                    <div className="text-sm font-medium">{currentUser?.real_name}</div>
                    <div className="text-xs text-gray-500">{currentUser?.email}</div>
                    <div className="text-xs text-gray-500 mt-1">
                      角色：{getRoleName(currentUser?.role || '')}
                    </div>
                  </div>
                  <div className="p-2">
                    <button
                      onClick={handleLogout}
                      className="w-full flex items-center gap-2 px-3 py-2 text-sm text-red-600 hover:bg-red-50 rounded-lg transition-colors"
                    >
                      <LogOut size={16} />
                      退出登录
                    </button>
                  </div>
                </div>
              </>
            )}
          </div>
        </div>

        <div className="p-6">
          <Outlet />
        </div>
      </main>
    </div>
  );
};

export default MainLayout;
