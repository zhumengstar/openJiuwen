// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';

import { PasswordRuleList, passwordFormState } from '../../auth';
import { Modal } from '../../../shared/ui/primitives';
import { authFetch } from '../../../shared/api/auth';
import {
  buildCreateUserPayload,
  buildResetPasswordPayload,
  canManageUserAccounts,
  classifyUserMutation,
  normalizeUserPage,
  userActionPolicy,
} from './userModel';
import './adminSettings.css';

const DEFAULT_USER_PAGE_SIZE = 20;
const USER_PAGE_SIZES = [10, 20, 50];

const deletePolicyTitle = (policy) => {
  if (policy.canDelete) {
    return undefined;
  }
  return policy.isSelf ? '不能删除当前账号' : '不能删除 admin 管理员';
};

async function responsePayload(response) {
  return response.json().catch(() => ({}));
}

function mutationMessage(result, username) {
  if (result.kind === 'owner_transfer_required') {
    const suffix = result.workspaceIds.length ?
      `：${result.workspaceIds.join('、')}` :
      '';
    return `请先转移该用户拥有的工作空间${suffix}`;
  }
  if (result.kind === 'reconciliation_blocked') {
    return result.reconciliationId ?
      `用户删除仍在对账中（${result.reconciliationId}），请稍后刷新` :
      '用户删除仍在对账中，请稍后刷新';
  }
  if (result.kind === 'reconciliation_pending') {
    return result.reconciliationId ?
      `${username} 已停用，后台清理等待对账（${result.reconciliationId}）` :
      `${username} 已停用，后台清理等待对账`;
  }
  return result.message;
}

function UserPagination({ pageInfo, pageSize, onPageChange, onPageSizeChange, hidden }) {
  if (hidden || pageInfo.total === 0) {
    return null;
  }
  const pageCount = Math.ceil(pageInfo.total / pageSize);
  return (
    <nav className="settings-admin-pagination" aria-label="用户分页">
      <span>共 {pageInfo.total} 个用户</span>
      <label className="settings-admin-page-size">
        每页
        <select
          aria-label="每页显示用户数"
          value={pageSize}
          onChange={(event) => onPageSizeChange(Number(event.target.value))}
        >
          {USER_PAGE_SIZES.map((size) => (
            <option key={size} value={size}>{size} 条</option>
          ))}
        </select>
      </label>
      <button
        className="btn btn-sm"
        type="button"
        disabled={pageInfo.page <= 1}
        onClick={() => onPageChange(pageInfo.page - 1)}
      >
        上一页
      </button>
      <span>第 {pageInfo.page} / {pageCount} 页</span>
      <button
        className="btn btn-sm"
        type="button"
        disabled={!pageInfo.hasNext}
        onClick={() => onPageChange(pageInfo.page + 1)}
      >
        下一页
      </button>
    </nav>
  );
}

