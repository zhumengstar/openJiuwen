// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useUIStore } from '../store/ui';

export function useConfirm() {
  const showConfirm = useUIStore((s) => s.showConfirm);

  return async (options: {
    title: string;
    message: string;
    confirmLabel?: string;
    cancelLabel?: string;
    variant?: 'danger' | 'warning' | 'default';
  }): Promise<boolean> => {
    return showConfirm(options);
  };
}
