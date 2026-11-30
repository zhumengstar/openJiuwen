/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

import { afterEach, vi } from 'vitest';

// 所有功能文件共享原回归测试的时钟清理，避免伪时钟泄漏到下一个用例。
afterEach(() => vi.useRealTimers());
