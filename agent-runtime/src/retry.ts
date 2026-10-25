import { setTimeout as delay } from 'node:timers/promises'

/** Only transient transport failures before content or a mutating tool dispatch may replay a model request. */
export function transientModelError(error: unknown): boolean {
  const e = error as { status?: number; code?: string; cause?: unknown; message?: string }
  if (!e || typeof e !== 'object') return false
  return e.status === 502 || e.status === 503 || ['ECONNRESET', 'UND_ERR_SOCKET'].includes(e.code || '') || /ECONNRESET|connection reset|socket hang up/i.test(e.message || '') || Boolean(e.cause && transientModelError(e.cause))
}
export async function withTransientRetry<T>(operation: () => Promise<T>, safe: () => boolean, signal: AbortSignal, onRetry: () => void = () => {}): Promise<T> {
  for (let attempt = 0; ; attempt++) {
    signal.throwIfAborted()
    try { return await operation() }
    catch (error) {
      if (attempt >= 2 || signal.aborted || !safe() || !transientModelError(error)) throw error
      onRetry()
      await delay(300 * 2 ** attempt, undefined, { signal })
    }
  }
}
