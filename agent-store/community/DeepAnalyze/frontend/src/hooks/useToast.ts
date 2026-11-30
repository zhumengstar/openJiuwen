// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useMemo } from 'react';
import { useUIStore } from '../store/ui';

export function useToast() {
  const addToast = useUIStore((s) => s.addToast);

  // Memoize so consumers can safely use returned functions in useCallback/useEffect
  // dependencies without triggering infinite re-render loops.
  return useMemo(() => ({
    success: (message: string) => addToast('success', message),
    error: (message: string) => addToast('error', message),
    warning: (message: string) => addToast('warning', message),
    info: (message: string) => addToast('info', message),
  }), [addToast]);
}
