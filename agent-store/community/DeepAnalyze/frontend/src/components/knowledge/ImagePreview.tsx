// Copyright 2025-2026 leotangcw (唐承文) <tangchengwen@163.com>
// SPDX-License-Identifier: Apache-2.0
// Licensed under the Apache License, Version 2.0 — see LICENSE for details.
// Modified by 钟河东 — 编码规范：为单语句分支补充花括号

import { useState, useCallback } from "react";
import { X, Download, Maximize2, Camera, MapPin, Clock } from "lucide-react";
import { useAuthedImage } from "../../hooks/useAuthedImage";

export interface ImagePreviewProps {
  thumbnailUrl: string;
  originalUrl: string;
  resolution?: string;
  exif?: {
    make?: string;
    model?: string;
    dateTime?: string;
    gps?: { lat: number; lng: number };
    iso?: number;
    exposureTime?: string;
    focalLength?: string;
    orientation?: number;
  };
}

export function ImagePreview({ thumbnailUrl, originalUrl, resolution, exif }: ImagePreviewProps) {
  const [fullscreen, setFullscreen] = useState(false);
  const thumb = useAuthedImage(thumbnailUrl);
  const full = useAuthedImage(originalUrl);

  const handleDownload = useCallback(async () => {
    if (!full.blobUrl) { return; }
    try {
      const a = document.createElement("a");
      a.href = full.blobUrl;
      a.download = "image";
      a.click();
    } catch {
      // best-effort
    }
  }, [full.blobUrl]);

  const showThumbError = thumb.error || (!thumb.loading && !thumb.blobUrl);

  return (
    <>
      <div style={{ display: "flex", gap: "var(--space-3)", alignItems: "flex-start" }}>
        <div style={{ position: "relative", flexShrink: 0 }}>
          {showThumbError ? (
            <div style={{
              width: 120,
              height: 90,
              borderRadius: "var(--radius-md)",
              border: "1px solid var(--border-primary)",
              backgroundColor: "var(--bg-tertiary)",
              display: "flex",
              alignItems: "center",
              justifyContent: "center",
              color: "var(--text-tertiary)",
              fontSize: "var(--text-xs)",
            }}>
              加载失败
            </div>
          ) : (
          <img
            src={thumb.blobUrl ?? ""}
            alt="thumbnail"
            style={{
              width: 120,
              height: 90,
              objectFit: "cover",
              borderRadius: "var(--radius-md)",
              border: "1px solid var(--border-primary)",
              cursor: "pointer",
              opacity: thumb.loading ? 0.5 : 1,
            }}
            onClick={() => setFullscreen(true)}
          />
          )}
          <button
            onClick={() => setFullscreen(true)}
            title="查看原图"
            style={{
              position: "absolute",
              bottom: 4,
              right: 4,
              padding: 2,
              border: "none",
              borderRadius: "var(--radius-sm)",
              backgroundColor: "rgba(0,0,0,0.6)",
              color: "#fff",
              cursor: "pointer",
              display: "flex",
              alignItems: "center",
            }}
          >
            <Maximize2 size={12} />
          </button>
        </div>

        <div style={{ flex: 1, minWidth: 0 }}>
          {resolution && (
            <p style={{ fontSize: "var(--text-xs)", color: "var(--text-secondary)", margin: "0 0 var(--space-1)" }}>
              {resolution}
            </p>
          )}
          {exif && (
            <div style={{ display: "flex", flexDirection: "column", gap: 2 }}>
              {exif.dateTime && (
                <div style={{ display: "flex", alignItems: "center", gap: "var(--space-1)", fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
                  <Clock size={10} /> {exif.dateTime}
                </div>
              )}
              {(exif.make || exif.model) && (
                <div style={{ display: "flex", alignItems: "center", gap: "var(--space-1)", fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
                  <Camera size={10} /> {exif.make} {exif.model}
                </div>
              )}
              {exif.gps && (
                <div style={{ display: "flex", alignItems: "center", gap: "var(--space-1)", fontSize: "var(--text-xs)", color: "var(--text-tertiary)" }}>
                  <MapPin size={10} /> {exif.gps.lat.toFixed(4)}, {exif.gps.lng.toFixed(4)}
                </div>
              )}
            </div>
          )}
          <button
            onClick={handleDownload}
            disabled={!full.blobUrl}
            style={{
              marginTop: "var(--space-2)",
              display: "flex",
              alignItems: "center",
              gap: "var(--space-1)",
              padding: "var(--space-1) var(--space-2)",
              border: "1px solid var(--border-primary)",
              borderRadius: "var(--radius-sm)",
              backgroundColor: "transparent",
              color: "var(--text-secondary)",
              fontSize: "var(--text-xs)",
              cursor: full.blobUrl ? "pointer" : "not-allowed",
              opacity: full.blobUrl ? 1 : 0.5,
            }}
          >
            <Download size={10} /> 下载原图
          </button>
        </div>
      </div>

      {fullscreen && (
        <div
          onClick={() => setFullscreen(false)}
          style={{
            position: "fixed",
            inset: 0,
            zIndex: 9999,
            backgroundColor: "rgba(0,0,0,0.9)",
            display: "flex",
            alignItems: "center",
            justifyContent: "center",
            cursor: "pointer",
          }}
        >
          {full.blobUrl && (
            <img
              src={full.blobUrl}
              alt="full"
              onClick={(e) => e.stopPropagation()}
              style={{ maxWidth: "95vw", maxHeight: "95vh", objectFit: "contain" }}
            />
          )}
          {full.loading && (
            <p style={{ color: "#fff", fontSize: "var(--text-sm)" }}>Loading original...</p>
          )}
          {full.error && (
            <p style={{ color: "var(--error)", fontSize: "var(--text-sm)" }}>Failed: {full.error}</p>
          )}
          <button
            onClick={() => setFullscreen(false)}
            style={{
              position: "absolute",
              top: 16,
              right: 16,
              padding: "var(--space-2)",
              border: "none",
              borderRadius: "50%",
              backgroundColor: "rgba(255,255,255,0.2)",
              color: "#fff",
              cursor: "pointer",
            }}
          >
            <X size={20} />
          </button>
        </div>
      )}
    </>
  );
}
