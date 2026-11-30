// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
export function packageDisplayLabel(pkg) {
  const name = String(pkg?.name || '').trim();
  const id = String(pkg?.id || '').trim();
  if (name && id && name !== id) {
    return `${name}（${id}）`;
  }
  return name || id;
}

// States that need no explanation next to the package name.
const QUIET_PLUGIN_STATES = new Set(['ok', 'not_required']);

// Why some operations of the package's active version cannot run (plugin not
// enabled, contract invalid, workspace not ready, pending re-validation).
// Informational only: selecting the package is never blocked.
export function packagePluginReason(pkg) {
  const status = pkg?.plugin_status;
  if (!status || typeof status !== 'object') {
    return '';
  }
  const state = String(status.state || '').trim();
  if (!state || QUIET_PLUGIN_STATES.has(state)) {
    return '';
  }
  return String(status.reason || '').trim();
}
