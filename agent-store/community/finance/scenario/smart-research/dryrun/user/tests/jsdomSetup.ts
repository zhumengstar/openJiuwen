import { JSDOM } from 'jsdom';
const dom = new JSDOM('<!doctype html><html><body></body></html>', { url: 'http://localhost', pretendToBeVisual: true });
const win = dom.window as any;
function setGlobal(key: string, value: unknown) {
  Object.defineProperty(globalThis, key, { value, writable: true, configurable: true, enumerable: false });
}
// 复制 jsdom window 全局到 Node globalThis。只复制 Node 里不存在的 key(保 Node 原生
// performance/fetch/URL/setTimeout 等,防 jsdom 实现自引用递归);window/navigator 等
// Node 有只读 getter 的 key 用 defineProperty 覆盖为 jsdom 语义(React DOM 必须)。
for (const key of Object.getOwnPropertyNames(win)) {
  if (key in globalThis) continue; // Node 已有(performance/fetch/URL/…)
  try { setGlobal(key, win[key]); } catch { /* 只读冲突则跳过 */ }
}
setGlobal('window', win);
setGlobal('document', win.document);
setGlobal('navigator', win.navigator);
setGlobal('IS_REACT_ACT_ENVIRONMENT', true);
if (!win.matchMedia) {
  win.matchMedia = (q: string) => ({ matches: false, media: q, onchange: null, addListener(){}, removeListener(){}, addEventListener(){}, removeEventListener(){}, dispatchEvent(){ return false; } });
}
if (!win.ResizeObserver) {
  class RO { observe(){} unobserve(){} disconnect(){} }
  win.ResizeObserver = RO;
}
setGlobal('ResizeObserver', win.ResizeObserver);
setGlobal('matchMedia', win.matchMedia);
