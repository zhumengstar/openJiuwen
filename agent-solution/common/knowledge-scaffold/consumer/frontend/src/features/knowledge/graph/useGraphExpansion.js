// Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
import { useCallback, useEffect, useRef, useState } from 'react';

const FOCUSABLE_SELECTOR = [
  'button:not(:disabled)', 'input:not(:disabled)', 'select:not(:disabled)',
  'textarea:not(:disabled)', 'a[href]', '[tabindex="0"]',
].join(', ');

export default function useGraphExpansion() {
  const [expanded, setExpanded] = useState(false);
  const rootRef = useRef(null);
  const toggle = useCallback(() => setExpanded((value) => !value), []);

  useEffect(() => {
    const root = rootRef.current;
    if (!expanded || !root) {
      return undefined;
    }
    const origin = document.activeElement;
    const focusable = () => [...root.querySelectorAll(FOCUSABLE_SELECTOR)]
      .filter((element) => !element.closest('[hidden]'));
    (focusable()[0] || root).focus();
    const onKeyDown = (event) => {
      if (root.closest('[hidden]')) {
        return;
      }
      if (event.key === 'Escape') {
        event.preventDefault();
        setExpanded(false);
        return;
      }
      if (event.key !== 'Tab') {
        return;
      }
      const items = focusable();
      const first = items[0] || root;
      const last = items.at(-1) || root;
      if (!root.contains(document.activeElement) || document.activeElement === root) {
        event.preventDefault();
        (event.shiftKey ? last : first).focus();
      } else if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    };
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('keydown', onKeyDown);
      if (origin?.isConnected) {
        origin.focus();
      }
    };
  }, [expanded]);

  return { expanded, rootRef, toggle };
}
