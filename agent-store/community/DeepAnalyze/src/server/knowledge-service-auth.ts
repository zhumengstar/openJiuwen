import { createHmac, randomUUID } from "node:crypto";

export const SERVICE_SECRET_HEADER = "X-Knowledge-Service-Secret";
export const ATTACHMENT_CAPABILITY_HEADER = "X-Attachment-Capability";

export function knowledgeServiceHeaders(tenantId: string, userId = tenantId, original?: Headers): Headers {
  const secret = process.env.KNOWLEDGE_SERVICE_SECRET?.trim();
  if (!secret) throw new Error("KNOWLEDGE_SERVICE_SECRET is required");
  const headers = new Headers(original);
  for (const name of [...headers.keys()]) {
    if (/^(authorization|cookie|host|x-(tenant|user|org|engine|knowledge|attachment|request|forwarded))/i.test(name)) headers.delete(name);
  }
  headers.set(SERVICE_SECRET_HEADER, secret);
  headers.set("X-Tenant-Id", tenantId);
  headers.set("X-User-Id", userId);
  headers.set("X-Request-Id", randomUUID());
  return headers;
}

export interface AttachmentManifestEntry { mediaId: string; fileName: string; mimeType: string; size: number; sha256: string }

export function attachmentCapability(tenantId: string, sessionId: string, mediaIds: string[], now = Date.now(), mediaManifest: AttachmentManifestEntry[] = []): string {
  const secret = process.env.KNOWLEDGE_SERVICE_SECRET?.trim();
  if (!secret) throw new Error("KNOWLEDGE_SERVICE_SECRET is required");
  const payload = Buffer.from(JSON.stringify({ tenantId, sessionId, mediaIds, mediaManifest, expiresAt: now + 60_000 })).toString("base64url");
  return `${payload}.${createHmac("sha256", secret).update(payload).digest("base64url")}`;
}
