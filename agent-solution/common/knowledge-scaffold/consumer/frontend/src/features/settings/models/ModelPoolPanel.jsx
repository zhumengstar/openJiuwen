// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { lazy, Suspense, useId, useState } from 'react';

import {
  ScopeTabPanels,
  ScopeTabs,
  SectionCard,
} from '../../../shared/ui/primitives.jsx';

const GlobalModelsPanel = lazy(() =>
  import('./ModelSettings.jsx').then((module) => ({
    default: module.GlobalModelsPanel,
  })),
);
const PersonalModelsPanel = lazy(() => import('./PersonalModelSettings.jsx'));

const MODEL_POOLS = [
  { id: 'global', label: '全局模型池' },
  { id: 'personal', label: '个人模型池' },
];

export default function ModelPoolPanel({ canEdit = false, workspaces = [] }) {
  const [pool, setPool] = useState('global');
  const tabId = useId();
  return (
    <div className="mw-model-pool-panel">
      <ScopeTabs
        idPrefix={tabId}
        items={MODEL_POOLS}
        value={pool}
        onChange={setPool}
        ariaLabel="切换模型池"
      />
      <ScopeTabPanels items={MODEL_POOLS} value={pool} idPrefix={tabId}>
        <Suspense
          fallback={
            <SectionCard>
              <div className="empty" role="status">
                正在加载模型池…
              </div>
            </SectionCard>
          }
        >
          {pool === 'global' ? (
            <GlobalModelsPanel canEdit={canEdit} workspaces={workspaces} />
          ) : (
            <PersonalModelsPanel />
          )}
        </Suspense>
      </ScopeTabPanels>
    </div>
  );
}
