// SPDX-License-Identifier: Apache-2.0
import { existsSync, lstatSync, realpathSync, mkdirSync, openSync, closeSync, fstatSync, readSync, constants } from "node:fs";
import { join, resolve, relative, sep, isAbsolute } from "node:path";

function samePath(a: string, b: string): boolean {
  return process.platform === "win32" ? a.toLowerCase() === b.toLowerCase() : a === b;
}

/** The configured root is trusted; session/item descendants must not redirect through links. */
export function guardedMediaItemDir(dataDir: string, sessionId: string, mediaId: string): string | null {
  if (![sessionId, mediaId].every(id => /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(id))) throw new Error("Invalid media reference");
  if (!existsSync(dataDir)) return null;
  const root = realpathSync(dataDir);
  let current = root;
  for (const part of ["sessions", sessionId, "media", mediaId]) {
    current = join(current, part);
    if (!existsSync(current)) return null;
    const stat = lstatSync(current);
    if (stat.isSymbolicLink() || !stat.isDirectory() || !samePath(realpathSync(current), resolve(current))) throw new Error("Shared media directory rejected");
  }
  return current;
}

export function guardMediaFile(itemDir: string, path: string): void {
  const rel = relative(itemDir, path);
  if (isAbsolute(rel) || rel === ".." || rel.startsWith(".." + sep)) throw new Error("Shared media file rejected");
  if (lstatSync(path).isSymbolicLink() || !lstatSync(path).isFile() || !samePath(realpathSync(path), resolve(path))) throw new Error("Shared media file rejected");
}

export function guardedVolumeDirectory(dataDir: string, segments: string[]): string {
  let current = realpathSync(dataDir);
  for (const part of segments) {
    if (!/^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/.test(part)) throw new Error("Invalid volume directory");
    current = join(current, part);
    if (!existsSync(current)) mkdirSync(current);
    if (lstatSync(current).isSymbolicLink() || !lstatSync(current).isDirectory() || !samePath(realpathSync(current), resolve(current))) throw new Error("Volume directory rejected");
  }
  return current;
}

/** A concurrent size change cannot cause readFile-style allocation beyond the authorized size. */
export function readBoundedMediaFile(path: string, expectedSize: number): Buffer {
  const fd = openSync(path, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0));
  try {
    if (!fstatSync(fd).isFile() || fstatSync(fd).size !== expectedSize) throw new Error("Attachment changed during reading");
    const data = Buffer.alloc(expectedSize);
    let offset = 0;
    while (offset < expectedSize) {
      const count = readSync(fd, data, offset, expectedSize - offset, offset);
      if (count === 0) throw new Error("Attachment changed during reading");
      offset += count;
    }
    if (fstatSync(fd).size !== expectedSize) throw new Error("Attachment changed during reading");
    return data;
  } finally { closeSync(fd); }
}

/** Session uploads retain the existing per-file media limit; transport also bounds aggregate memory. */
export function attachmentByteLimits(): { maxFileBytes: number; maxTotalBytes: number } {
  const mb = (name: string, fallback: number): number => {
    const raw = process.env[name]?.trim();
    const value = raw ? Number(raw) : fallback;
    return Number.isFinite(value) && value >= 0 && value <= Number.MAX_SAFE_INTEGER / (1024 * 1024)
      ? Math.floor(value * 1024 * 1024) : fallback * 1024 * 1024;
  };
  const maxFileBytes = mb("DA_UPLOAD_MAX_MEDIA_MB", 500);
  return { maxFileBytes, maxTotalBytes: mb("KNOWLEDGE_ATTACHMENT_MAX_TOTAL_MB", Math.max(500, maxFileBytes / (1024 * 1024))) };
}
