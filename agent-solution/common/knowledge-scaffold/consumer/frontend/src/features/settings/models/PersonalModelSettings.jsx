// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useState } from 'react';

import { authFetch } from '../../../shared/api/auth.js';
import {
  EmptyState,
  FieldRow,
  Modal,
  SectionCard,
  StatusTag,
  Table,
} from '../../../shared/ui/primitives.jsx';
import {
  createUserModel,
  deleteUserModel,
  loadUserModels,
  testUserModel,
  updateUserModel,
} from './api.js';
import { applyProviderPreset, MODEL_PROVIDERS } from './providerPresets.js';
import './modelSettings.css';

const EMPTY_MODEL = Object.freeze({
  name: '',
  provider: 'openai_compatible',
  base_url: '',
  model: '',
  api_key: '',
  timeout: 120,
  max_tokens: 4096,
  temperature: 0.7,
  enabled: true,
});

function toPayload(draft) {
  const payload = {
    name: draft.name.trim(),
    provider: draft.provider,
    base_url: draft.base_url.trim(),
    model: draft.model.trim(),
    timeout: Number(draft.timeout),
    max_tokens: Number(draft.max_tokens),
    temperature: Number(draft.temperature),
    enabled: draft.enabled !== false,
  };
  if (draft.api_key.trim()) {
    payload.api_key = draft.api_key.trim();
  }
  return payload;
}

function validate(draft) {
  if (!draft.name.trim()) {
    return '请填写显示名称';
  }
  if (!draft.base_url.trim()) {
    return '请填写接口地址';
  }
  if (!draft.model.trim()) {
    return '请填写模型名称';
  }
  if (!Number.isFinite(Number(draft.timeout)) || Number(draft.timeout) < 1) {
    return '超时必须是大于 0 的数字';
  }
  if (
    !Number.isFinite(Number(draft.max_tokens)) ||
    Number(draft.max_tokens) < 1
  ) {
    return '最大输出长度必须是大于 0 的数字';
  }
  if (!Number.isFinite(Number(draft.temperature))) {
    return '回答随机性必须是数字';
  }
  return '';
}

// eslint-disable-next-line max-lines-per-function -- Keep the model form cohesive.
function ModelEditor({ profile, busy, onClose, onSave, onTest }) {
  const editing = Boolean(profile?.id);
  const [draft, setDraft] = useState(() => ({
    ...EMPTY_MODEL,
    ...profile,
    api_key: '',
  }));
  const [error, setError] = useState('');
  const [testResult, setTestResult] = useState(null);
  const [testing, setTesting] = useState(false);
  const update = (field, value) =>
    setDraft((current) => {
      setTestResult(null);
      return { ...current, [field]: value };
    });
  const pickProvider = (provider) => {
    setTestResult(null);
    setDraft((current) => applyProviderPreset(current, provider));
  };
  const save = async () => {
    const message = validate(draft);
    if (message) {
      setError(message);
      return;
    }
    setError('');
    try {
      await onSave(toPayload(draft));
    } catch (saveError) {
      setError(saveError?.message || '保存个人模型失败');
    }
  };
  const test = async () => {
    const message = validate(draft);
    if (message) {
      setError(message);
      return;
    }
    setError('');
    setTesting(true);
    try {
      setTestResult(await onTest(toPayload(draft)));
    } catch (testError) {
      setTestResult({
        success: false,
        message: testError?.message || '连接测试失败',
      });
    } finally {
      setTesting(false);
    }
  };
  return (
    <Modal
      title={editing ? `编辑个人模型 · ${profile.name}` : '新增个人模型'}
      description="模型标识由服务端生成且不可伪造；密钥加密保存、不会回显。"
      onClose={onClose}
      wide
      closeOnOverlayClick={false}
      actions={
        <>
          <button type="button" className="btn" disabled={busy} onClick={onClose}>
            取消
          </button>
          <button
            type="button"
            className="btn"
            disabled={busy || testing}
            onClick={test}
          >
            {testing ? '测试中…' : '测试'}
          </button>
          <button
            type="button"
            className="btn btn-p"
            disabled={busy || testing}
            onClick={save}
          >
            {busy ? '保存中…' : '保存'}
          </button>
        </>
      }
    >
      <div className="mw-model-form">
        <FieldRow label="显示名称 *">
          <input
            autoFocus
            aria-label="个人模型显示名称"
            value={draft.name}
            onChange={(event) => update('name', event.target.value)}
          />
        </FieldRow>
        <FieldRow label="模型厂商">
          <select
            aria-label="个人模型厂商"
            value={draft.provider}
            onChange={(event) => pickProvider(event.target.value)}
          >
            {Object.entries(MODEL_PROVIDERS).map(([id, provider]) => (
              <option key={id} value={id}>
                {provider.label}
              </option>
            ))}
          </select>
        </FieldRow>
        <FieldRow label="接口地址 *">
          <input
            aria-label="个人模型接口地址"
            value={draft.base_url}
            onChange={(event) => update('base_url', event.target.value)}
          />
        </FieldRow>
        <FieldRow label="模型名称 *">
          <input
            aria-label="个人模型调用名称"
            value={draft.model}
            onChange={(event) => update('model', event.target.value)}
          />
        </FieldRow>
        <FieldRow
          label={editing ? '更新 API 密钥' : 'API 密钥 *'}
          hint={
            editing && profile.has_api_key ?
              '已配置；留空保留原密钥' :
              '密钥不会回显'
          }
        >
          <input
            aria-label="个人模型 API 密钥"
            type="password"
            autoComplete="new-password"
            value={draft.api_key}
            placeholder={editing && profile.has_api_key ? '••••••（留空保留）' : ''}
            onChange={(event) => update('api_key', event.target.value)}
          />
        </FieldRow>
        <div className="mw-model-form-grid">
          <label>
            超时（秒）
            <input
              aria-label="个人模型请求超时秒数"
              type="number"
              min="1"
              value={draft.timeout}
              onChange={(event) => update('timeout', event.target.value)}
            />
          </label>
          <label>
            最大输出长度
            <input
              aria-label="个人模型最大输出长度"
              type="number"
              min="1"
              value={draft.max_tokens}
              onChange={(event) => update('max_tokens', event.target.value)}
            />
          </label>
          <label>
            回答随机性
            <input
              aria-label="个人模型回答随机性"
              type="number"
              step="0.1"
              value={draft.temperature}
              onChange={(event) => update('temperature', event.target.value)}
            />
          </label>
          <label className="mw-model-check">
            <input
              aria-label="启用个人模型"
              type="checkbox"
              checked={draft.enabled}
              onChange={(event) => update('enabled', event.target.checked)}
            />{' '}
            启用
          </label>
        </div>
        {error && (
          <div className="mw-model-inline-error" role="alert">
            {error}
          </div>
        )}
        {testResult && (
          <div
            className={`mw-model-test-message ${
              testResult.success ? 'success' : 'error'
            }`}
            role="status"
          >
            {testResult.message ||
              (testResult.success ? '连接测试成功' : '连接测试失败')}
          </div>
        )}
      </div>
    </Modal>
  );
}

