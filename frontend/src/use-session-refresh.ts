import { useContext, useEffect, useRef, useState } from 'react'

import { AccessCheck } from '@/use-web-access'
import { managementData } from '@/management-data'
import { readSessionView, refreshDelay, type SessionSelection, type SessionView } from '@/session-refresh'
import { WebError, type Machine } from '@/web-data'
import type { SessionSource } from '@/work-sessions'

const delay = refreshDelay(import.meta.env.VITE_SESSION_REFRESH_MS)

type Result = { selection: SessionSelection; view?: SessionView; error?: WebError }

export function useSessionRefresh(
  api: SessionSource, machine: Machine, selection: SessionSelection,
  history: boolean, live: boolean, onDenied: (error: WebError) => void,
) {
  const ready = useContext(AccessCheck)
  const [result, setResult] = useState<Result>()
  const [attempt, setAttempt] = useState(0)
  const lastCut = useRef<string>(undefined)
  const editing = useRef<string>(undefined)
  const inspecting = useRef<string>(undefined)

  function release() {
    editing.current = undefined
    inspecting.current = undefined
  }

  useEffect(() => {
    if (history) {
      release()
      return
    }
    let disposed = false
    let timer: number | undefined
    let active: AbortController | undefined

    function stop() {
      window.clearTimeout(timer)
      active?.abort()
      active = undefined
    }

    async function refresh() {
      if (document.hidden || active) return
      active = new AbortController()
      const { signal } = active
      const held = editing.current ?? inspecting.current
      const target = held && !selection.id ? { id: held } : selection
      const catalog = live && lastCut.current
        ? managementData.machine(machine.chassis, AbortSignal.any([signal, AbortSignal.timeout(30_000)]))
        : Promise.resolve(machine)
      try {
        const view = await readSessionView(api, catalog, target, signal, lastCut.current)
        if (signal.aborted) return
        // The user may have opened an editor or a reading while the request was in flight.
        const pinned = editing.current ?? inspecting.current
        if (!selection.id && pinned && view.session?.workSessionId !== pinned) return
        lastCut.current = view.asOf
        setResult({ selection, view })
      } catch (cause) {
        if (signal.aborted) return
        const error = cause instanceof WebError ? cause : new WebError(500)
        if (error.status === 401 || error.status === 403) {
          stop()
          onDenied(error)
          return
        }
        setResult(old => old?.view ? { ...old, error } : { selection, error })
      } finally {
        if (!signal.aborted) {
          active = undefined
          if (live) timer = window.setTimeout(refresh, delay)
        }
      }
    }

    function visibilityChanged() {
      stop()
      if (!document.hidden) void ready().then(allowed => {
        if (!disposed && allowed) void refresh()
      })
    }

    document.addEventListener('visibilitychange', visibilityChanged)
    void refresh()
    return () => {
      disposed = true
      document.removeEventListener('visibilitychange', visibilityChanged)
      stop()
    }
  }, [api, machine, selection, live, history, attempt, onDenied, ready])

  return {
    view: result?.view,
    displayed: result?.selection ?? selection,
    error: result?.error,
    retry: () => setAttempt(value => value + 1),
    release,
    edit: (id?: string) => { editing.current = id },
    inspect: (id?: string) => { inspecting.current = id },
  }
}
