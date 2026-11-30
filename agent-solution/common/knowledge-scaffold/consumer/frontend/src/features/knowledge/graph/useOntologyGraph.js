// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useState } from 'react';

import { authFetch } from '../../../shared/api/auth';

export default function useOntologyGraph({ ontologyId, version }, scopeKey = '') {
  const [result, setResult] = useState(null);
  const [revision, setRevision] = useState(0);
  const requestKey = JSON.stringify([scopeKey, ontologyId, version, revision]);

  useEffect(() => {
    if (!ontologyId) {
      return undefined;
    }
    const controller = new AbortController();
    const query = version ? `?version=${encodeURIComponent(version)}` : '';
    const load = async () => {
      try {
        const response = await authFetch(
          `/agentic/ontologies/${encodeURIComponent(ontologyId)}/graph${query}`,
          { signal: controller.signal },
        );
        const payload = await response.json().catch(() => null);
        if (!response.ok) {
          throw new Error(payload?.error || payload?.detail || `加载失败：HTTP ${response.status}`);
        }
        if (!Array.isArray(payload?.nodes) || !Array.isArray(payload?.edges)) {
          throw new Error('本体图谱数据不完整');
        }
        if (!controller.signal.aborted) {
          setResult({ requestKey, graph: payload, error: '' });
        }
      } catch (error) {
        if (!controller.signal.aborted) {
          setResult({ requestKey, graph: null, error: error.message || '无法连接本体图服务' });
        }
      }
    };
    void load();
    return () => controller.abort();
  }, [ontologyId, version, requestKey]);

  const current = result?.requestKey === requestKey ? result : null;
  const reload = useCallback(() => setRevision((value) => value + 1), []);
  return {
    graph: current?.graph || null,
    error: current?.error || '',
    loading: Boolean(ontologyId && !current),
    reload,
  };
}
