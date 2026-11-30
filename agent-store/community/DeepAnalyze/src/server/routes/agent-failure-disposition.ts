/** Transport failure cannot override a bound remote execution or an unknown DB read. */
export async function agentFailureDisposition<T extends { status: string; engineTaskId?: string | null }>(
  flush: Promise<void> | null,
  read: () => Promise<T | undefined>,
): Promise<{ kind: 'terminal' | 'recovering' | 'failed'; canonical?: T }> {
  if (flush) { await flush; }
  try {
    const canonical = await read();
    if (canonical && ['completed', 'failed', 'cancelled'].includes(canonical.status)) {
      return { kind: 'terminal', canonical };
    }
    return { kind: canonical?.engineTaskId ? 'recovering' : 'failed', canonical };
  } catch {
    return { kind: 'recovering' };
  }
}