// eslint-disable-next-line max-lines-per-function -- Preserve established boundary.
function PasswordAdminDialog({ type, targetUser, busy, onClose, onSubmit }) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [confirmation, setConfirmation] = useState('');
  const [error, setError] = useState('');
  const [violations, setViolations] = useState([]);
  const effectiveUsername =
    type === 'create' ? username : targetUser?.username || '';
  const formState = useMemo(
    () =>
      passwordFormState({
        password,
        confirmation,
        username: effectiveUsername,
        serverViolations: violations,
      }),
    [confirmation, effectiveUsername, password, violations],
  );

  const clearServerFeedback = () => {
    setError('');
    setViolations([]);
  };

  const submit = async (event) => {
    event.preventDefault();
    const submitBlocked =
      busy ||
      !formState.canSubmit ||
      (type === 'create' && !username.trim());
    if (submitBlocked) {
      return;
    }
    clearServerFeedback();
    const result = await onSubmit({
      username: effectiveUsername.trim(),
      password,
    });
    if (result?.ok) {
      return;
    }
    setError(result?.message || '操作失败');
    setViolations(result?.violations || []);
  };
  let submitLabel = '重置密码';
  if (busy) {
    submitLabel = '提交中…';
  } else if (type === 'create') {
    submitLabel = '创建用户';
  }

  return (
    <Modal
      title={
        type === 'create' ? '新增用户' : `重置 ${targetUser?.username} 的密码`
      }
      description={
        type === 'create' ?
          '为新用户设置临时密码。用户登录后必须自行修改密码，才能访问工作台。' :
          '重置后旧密码和旧会话失效。用户使用临时密码登录后，必须自行修改密码，才能访问工作台。'
      }
      onClose={busy ? undefined : onClose}
      actions={
        <>
          <button
            className="btn"
            type="button"
            disabled={busy}
            onClick={onClose}
          >
            取消
          </button>
          <button
            className="btn btn-p"
            type="submit"
            form="user-password-admin-form"
            disabled={
              busy ||
              !formState.canSubmit ||
              (type === 'create' && !username.trim())
            }
          >
            {submitLabel}
          </button>
        </>
      }
    >
      <form
        id="user-password-admin-form"
        className="settings-admin-form"
        onSubmit={submit}
      >
        {type === 'create' && (
          <label>
            用户名
            <input
              autoFocus
              required
              maxLength={64}
              autoComplete="off"
              value={username}
              disabled={busy}
              onChange={(event) => {
                setUsername(event.target.value);
                clearServerFeedback();
              }}
            />
          </label>
        )}
        <label>
          临时密码
          <input
            autoFocus={type !== 'create'}
            type="password"
            autoComplete="new-password"
            value={password}
            disabled={busy}
            onChange={(event) => {
              setPassword(event.target.value);
              clearServerFeedback();
            }}
          />
        </label>
        <label>
          确认临时密码
          <input
            type="password"
            autoComplete="new-password"
            value={confirmation}
            disabled={busy}
            onChange={(event) => {
              setConfirmation(event.target.value);
              clearServerFeedback();
            }}
          />
        </label>
        <PasswordRuleList
          rules={formState.rules}
          confirmationEntered={Boolean(confirmation)}
          matches={formState.matches}
          violations={violations}
        />
        {error && (
          <div className="settings-admin-alert is-error" role="alert">
            {error}
          </div>
        )}
      </form>
    </Modal>
  );
}

