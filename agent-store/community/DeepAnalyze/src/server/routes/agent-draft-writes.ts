/** Serial draft persistence and its debounce timer, scoped to one agent run. */
export function createAgentDraftWrites(onError: (error: unknown) => void) {
  let tail: Promise<void> | null = null;
  let timer: ReturnType<typeof setTimeout> | null = null;
  const cancelTimer = () => {
    if (timer) { clearTimeout(timer); timer = null; }
  };
  return {
    enqueue(write: () => Promise<unknown>) {
      tail = (tail ?? Promise.resolve()).then(write).catch(onError).then(() => {});
    },
    schedule(flush: () => void, delay: number) {
      cancelTimer();
      timer = setTimeout(() => { timer = null; flush(); }, delay);
    },
    cancelTimer,
    get tail() { return tail; },
  };
}
