// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useEffect, useState } from 'react';

const SETUP_GUIDE = 'https://atomgit.com/openJiuwen/agent-solution/blob/common/common/knowledge-scaffold/auth-server/README.md';

function useRegistrationStatus() {
  const [attempt, setAttempt] = useState(0);
  const [status, setStatus] = useState('loading');
  useEffect(() => {
    const controller = new AbortController();
    let active = true;
    const timeout = setTimeout(() => controller.abort(), 15000);
    fetch('/auth/capabilities', { signal: controller.signal })
      .then(async (res) => {
        if (!res.ok) {
          throw new Error('Capabilities unavailable');
        }
        const data = await res.json();
        if (typeof data?.registration_enabled !== 'boolean') {
          throw new Error('Invalid capabilities');
        }
        if (active) {
          setStatus(data.registration_enabled ? 'enabled' : 'disabled');
        }
      })
      .catch(() => { if (active) { setStatus('unavailable'); } })
      .finally(() => clearTimeout(timeout));
    return () => {
      active = false;
      clearTimeout(timeout);
      controller.abort();
    };
  }, [attempt]);
  const retry = () => {
    setStatus('loading');
    setAttempt((value) => value + 1);
  };
  return { status, retry };
}

export default function LoginAccessHelp({ onRegister }) {
  const { status, retry } = useRegistrationStatus();
  return (
    <div className="login-access-help">
      <div className="lswitch" aria-live="polite">
        {status === 'loading' && '正在确认注册状态…'}
        {status === 'enabled' && <>
          还没有账号？<button type="button" className="llink" onClick={onRegister}>注册账号</button>
        </>}
        {status === 'disabled' && '本环境未开放自助注册，请联系管理员获取账号。'}
        {status === 'unavailable' && <>
          暂时无法确认注册状态，请稍后重试。
          <button type="button" className="llink" onClick={retry}>重试</button>
        </>}
      </div>
      <details className="login-setup-help">
        <summary>首次部署 / 账号初始化说明</summary>
        <p>普通使用者请联系管理员获取账号；本系统没有通用默认密码。</p>
        <p>部署者首次启动时通过 AUTH_BOOTSTRAP_ADMIN_PASSWORD 设置 admin 初始密码。使用初始密码登录后，必须先设置新密码，再重新登录。</p>
        <p>管理员代建账号或重置密码后，提供的是临时密码。登录后必须自行修改密码，才能访问工作台。</p>
        <p>自助注册使用本人设置的密码。后续可在账号设置中修改密码。</p>
        <a className="llink" href={SETUP_GUIDE} target="_blank" rel="noreferrer">查看部署与账号初始化文档</a>
      </details>
    </div>
  );
}
