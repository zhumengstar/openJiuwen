// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
// Public entry. The pages are lazy so the shell only carries entry.js eagerly.
import { lazy } from 'react';

export const ObservabilityFeature = lazy(() => import('./ObservabilityFeature.jsx'));
export const ObservabilitySettingsPanel = lazy(() => import('./ObservabilitySettingsPanel.jsx'));
export {
  isObservabilitySearch,
  observabilityEntryVisible,
  useObservabilityStatus,
} from './entry.js';
