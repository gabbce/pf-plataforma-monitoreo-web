import { createContext, useEffect, useState } from 'react'

import { managementData, signOut } from './management-data'
import { Background, exclusive, foreground, FIVE_MINUTES, INTERACTION_INTERVAL, readAccess, type Access } from './web-access'
import { WebError } from './web-data'

type Phase = 'checking' | 'anonymous' | 'active' | 'paused' | 'expired' | 'denied' | 'closing' | 'closed' | 'unavailable' | 'close-failed'
type State = { phase: Phase; identity: string; warning?: boolean; offline?: boolean }
const initial: State = { phase: 'checking', identity: '' }

// A visibility transition must finish its access check before restarting data queries.
export const AccessCheck = createContext<() => Promise<boolean>>(async () => true)

export function useWebAccess() {
  const [state, setState] = useState(initial)
  const [manager] = useState(() => createManager(setState))
  useEffect(() => manager.connect(), [manager])
  return { state, ...manager }
}

function createManager(publish: (state: State) => void) {
  let current = initial
  let access: Access | undefined
  let timer: number | undefined
  let interactionDue = 0
  let check: Promise<boolean> | undefined
  let lifetime = new AbortController()
  let channel: BroadcastChannel | undefined

  function show(phase: Phase, identity = '', offline = false) {
    current = {
      phase, identity, offline,
      warning: phase === 'active' && access && !access.automatic && access.expires - Date.now() <= FIVE_MINUTES,
    }
    publish(current)
  }

  function reset() {
    lifetime.abort()
    lifetime = new AbortController()
    check = undefined
    window.clearTimeout(timer)
    access = undefined
  }

  function end(phase: Phase) {
    reset()
    show(phase, phase === 'expired' ? current.identity : '')
  }

  function schedule() {
    window.clearTimeout(timer)
    if (!access || current.phase !== 'active') return
    const now = Date.now()
    const warning = !access.automatic && !current.warning ? access.expires - FIVE_MINUTES : Infinity
    const due = foreground() && !check ? access.activityDue : Infinity
    const next = Math.min(access.expires, due, warning)
    timer = window.setTimeout(() => {
      if (!access) return
      if (Date.now() >= access.expires) {
        show('paused', access.accountIdentity)
        if (foreground()) void verify()
      } else if (!check && foreground() && Date.now() >= access.activityDue) {
        void verify(true)
        schedule()
      } else {
        show('active', access.accountIdentity, current.offline)
        schedule()
      }
    }, Math.max(0, next - now))
  }

  function accept(result: Access, renewed = true) {
    if (renewed) interactionDue = Date.now() + INTERACTION_INTERVAL
    access = result
    show('active', result.accountIdentity)
    schedule()
  }

  async function validate(activity: boolean, signal: AbortSignal, resuming: boolean) {
    const previous = access
    const timeout = AbortSignal.any([signal, AbortSignal.timeout(30_000)])
    try {
      return await exclusive(timeout, async () => {
        let renew = Boolean(activity && foreground() && previous && previous.expires > Date.now())
        let result: Access
        try {
          result = await readAccess(timeout, renew ? 'activity' : undefined)
        } catch (error) {
          if (!(error instanceof WebError && error.status === 401)) throw error
          timeout.throwIfAborted()
          if (!foreground()) {
            show('paused', current.identity)
            return false
          }
          if (previous && !previous.automatic) throw error
          show('checking', current.identity)
          result = await readAccess(timeout, 'restore')
          renew = true
        }
        timeout.throwIfAborted()
        if (previous && (result.identity !== previous.identity || result.accountIdentity !== previous.accountIdentity)) {
          end('closed')
          return false
        }
        // A read-only status check must not postpone an already scheduled heartbeat.
        if (!renew && previous) result.activityDue = previous.activityDue
        accept(result, renew || !previous)
        return true
      })
    } catch (error) {
      if (signal.aborted) return false
      if (error instanceof Background) {
        if (current.phase !== 'active') show('paused', current.identity)
        return false
      }
      if (error instanceof WebError && error.status === 403) end('denied')
      else if (error instanceof WebError && error.status === 401) end(previous ? 'expired' : 'anonymous')
      else if (!resuming && previous && current.phase === 'active' && previous.expires > Date.now()) {
        interactionDue = Date.now() + INTERACTION_INTERVAL
        previous.activityDue = interactionDue
        show('active', previous.accountIdentity, true)
        schedule()
      } else show('unavailable', current.identity)
      return false
    }
  }

  function verify(activity = false, resuming = false) {
    if (check) return check
    const { signal } = lifetime
    check = validate(activity, signal, resuming).finally(() => {
      if (!signal.aborted) {
        check = undefined
        schedule()
      }
    })
    return check
  }

  function resume() {
    if (document.hidden) return
    if (current.phase === 'paused' && foreground()) void verify()
    else if (current.phase === 'active' && access) {
      if (Date.now() >= access.expires) show('paused', access.accountIdentity)
      void verify(Date.now() >= interactionDue, true)
    }
  }

  function interact() {
    if (!foreground()) return
    if (current.phase === 'paused') void verify()
    else if (access && current.phase === 'active' && Date.now() >= interactionDue) {
      void verify(true)
    }
  }

  function connect() {
    if ('BroadcastChannel' in window) {
      channel = new BroadcastChannel('pfc-web-access')
      channel.onmessage = event => {
        if (event.data === 'closed') end('closed')
        if (event.data === 'login' && current.phase !== 'closing') {
          reset()
          show('checking', current.identity)
          void verify()
        }
      }
    }
    window.addEventListener('focus', resume)
    window.addEventListener('blur', schedule)
    document.addEventListener('visibilitychange', resume, true)
    const inputs = ['pointerdown', 'keydown', 'wheel', 'touchstart'] as const
    for (const event of inputs) window.addEventListener(event, interact, { passive: true })
    void verify()
    return () => {
      reset()
      channel?.close()
      window.removeEventListener('focus', resume)
      window.removeEventListener('blur', schedule)
      document.removeEventListener('visibilitychange', resume, true)
      for (const event of inputs) window.removeEventListener(event, interact)
    }
  }

  async function login(identifier: string, password: string, signal: AbortSignal, rememberMe?: boolean) {
    const timeout = AbortSignal.any([signal, lifetime.signal, AbortSignal.timeout(30_000)])
    await exclusive(timeout, async () => {
      await managementData.signIn(identifier, password, timeout, rememberMe)
      timeout.throwIfAborted()
      channel?.postMessage('login')
      const result = await readAccess(timeout)
      timeout.throwIfAborted()
      accept(result)
    })
  }

  async function logout() {
    if (current.phase === 'closing') return
    reset()
    show('closing')
    const { signal } = lifetime
    try {
      const timeout = AbortSignal.any([signal, AbortSignal.timeout(30_000)])
      await exclusive(timeout, () => signOut(timeout))
      if (!signal.aborted) {
        channel?.postMessage('closed')
        end('closed')
      }
    } catch {
      if (!signal.aborted) show('close-failed')
    }
  }

  function expire() {
    // Data polling can withdraw access but can never restore it.
    if (current.phase !== 'active') return
    if (access?.automatic) {
      const previous = access
      reset()
      access = previous
      show('paused', previous.accountIdentity)
    } else end('expired')
  }

  return {
    connect, login, logout, expire,
    sameAccount: (identity: string) => current.identity === identity,
    retry: () => { show('checking', current.identity); void verify() },
    ready: async () => {
      if (check && !await check) return false
      return current.phase === 'active'
    },
  }
}
