// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// What the app shell needs before the run-observability pages are loaded: the
// global switch state, the navigation-entry rule and link detection. Loaded
// eagerly with the shell, so it must stay small and free of page code.
import { useEffect, useState } from 'react';

import { authFetch } from '../../shared/api/auth.js';
import { requestObservabilityJson } from './api.js';

export const OBSERVABILITY_VIEWS = Object.freeze(['overview', 'runs', 'detail']);

const STATUS_URL = '/api/local-observability/status';
const STATUS_RETURN_THROTTLE_MS = 2000;
const STATUS_CHANGED_EVENT = 'onto-observability-status-changed';
const UNKNOWN_STATUS = Object.freeze({
  loaded: false,
  enabled: false,
  retentionDays: null,
  storage: null,
  error: '',
});

const optionalNumber = (value) => {
  if (value === null || value === undefined || value === '') {
    return null;
  }
  const number = Number(value);
  return Number.isFinite(number) ? number : null;
};

export function isObservabilitySearch(search = '') {
  return OBSERVABILITY_VIEWS.includes(new URLSearchParams(search).get('view'));
}

// The entry follows the global switch (§6 item 1): hidden while the status is
// unknown or collection is off, even though every signed-in user may read.
export function observabilityEntryVisible(can, status) {
  return Boolean(can?.('observability.global')) && status?.enabled === true;
}

export function normalizeObservabilityStatus(payload) {
  const body = payload && typeof payload === 'object' ? payload : {};
  const storage = body.storage && typeof body.storage === 'object' ? body.storage : {};
  return {
    loaded: true,
    enabled: body.enabled === true,
    retentionDays: optionalNumber(body.retention_days),
    storage: storage.max_bytes ? {
      usedBytes: optionalNumber(storage.used_bytes) ?? 0,
      maxBytes: optionalNumber(storage.max_bytes) ?? 0,
      usageRatio: optionalNumber(storage.usage_ratio),
    } : null,
    error: '',
  };
}

export function notifyObservabilityStatusChanged() {
  window.dispatchEvent(new Event(STATUS_CHANGED_EVENT));
}

// Global switch state: decides whether the navigation entry is shown and feeds
// the read-only banner. Re-read after a config save, a 409 from a page read and
// whenever the tab regains focus, so a switch flipped in another tab shows up.
export function useObservabilityStatus({ enabled = true, request = authFetch } = {}) {
  const [nonce, setNonce] = useState(0);
  const key = enabled ? String(nonce) : '';
  const [result, setResult] = useState({ key: '', status: UNKNOWN_STATUS });

  useEffect(() => {
    const refresh = () => setNonce((value) => value + 1);
    // Returning to the tab fires both focus and visibilitychange: re-read once.
    let lastReturn = 0;
    const refreshOnReturn = () => {
      const now = Date.now();
      if (document.visibilityState === 'visible' && now - lastReturn > STATUS_RETURN_THROTTLE_MS) {
        lastReturn = now;
        refresh();
      }
    };
    window.addEventListener(STATUS_CHANGED_EVENT, refresh);
    window.addEventListener('focus', refreshOnReturn);
    document.addEventListener('visibilitychange', refreshOnReturn);
    return () => {
      window.removeEventListener(STATUS_CHANGED_EVENT, refresh);
      window.removeEventListener('focus', refreshOnReturn);
      document.removeEventListener('visibilitychange', refreshOnReturn);
    };
  }, []);

  useEffect(() => {
    if (!key) {
      return undefined;
    }
    const controller = new AbortController();
    requestObservabilityJson(request, STATUS_URL, { signal: controller.signal })
      .then((payload) => {
        if (!controller.signal.aborted) {
          setResult({ key, status: normalizeObservabilityStatus(payload) });
        }
      })
      .catch((error) => {
        if (!controller.signal.aborted && error?.name !== 'AbortError') {
          // A failed re-read keeps the last known switch state so a transient
          // error does not hide the entry.
          setResult((current) => ({
            key,
            status: { ...current.status, loaded: true, error: error.message || '读取观测状态失败' },
          }));
        }
      });
    return () => controller.abort();
  }, [key, request]);

  return key ? result.status : UNKNOWN_STATUS;
}
