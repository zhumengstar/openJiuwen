/**
 * Vitest 测试设置文件
 */

import '@testing-library/jest-dom/vitest';
import { expect, afterEach, vi } from 'vitest';
import { cleanup } from '@testing-library/react';
import { installFetchMock } from '../tests/fetch-mock';

// 全局 mock next/navigation：jsdom 下 useRouter 等 hook 会抛
// "invariant expected app router to be mounted"，统一 mock 掉。
vi.mock('next/navigation', () => ({
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
  }),
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(),
  useParams: () => ({}),
  redirect: vi.fn(),
}));

// Cleanup after each test
afterEach(() => {
  cleanup();
});

// Mock scrollIntoView
Element.prototype.scrollIntoView = vi.fn();

// 全局 fetch mock：相对 URL 的 /api/* 请求返回 data/*.json 真实演示数据
installFetchMock();