// eslint-disable-next-line max-lines-per-function -- Preserve established boundary.
export default function UserAdminPanel({
  currentUser,
  canManage = true,
  request = authFetch,
}) {
  const [users, setUsers] = useState([]);
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(DEFAULT_USER_PAGE_SIZE);
  const [pageInfo, setPageInfo] = useState({ total: 0, page: 1, hasNext: false });
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState(null);
  const [dialog, setDialog] = useState(null);
  const loadControllerRef = useRef(null);
  const mutationControllerRef = useRef(null);
  const loadSequenceRef = useRef(0);
  const isAdmin = canManageUserAccounts(currentUser, canManage);

  const loadUsers = useCallback(async (requestedPage) => {
    if (!isAdmin) {
      setUsers([]);
      setPageInfo({ total: 0, page: 1, hasNext: false });
      setLoading(false);
      return;
    }
    loadControllerRef.current?.abort();
    const controller = new AbortController();
    const sequence = ++loadSequenceRef.current;
    loadControllerRef.current = controller;
    setLoading(true);
    setError('');
    try {
      const response = await request(
        `/auth/users?page=${requestedPage}&page_size=${pageSize}`, {
          signal: controller.signal,
        },
      );
      const payload = await responsePayload(response);
      if (!response.ok) {
        throw new Error(
          payload.error ||
            payload.detail ||
            `加载用户失败（${response.status}）`,
        );
      }
      if (!controller.signal.aborted && sequence === loadSequenceRef.current) {
        const next = normalizeUserPage(payload);
        if (next.paginated && requestedPage > 1 && !next.users.length && next.total > 0) {
          setPage(requestedPage - 1);
          return;
        }
        setPage(next.page);
        setUsers(next.users);
        setPageInfo({ total: next.total, page: next.page, hasNext: next.hasNext });
      }
    } catch (loadError) {
      if (
        loadError?.name !== 'AbortError' &&
        sequence === loadSequenceRef.current
      ) {
        setError(loadError?.message || '加载用户失败');
      }
    } finally {
      if (sequence === loadSequenceRef.current) {
        setLoading(false);
      }
    }
  }, [isAdmin, pageSize, request]);

  useEffect(() => {
    loadUsers(page);
    return () => {
      loadControllerRef.current?.abort();
    };
  }, [loadUsers, page]);

  useEffect(() => () => mutationControllerRef.current?.abort(), []);

  const closeDialog = () => {
    if (busy) {
      return;
    }
    setDialog(null);
  };

  const submitPasswordMutation = async ({ username, password }) => {
    const isCreate = dialog?.type === 'create';
    mutationControllerRef.current?.abort();
    const controller = new AbortController();
    mutationControllerRef.current = controller;
    setBusy(true);
    setError('');
    setNotice(null);
    try {
      const response = await request(
        isCreate ?
          '/auth/users' :
          `/auth/users/${encodeURIComponent(username)}`,
        {
          method: isCreate ? 'POST' : 'PUT',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify(
            isCreate ?
              buildCreateUserPayload(username, password) :
              buildResetPasswordPayload(password),
          ),
          signal: controller.signal,
        },
      );
      const payload = await responsePayload(response);
      const result = classifyUserMutation(
        response.status,
        payload,
        isCreate ? 'create' : 'reset_password',
      );
      if (result.kind !== 'success') {
        return {
          ok: false,
          message: mutationMessage(result, username),
          violations: result.violations,
        };
      }
      setDialog(null);
      setNotice({
        tone: 'success',
        message: isCreate ?
          `用户 ${username} 已创建，请告知用户使用临时密码登录并自行修改密码` :
          `${username} 的临时密码已重置，用户登录后必须自行修改密码`,
      });
      if (isCreate && page !== 1) {
        setPage(1);
      } else {
        await loadUsers(isCreate ? 1 : page);
      }
      return { ok: true };
    } catch (mutationError) {
      if (mutationError?.name === 'AbortError') {
        return { ok: false, message: '请求已取消', violations: [] };
      }
      return {
        ok: false,
        message: mutationError?.message || '操作失败',
        violations: [],
      };
    } finally {
      if (!controller.signal.aborted) {
        setBusy(false);
      }
    }
  };

  const deleteUser = async () => {
    const target = dialog?.user;
    if (!target || busy) {
      return;
    }
    const policy = userActionPolicy(currentUser, target);
    if (!policy.canDelete) {
      setError(
        policy.isSelf ? '不能删除当前登录用户' : '不能删除 admin 管理员',
      );
      setDialog(null);
      return;
    }
    mutationControllerRef.current?.abort();
    const controller = new AbortController();
    mutationControllerRef.current = controller;
    setBusy(true);
    setError('');
    setNotice(null);
    try {
      const response = await request(
        `/auth/users/${encodeURIComponent(target.username)}`,
        {
          method: 'DELETE',
          signal: controller.signal,
        },
      );
      const payload = await responsePayload(response);
      const result = classifyUserMutation(response.status, payload, 'delete');
      if (
        result.kind === 'success' ||
        result.kind === 'reconciliation_pending'
      ) {
        setDialog(null);
        setNotice({
          tone: result.kind === 'success' ? 'success' : 'warning',
          message:
            result.kind === 'success' ?
              `用户 ${target.username} 已删除` :
              mutationMessage(result, target.username),
        });
        if (page > 1 && users.length === 1) {
          setPage(page - 1);
        } else {
          await loadUsers(page);
        }
        return;
      }
      setError(mutationMessage(result, target.username));
    } catch (deleteError) {
      if (deleteError?.name !== 'AbortError') {
        setError(deleteError?.message || '删除用户失败');
      }
    } finally {
      if (!controller.signal.aborted) {
        setBusy(false);
      }
    }
  };

  if (!isAdmin) {
    return (
      <section
        className="settings-admin-panel"
        aria-labelledby="user-admin-title"
      >
        <div className="settings-admin-heading">
          <div>
            <h3 id="user-admin-title">用户管理</h3>
            <p>仅系统管理员可查看与管理用户。</p>
          </div>
        </div>
        <div className="settings-admin-alert is-error" role="alert">
          当前账号没有用户管理权限。
        </div>
      </section>
    );
  }

  return (
    <section
      className="settings-admin-panel"
      aria-labelledby="user-admin-title"
    >
      <div className="settings-admin-heading">
        <div>
          <h3 id="user-admin-title">用户管理</h3>
          <p>新建和重置时设置临时密码，用户登录后必须自行改密；界面不会回显或持久化明文。</p>
        </div>
        <div className="settings-admin-actions">
          <button
            className="btn"
            type="button"
            disabled={loading || busy}
            onClick={() => loadUsers(page)}
          >
            {loading ? '刷新中…' : '刷新'}
          </button>
          <button
            className="btn btn-p"
            type="button"
            disabled={busy}
            onClick={() => {
              setDialog({ type: 'create' });
              setError('');
            }}
          >
            新增用户
          </button>
        </div>
      </div>

      {error && (
        <div className="settings-admin-alert is-error" role="alert">
          {error}
        </div>
      )}
      {notice && (
        <div className={`settings-admin-alert is-${notice.tone}`} role="status">
          {notice.message}
        </div>
      )}

      {loading ? (
        <div className="settings-admin-state" role="status">
          正在加载用户…
        </div>
      ) : (
        <div className="settings-admin-table-wrap">
          <table className="dt settings-admin-table settings-user-table">
            <colgroup>
              <col className="settings-admin-col-identity" />
              <col className="settings-admin-col-role" />
              <col className="settings-admin-col-actions" />
            </colgroup>
            <thead>
              <tr>
                <th>用户名</th>
                <th>角色</th>
                <th>
                  <span className="sr-only">操作</span>
                </th>
              </tr>
            </thead>
            <tbody>
              {users.map((user) => {
                const policy = userActionPolicy(currentUser, user);
                return (
                  <tr key={user.username}>
                    <td>
                      <div className="settings-admin-identity-line">
                        <strong>{user.username}</strong>
                        {policy.isSelf && (
                          <span className="tag tag-off">当前账号</span>
                        )}
                        {user.password_change_required && (
                          <span className="tag tag-off" title="使用临时密码登录后，必须自行修改密码才能访问工作台">
                            待改密
                          </span>
                        )}
                      </div>
                    </td>
                    <td>
                      <span
                        className={`tag ${user.role === 'admin' ? 'tag-lang' : 'tag-off'}`}
                      >
                        {user.role === 'admin' ? '管理员' : '用户'}
                      </span>
                    </td>
                    <td>
                      <div className="settings-admin-row-actions">
                        <button
                          className="btn btn-sm"
                          type="button"
                          disabled={busy || !policy.canResetPassword}
                          title={
                            policy.isSelf ?
                              '当前账号请使用“修改密码”入口' :
                              undefined
                          }
                          onClick={() => {
                            setDialog({ type: 'reset', user });
                            setError('');
                          }}
                        >
                          重置密码
                        </button>
                        <button
                          className="btn btn-sm btn-danger"
                          type="button"
                          disabled={busy || !policy.canDelete}
                          title={deletePolicyTitle(policy)}
                          onClick={() => {
                            setDialog({ type: 'delete', user });
                            setError('');
                          }}
                        >
                          删除
                        </button>
                      </div>
                    </td>
                  </tr>
                );
              })}
              {!users.length && (
                <tr>
                  <td colSpan={3}>
                    <div className="settings-admin-state">暂无用户</div>
                  </td>
                </tr>
              )}
            </tbody>
          </table>
        </div>
      )}

      <UserPagination
        pageInfo={pageInfo}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={(size) => {
          setPage(1);
          setPageSize(size);
        }}
        hidden={loading}
      />

      {(dialog?.type === 'create' || dialog?.type === 'reset') && (
        <PasswordAdminDialog
          key={`${dialog.type}:${dialog.user?.username || 'new'}`}
          type={dialog.type}
          targetUser={dialog.user}
          busy={busy}
          onClose={closeDialog}
          onSubmit={submitPasswordMutation}
        />
      )}
      {dialog?.type === 'delete' && (
        <Modal
          title={`删除用户 ${dialog.user.username}`}
          description="删除会清理该用户在各工作空间的资源。若用户仍是工作空间所有者，系统会要求先转移所有权。"
          onClose={busy ? undefined : closeDialog}
          actions={
            <>
              <button
                className="btn"
                type="button"
                disabled={busy}
                onClick={closeDialog}
              >
                取消
              </button>
              <button
                className="btn btn-danger"
                type="button"
                disabled={busy}
                onClick={deleteUser}
              >
                {busy ? '删除中…' : '确认删除'}
              </button>
            </>
          }
        >
          <p className="settings-admin-danger-copy">
            删除返回 202 时，账号已停用，后台仍需完成资源对账。
          </p>
        </Modal>
      )}
    </section>
  );
}
