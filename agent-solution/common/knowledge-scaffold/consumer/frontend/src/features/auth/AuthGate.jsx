// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useAuthContext } from './useAuthContext';
import ChangePasswordDialog from './ChangePasswordDialog';
import LoginPage from './LoginPage';

export default function AuthGate({ children }) {
  const { status, user, changePassword, logout } = useAuthContext();
  if (status === 'checking') {
    return <div className="mwr auth-pending" role="status">加载中…</div>;
  }
  if (status !== 'authenticated' || !user) {
    return <LoginPage />;
  }
  if (user.password_change_required) {
    return <div className="mwr auth-pending">
      <ChangePasswordDialog required currentUser={user}
        onChangePassword={changePassword} onLogout={logout} />
    </div>;
  }
  return children;
}