function PersonalModelTable({ profiles, busy, onTest, onEdit, onDelete }) {
  return (
    <div className="mw-model-table-wrap">
      <Table className="mw-model-table">
        <thead>
          <tr>
            <th>模型</th>
            <th>模型厂商 / 接口</th>
            <th>密钥</th>
            <th>状态</th>
            <th>操作</th>
          </tr>
        </thead>
        <tbody>
          {profiles.map((profile) => (
            <tr key={profile.id}>
              <td>
                <strong>{profile.name}</strong>
                <span className="mw-model-id">{profile.model}</span>
              </td>
              <td>
                {profile.provider}
                <span className="mw-model-id">{profile.base_url}</span>
              </td>
              <td>
                <StatusTag status={profile.has_api_key ? 'success' : 'warning'}>
                  {profile.has_api_key ? '已配置' : '未配置'}
                </StatusTag>
              </td>
              <td>
                <StatusTag status={profile.enabled ? 'enabled' : 'disabled'}>
                  {profile.enabled ? '启用' : '停用'}
                </StatusTag>
              </td>
              <td className="mw-model-actions">
                <button
                  type="button"
                  className="btn"
                  disabled={busy}
                  onClick={() => onTest(profile)}
                >
                  测试
                </button>
                <button
                  type="button"
                  className="btn"
                  disabled={busy}
                  onClick={() => onEdit(profile)}
                >
                  编辑
                </button>
                <button
                  type="button"
                  className="btn btn-danger"
                  disabled={busy}
                  onClick={() => onDelete(profile)}
                >
                  删除
                </button>
              </td>
            </tr>
          ))}
        </tbody>
      </Table>
    </div>
  );
}

function DeletePersonalModelDialog({ profile, busy, error, onClose, onConfirm }) {
  return (
    <Modal
      title="删除个人模型"
      description="请确认要删除以下个人模型。"
      onClose={busy ? undefined : onClose}
      actions={
        <>
          <button
            type="button"
            className="btn"
            disabled={busy}
            onClick={onClose}
          >
            取消
          </button>
          <button
            type="button"
            className="btn btn-danger"
            disabled={busy}
            onClick={onConfirm}
          >
            {busy ? '删除中…' : '确认删除'}
          </button>
        </>
      }
    >
      <div className="mw-model-delete-target">
        <span>模型名称</span>
        <strong>{profile.name}</strong>
      </div>
      <p className="mw-model-delete-warning">
        删除后无法恢复，该模型将从你的个人模型池和会话模型选择列表中移除。
      </p>
      {error && (
        <div className="mw-model-inline-error" role="alert">
          {error}
        </div>
      )}
    </Modal>
  );
}

