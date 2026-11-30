// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useUIStore, type ThemeMode } from '../store/ui';

export function useTheme() {
  const themeMode = useUIStore((s) => s.themeMode);
  const resolvedTheme = useUIStore((s) => s.resolvedTheme);
  const setThemeMode = useUIStore((s) => s.setThemeMode);

  const toggleTheme = () => {
    if (resolvedTheme === 'light') {
      setThemeMode('dark');
    } else {
      setThemeMode('light');
    }
  };

  const setTheme = (mode: ThemeMode) => {
    setThemeMode(mode);
  };

  return {
    themeMode,
    resolvedTheme,
    isDark: resolvedTheme === 'dark',
    isLight: resolvedTheme === 'light',
    toggleTheme,
    setTheme,
  };
}
