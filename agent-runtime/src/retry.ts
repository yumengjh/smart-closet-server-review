import { setTimeout as delay } from 'node:timers/promises'

type Upstream = { status?: number; code?: string; name?: string; cause?: unknown; message?: string; headers?: Headers | Record<string, string> }
/** Only transient transport failures before content or a mutating tool dispatch may replay a model request. Issue #120: gateways also answer 500/504/529 or time out. */
export function transientModelError(error: unknown): boolean {
  const e = error as Upstream
  if (!e || typeof e !== 'object') return false
  return [500, 502, 503, 504, 529].includes(e.status ?? 0) || ['ECONNRESET', 'UND_ERR_SOCKET', 'ETIMEDOUT', 'UND_ERR_CONNECT_TIMEOUT'].includes(e.code || '') || e.name === 'APIConnectionTimeoutError'
    || /ECONNRESET|connection reset|socket hang up/i.test(e.message || '') || Boolean(e.cause && transientModelError(e.cause))
}
/** 429 is retried once, after the upstream's Retry-After (capped), because the limit is usually a short burst. */
export function rateLimitDelayMs(error: unknown): number | undefined {
  const e = error as Upstream
  if (!e || typeof e !== 'object' || e.status !== 429) return undefined
  const value = e.headers instanceof Headers ? e.headers.get('retry-after') : e.headers?.['retry-after']
  const seconds = Number(value)
  const ms = Number.isFinite(seconds) && value ? seconds * 1000 : value ? Date.parse(value) - Date.now() : 1000
  return Math.min(5000, Math.max(500, Number.isFinite(ms) ? ms : 1000))
}
export async function withTransientRetry<T>(operation: () => Promise<T>, safe: () => boolean, signal: AbortSignal, onRetry: () => void = () => {}): Promise<T> {
  let rateLimited = false
  for (let attempt = 0; ; attempt++) {
    signal.throwIfAborted()
    try { return await operation() }
    catch (error) {
      const wait = rateLimitDelayMs(error)
      if (wait !== undefined && !rateLimited && !signal.aborted && safe()) { rateLimited = true; onRetry(); await delay(wait, undefined, { signal }); continue }
      if (attempt >= 2 || signal.aborted || !safe() || !transientModelError(error)) throw error
      onRetry()
      await delay(300 * 2 ** attempt, undefined, { signal })
    }
  }
}
