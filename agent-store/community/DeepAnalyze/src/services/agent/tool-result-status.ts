/**
 * Determines whether a tool result represents an actual execution failure.
 *
 * Tool output can contain arbitrary user content (for example, a report that
 * discusses an error). Only structured top-level failure fields are reliable.
 */
export function isToolResultError(result: unknown, status?: unknown, isError?: unknown): boolean {
  if (isError === true) { return true; }
  let explicitSuccess = false;
  if (typeof status === 'string') {
    if (['error', 'failed', 'cancelled', 'canceled'].includes(status.toLowerCase())) { return true; }
    explicitSuccess = ['complete', 'completed', 'success', 'done'].includes(status.toLowerCase());
  }
  let value = result;
  if (typeof value === "string") {
    const text = value;
    try {
      value = JSON.parse(text);
    } catch {
      return !explicitSuccess && /^(?:error\s*:|tool execution error\s*:)/i.test(text.trim());
    }
  }

  if (!value || typeof value !== "object" || Array.isArray(value)) {
    return false;
  }

  const record = value as Record<string, unknown>;
  if (record.isError === true) { return true; }
  if (explicitSuccess) { return false; }
  if (typeof record.status === 'string' && ['failed', 'error', 'cancelled', 'canceled'].includes(record.status.toLowerCase())) { return true; }
  if (record.pushed === true) {
    return false;
  }
  if (record.pushed === false) {
    return true;
  }

  const error = record.error;
  return Boolean(error);
}