// eslint-disable-next-line max-lines-per-function -- Keep request state with its panel.
export default function PersonalModelSettings({ request = authFetch }) {
  const [profiles, setProfiles] = useState(null);
  const [editor, setEditor] = useState(undefined);
  const [deleteTarget, setDeleteTarget] = useState(null);
  const [deleteError, setDeleteError] = useState('');
  const [busy, setBusy] = useState('');
  const [notice, setNotice] = useState(null);
  const load = useCallback(
    async (signal) => {
      setBusy('load');
      try {
        setProfiles(await loadUserModels({ request, signal }));
      } catch (error) {
        if (error?.name !== 'AbortError') {
          setNotice({
            type: 'error',
            message: error?.message || '加载个人模型失败',
          });
        }
      } finally {
        setBusy('');
      }
    },
    [request],
  );
  useEffect(() => {
    const controller = new AbortController();
    load(controller.signal);
    return () => controller.abort();
  }, [load]);
  const save = async (payload) => {
    setBusy('save');
    try {
      if (editor?.id) {
        await updateUserModel(editor.id, payload, { request });
      } else {
        await createUserModel(payload, { request });
      }
      const message = editor?.id ? '个人模型已更新' : '个人模型已创建';
      setEditor(undefined);
      setNotice({ type: 'success', message });
      await load();
    } finally {
      setBusy('');
    }
  };
  const test = (payload) =>
    testUserModel(
      {
        ...payload,
        ...(editor?.id ? { model_config_id: editor.id } : {}),
      },
      { request },
    );
  const testSavedProfile = async (profile) => {
    setBusy(`test:${profile.id}`);
    setNotice(null);
    try {
      const result = await testUserModel(
        {
          ...toPayload({ ...EMPTY_MODEL, ...profile, api_key: '' }),
          model_config_id: profile.id,
        },
        { request },
      );
      setNotice({
        type: result.success ? 'success' : 'error',
        message:
          result.message ||
          (result.success ? '连接测试成功' : '连接测试失败'),
      });
    } catch (error) {
      setNotice({
        type: 'error',
        message: error?.message || '连接测试失败',
      });
    } finally {
      setBusy('');
    }
  };
  const remove = async () => {
    const target = deleteTarget;
    setDeleteError('');
    setBusy('delete');
    try {
      await deleteUserModel(target.id, { request });
      setDeleteTarget(null);
      setNotice({
        type: 'success',
        message: `个人模型「${target.name}」已删除`,
      });
      await load();
    } catch (error) {
      setDeleteError(error?.message || '删除个人模型失败');
    } finally {
      setBusy('');
    }
  };
  let content = <div className="empty">加载中…</div>;
  if (profiles?.length) {
    content = (
      <PersonalModelTable
        profiles={profiles}
        busy={Boolean(busy)}
        onTest={testSavedProfile}
        onEdit={setEditor}
        onDelete={setDeleteTarget}
      />
    );
  } else if (profiles) {
    content = (
      <EmptyState
        title="尚未配置个人模型"
        description="新增后，该模型会出现在你自己的会话模型选择列表中。"
      />
    );
  }
  return (
    <SectionCard
      title="个人模型池"
      description="仅你本人可见、可选择和调用；其他子用户无法访问。"
      className="mw-model-settings"
      actions={
        <button
          type="button"
          className="btn btn-p"
          disabled={Boolean(busy)}
          onClick={() => setEditor(null)}
        >
          ＋ 新增个人模型
        </button>
      }
    >
      {notice?.message && (
        <div
          className={`mw-model-feedback ${notice.type}`}
          role={notice.type === 'error' ? 'alert' : 'status'}
        >
          {notice.message}
        </div>
      )}
      {content}
      {editor !== undefined && (
        <ModelEditor
          key={editor?.id || 'new-user-model'}
          profile={editor}
          busy={busy === 'save'}
          onClose={() => setEditor(undefined)}
          onSave={save}
          onTest={test}
        />
      )}
      {deleteTarget && (
        <DeletePersonalModelDialog
          profile={deleteTarget}
          busy={busy === 'delete'}
          error={deleteError}
          onClose={() => {
            setDeleteTarget(null);
            setDeleteError('');
          }}
          onConfirm={remove}
        />
      )}
    </SectionCard>
  );
}
