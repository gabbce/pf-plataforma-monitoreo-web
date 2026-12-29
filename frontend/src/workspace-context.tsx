import { createContext, useContext, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from 'react'
import { useLocation } from 'react-router'

import type { SessionSelection } from '@/session-refresh'
import type { ListSelection } from '@/views/session-history-view'
import type { MeasurementControls } from '@/views/session-measurements'
import type { Interval } from '@/web-data'

type Controls = {
  selection?: SessionSelection
  zoom?: { query: string; ranges: Record<string, Interval | undefined> }
  list?: Omit<ListSelection, 'total' | 'size'>
  dates?: ListSelection['dates']
  measurements?: MeasurementControls
  cut?: string
}
type Snapshot = Controls & { key: string; pathname: string }
type Scope = { resume?: Snapshot; save: (controls: Controls) => void; clear: () => void }
const Workspace = createContext<Scope>({ save() {}, clear() {} })

type Props = { identity: string; chassis?: string; active: boolean; children: ReactNode }

export function WorkspaceBoundary({ identity, chassis, active, children }: Props) {
  return (
    <WorkspaceScope key={JSON.stringify([identity, chassis])} active={active}>
      {children}
    </WorkspaceScope>
  )
}

function WorkspaceScope({ active, children }: Pick<Props, 'active' | 'children'>) {
  const { key, pathname } = useLocation()
  const snapshot = useRef<Snapshot>(undefined)
  const [resume, setResume] = useState<Snapshot>()
  // Only an interruption promotes the latest committed controls to initial state.
  useLayoutEffect(() => {
    if (snapshot.current?.key !== key || snapshot.current.pathname !== pathname) snapshot.current = undefined
    if (!active) setResume(snapshot.current)
    else if (resume && (resume.key !== key || resume.pathname !== pathname)) setResume(undefined)
  }, [active, key, pathname, resume])

  const scope = useMemo<Scope>(() => ({
    resume: resume?.key === key && resume.pathname === pathname ? resume : undefined,
    save(controls: Controls) {
      const previous = snapshot.current
      const sameEntry = previous?.key === key && previous.pathname === pathname
      snapshot.current = { ...(sameEntry ? previous : undefined), key, pathname, ...controls }
    },
    clear() {
      snapshot.current = undefined
      setResume(undefined)
    },
  }), [key, pathname, resume])
  return <Workspace value={scope}>{children}</Workspace>
}

// oxlint-disable-next-line react/only-export-components
export function useWorkspaceControls() {
  return useContext(Workspace)
}
