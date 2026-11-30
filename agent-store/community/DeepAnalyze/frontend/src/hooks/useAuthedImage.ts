// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { useEffect, useState } from "react";

export function useAuthedImage(url: string | null | undefined): {
  blobUrl: string | null;
  loading: boolean;
  error: string | null;
} {
  const [blobUrl, setBlobUrl] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);

  useEffect(() => {
    let revoked = false;
    let createdUrl: string | null = null;

    if (!url) {
      setBlobUrl(null);
      setError(null);
      setLoading(false);
      return;
    }

    setLoading(true);
    setError(null);
    setBlobUrl(null);

    const token = localStorage.getItem("da_access_token");
    const headers: Record<string, string> = {};
    if (token) {
      headers["Authorization"] = `Bearer ${token}`;
    }

    fetch(url, { headers })
      .then((resp) => {
        if (!resp.ok) { throw new Error(`HTTP ${resp.status}`); }
        return resp.blob();
      })
      .then((blob) => {
        if (revoked) { return; }
        createdUrl = URL.createObjectURL(blob);
        setBlobUrl(createdUrl);
        setLoading(false);
      })
      .catch((err) => {
        if (revoked) { return; }
        setError(err instanceof Error ? err.message : String(err));
        setLoading(false);
      });

    return () => {
      revoked = true;
      if (createdUrl) { URL.revokeObjectURL(createdUrl); }
    };
  }, [url]);

  return { blobUrl, loading, error };
}
