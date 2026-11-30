// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.

import { useAuthedImage } from "../../../hooks/useAuthedImage";

interface ImagePreviewProps {
  imageUrl: string;
  imageCaption?: string;
}

export function ImagePreview({ imageUrl, imageCaption }: ImagePreviewProps) {
  const { blobUrl, loading, error } = useAuthedImage(imageUrl);

  return (
    <div style={{ display: "flex", flexDirection: "column", gap: "var(--space-2)" }}>
      {loading && (
        <p style={{ color: "var(--text-secondary)", fontSize: "var(--text-sm)", margin: 0 }}>
          Loading image...
        </p>
      )}
      {error && (
        <p style={{ color: "var(--error)", fontSize: "var(--text-sm)", margin: 0 }}>
          Image failed to load: {error}
        </p>
      )}
      {blobUrl && (
        <img
          src={blobUrl}
          alt={imageCaption || "Evidence image"}
          loading="lazy"
          style={{
            maxWidth: "100%",
            maxHeight: 400,
            objectFit: "contain",
            borderRadius: "var(--radius-md)",
            border: "1px solid var(--border-primary)",
          }}
        />
      )}
      {imageCaption && (
        <p style={{
          fontSize: "var(--text-xs)",
          color: "var(--text-secondary)",
          textAlign: "center",
          margin: 0,
        }}>
          {imageCaption}
        </p>
      )}
    </div>
  );
}
