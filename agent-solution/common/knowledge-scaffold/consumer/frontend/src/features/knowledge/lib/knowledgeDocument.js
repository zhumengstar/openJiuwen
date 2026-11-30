// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
export function stripFrontmatter(markdown = '') {
  // Only remove a closed metadata block at the beginning, never a body divider.
  return String(markdown).replace(/^\uFEFF?---[ \t]*\r?\n[\s\S]*?\r?\n(?:---|\.\.\.)[ \t]*(?:\r?\n|$)/, '');
}

export function resolveKnowledgeLink(href, currentPath) {
  if (!href || /^(?:[a-z][a-z\d+.-]*:|\/|#)/i.test(href)) {
    return null;
  }
  let path;
  try {
    path = decodeURIComponent(href.split(/[?#]/)[0]);
  } catch {
    return null;
  }
  const hasControl = [...path].some((character) => character.charCodeAt(0) < 32);
  if (!path || hasControl || path.includes('\\') || path.startsWith('/') || /^[a-z][a-z\d+.-]*:/i.test(path)) {
    return null;
  }
  const segments = String(currentPath || '').split('/').slice(0, -1);
  for (const segment of path.split('/')) {
    if (segment === '..') {
      if (!segments.length) {
        return null;
      }
      segments.pop();
    } else if (segment && segment !== '.') {
      segments.push(segment);
    }
  }
  return segments.join('/') || null;
}

export function summarizeKnowledgeFiles(entries) {
  return (entries || []).reduce((count, entry) => count +
    (entry.type === 'dir' ? summarizeKnowledgeFiles(entry.children) : 1), 0);
}

export function isViewableKnowledgeFile(entries, path) {
  return (entries || []).some((entry) =>
    entry.type === 'dir' ? isViewableKnowledgeFile(entry.children, path) :
      entry.path === path && entry.viewable === true);
}
