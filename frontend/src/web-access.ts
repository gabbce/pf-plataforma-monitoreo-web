import { csrfToken, request } from './management-data.ts'
import { WebError } from './web-data.ts'

export const foreground = () => !document.hidden && document.hasFocus()
export class Background extends Error {}

export const FIVE_MINUTES = 300_000
export const INTERACTION_INTERVAL = 60_000

type Status = {
  accountIdentity: string
  identity: string
  serverTime: string
  expiresAt: string
  absoluteExpiresAt: string
  rememberUntil: string | null
}

export type Access = {
  accountIdentity: string
  identity: string
  expires: number
  automatic: boolean
  activityDue: number
}

// Use server-relative durations so a workstation's clock offset cannot extend a session.
export function accessTiming(status: Status, started: number, renewed = false): Access {
  const now = Date.parse(status.serverTime)
  const remembered = status.rememberUntil === null ? null : Date.parse(status.rememberUntil)
  const expires = Math.min(Date.parse(status.expiresAt), Date.parse(status.absoluteExpiresAt), remembered ?? Infinity)
  if (!status.accountIdentity || !status.identity || !Number.isFinite(now) || !Number.isFinite(expires) || expires <= now) throw new WebError(500)
  return {
    accountIdentity: status.accountIdentity,
    identity: status.identity,
    expires: started + (expires - now),
    automatic: remembered !== null && remembered > expires,
    activityDue: !renewed && expires < Math.min(Date.parse(status.absoluteExpiresAt), remembered ?? Infinity)
      && expires - now <= FIVE_MINUTES ? started : started + FIVE_MINUTES,
  }
}

export async function readAccess(signal: AbortSignal, action?: 'activity' | 'restore') {
  const token = action && await csrfToken(action === 'activity' ? '/auth/csrf?purpose=logout' : '/auth/csrf', signal)
  if (action && !foreground()) throw new Background()
  const started = Date.now()
  const response = await request('/auth/session' + (action ? '/' + action : ''), signal, 200,
    token ? { method: 'POST', headers: { 'X-CSRF-TOKEN': token } } : {})
  const access = accessTiming(await response.json(), started, Boolean(action))
  if (access.expires <= Date.now()) throw new WebError(500)
  return access
}

// Keep the entire CSRF + cookie exchange under a single same-origin lock.
export async function exclusive<T>(signal: AbortSignal, work: () => Promise<T>): Promise<T> {
  signal.throwIfAborted()
  if (!navigator.locks) return work()
  return navigator.locks.request('pfc-web-access', { signal }, work)
}
