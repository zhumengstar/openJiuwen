export interface ReadSseFramesOptions {
  /** Stop shortly after a matching frame, while draining the rest of its event batch. */
  stopAfterFrame?: (frame: string) => boolean;
  stopAfterIdleMs?: number;
  /** Fail when heartbeats keep the connection open without business progress. */
  progressTimeoutMs?: number;
  isProgressFrame?: (frame: string) => boolean;
  createProgressTimeoutError?: () => Error;
}

/** Read SSE frames without losing boundaries split across network chunks. */
export async function* readSseFrames(
  body: ReadableStream<Uint8Array>,
  options: ReadSseFramesOptions = {},
): AsyncGenerator<string> {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let stopDeadline: number | undefined;
  const progressTimeoutMs = options.progressTimeoutMs !== undefined
    && Number.isFinite(options.progressTimeoutMs)
    && options.progressTimeoutMs > 0
    && options.isProgressFrame
    ? options.progressTimeoutMs
    : undefined;
  let progressDeadline = progressTimeoutMs === undefined ? undefined : Date.now() + progressTimeoutMs;
  let ended = false;
  try {
    while (true) {
      let timeout: ReturnType<typeof setTimeout> | undefined;
      const deadline = stopDeadline === undefined
        ? progressDeadline
        : progressDeadline === undefined
          ? stopDeadline
          : Math.min(stopDeadline, progressDeadline);
      const next = deadline === undefined
        ? await reader.read()
        : await Promise.race([
            reader.read(),
            new Promise<'timeout'>((resolve) => {
              timeout = setTimeout(resolve, Math.max(0, deadline - Date.now()), 'timeout');
            }),
          ]).finally(() => clearTimeout(timeout));
      if (next === 'timeout') {
        if (stopDeadline !== undefined && Date.now() >= stopDeadline) { break; }
        if (progressDeadline !== undefined && Date.now() >= progressDeadline) {
          throw options.createProgressTimeoutError?.()
            ?? new Error(`SSE business progress timeout after ${progressTimeoutMs}ms`);
        }
        continue;
      }
      buffer += next.done ? decoder.decode() : decoder.decode(next.value, { stream: true });
      let boundary: RegExpExecArray | null;
      while ((boundary = /\r?\n\r?\n|\r\r/.exec(buffer)) !== null) {
        const frame = buffer.slice(0, boundary.index);
        buffer = buffer.slice(boundary.index + boundary[0].length);
        if (frame.trim()) {
          if (stopDeadline === undefined && options.stopAfterFrame?.(frame)) {
            stopDeadline = Date.now() + (options.stopAfterIdleMs ?? 100);
            progressDeadline = undefined;
          } else if (progressDeadline !== undefined && options.isProgressFrame?.(frame)) {
            progressDeadline = Date.now() + progressTimeoutMs!;
          }
          yield frame;
        }
      }
      if (next.done) {
        ended = true;
        break;
      }
      if (stopDeadline !== undefined && Date.now() >= stopDeadline) { break; }
    }
    if (ended && buffer.trim()) { yield buffer; }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
}

export function parseSseFrame(raw: string): { event: string; data: string; id?: string } {
  let event = 'message';
  let id: string | undefined;
  const data: string[] = [];
  for (const line of raw.split(/\r\n|\r|\n/)) {
    const colon = line.indexOf(':');
    const field = colon < 0 ? line : line.slice(0, colon);
    const value = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '');
    if (field === 'event') { event = value; }
    else if (field === 'data') { data.push(value); }
    else if (field === 'id' && !value.includes('\0')) { id = value; }
  }
  return { event, data: data.join('\n'), ...(id !== undefined ? { id } : {}) };
}
