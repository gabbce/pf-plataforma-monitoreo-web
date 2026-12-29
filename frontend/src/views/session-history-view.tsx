import { useCallback, useEffect, useLayoutEffect, useRef, useState } from 'react'
import { Link, useLocation } from 'react-router'

import { MachinePage } from '@/components/app-layout'
import { EmptyStatus, LoadingStatus, QueryError } from '@/components/query-feedback'
import { SessionStatus } from '@/components/session-controls'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { duration, sessionTime } from '@/readings'
import { useQuery } from '@/use-query'
import { WebError, type Interval, type Machine } from '@/web-data'
import { sessionDates, type SessionPage, type SessionSource } from '@/work-sessions'
import { SessionMeasurements } from '@/views/session-measurements'
import { useWorkspaceControls } from '@/workspace-context'

type Props = {
  machine: Machine
  api: SessionSource
  initialCut: string
  sessionId?: string
  origins: Record<string, ListSelection>
  remember: (key: string, entry: ListSelection) => void
  onDenied: (error: WebError) => void
  onExpire: () => void
}

type Filter = { from: string; to: string }
export type ListSelection = {
  dates: Filter
  range?: Interval
  page: number
  asOf?: string
  total?: number
  size?: number
  selected?: string
}

const emptyDates = { from: '', to: '' }

function listControls({ dates, range, page, asOf, selected }: ListSelection) {
  return { dates, range, page, asOf, selected }
}

export default function SessionHistoryView({ machine, api, initialCut, sessionId, origins, remember, onDenied, onExpire }: Props) {
  const path = '/maquinas/' + encodeURIComponent(machine.chassis)
  const { key, state } = useLocation()
  // History entries carry only an opaque key. Filters and cuts stay in the authorized workspace.
  const origin = state?.origin
  const selection = origins[key] ?? origins[origin] ?? { dates: emptyDates, page: 1, asOf: initialCut }
  const { resume, save } = useWorkspaceControls()
  const cut = resume?.cut ?? selection.asOf ?? initialCut
  useLayoutEffect(() => {
    if (sessionId) save({ cut, list: origin && origins[origin] ? listControls(origins[origin]) : undefined })
  }, [sessionId, cut, origin, origins, save])

  return (
    <MachinePage chassis={machine.chassis} history>
      {sessionId ? (
        <>
          <div className="flex flex-wrap justify-between">
            <Button variant="link" asChild className="min-h-11 px-0"><Link to={path + '/historico'} state={{ origin }}>Todas las sesiones</Link></Button>
            <Button variant="link" asChild className="min-h-11 px-0"><Link to={path}>Volver al resumen</Link></Button>
          </div>
          {/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(sessionId)
            ? <SessionMeasurements key={key} machine={machine} api={api} id={sessionId}
                asOf={cut} onDenied={onDenied} onExpire={onExpire} />
            : <EmptyStatus>La información solicitada ya no está disponible.</EmptyStatus>}
        </>
      ) : (
        <>
          <div className="flex flex-wrap items-start justify-between gap-2">
            <div>
              <h1 className="text-2xl font-bold tracking-tight md:text-4xl">Histórico de sesiones</h1>
              <p className="mt-2 text-muted-foreground">Chasis {machine.chassis} · Embolsadora de forrajes</p>
            </div>
            <Button variant="link" asChild className="min-h-11 px-0"><Link to={path}>Volver al resumen</Link></Button>
          </div>
          <SessionList key={key} api={api} path={path} initial={selection} remember={remember}
            onDenied={onDenied} onExpire={onExpire} />
        </>
      )}
    </MachinePage>
  )
}

function SessionList({ api, path, initial, remember, onDenied, onExpire }: Pick<Props, 'api' | 'remember' | 'onDenied' | 'onExpire'> & {
  path: string
  initial: ListSelection
}) {
  const { key } = useLocation()
  const { resume, save } = useWorkspaceControls()
  const [selection, setSelection] = useState(initial)
  const [draft, setDraft] = useState(resume?.dates ?? selection.dates)
  const [error, setError] = useState('')
  const pending = draft.from !== selection.dates.from || draft.to !== selection.dates.to
  const load = useCallback(async (signal: AbortSignal) => {
    const result = await api.list(selection.asOf, selection.page, signal, selection.range)
    if (selection.total !== undefined && (result.total !== selection.total || result.size !== selection.size)) {
      throw new WebError(500)
    }
    return result
  }, [api, selection])
  const { state, retry } = useQuery(load)
  const asOf = state.status === 'success' ? state.data.asOf : selection.asOf
  useLayoutEffect(() => {
    save({ list: { ...listControls(selection), asOf }, dates: draft })
  }, [selection, asOf, draft, save])
  const failure = state.status === 'error' ? state.error : undefined
  const denied = failure?.status === 401 || failure?.status === 403 ? failure : undefined
  useEffect(() => {
    if (denied) onDenied(denied)
  }, [denied, onDenied])
  if (denied) return null

  function apply(dates: Filter) {
    const range = sessionDates(dates.from, dates.to)
    if (typeof range === 'string') {
      setError(range)
      return
    }
    setError('')
    setDraft(dates)
    const next = { dates, range, page: 1 }
    remember(key, next)
    setSelection(next)
  }

  return (
    <>
      <form aria-label="Buscar sesiones" noValidate onSubmit={event => { event.preventDefault(); apply(draft) }}
        className="grid grid-cols-2 items-end gap-3 md:flex md:flex-wrap md:gap-4">
        {(['from', 'to'] as const).map(field => (
          <label key={field} className="grid min-w-0 gap-2 text-sm font-medium md:w-48 lg:w-60">
            {field === 'from' ? 'Desde' : 'Hasta'}
            <Input type="date" name={field} value={draft[field]} className="min-h-11 min-w-0 bg-background"
              aria-invalid={Boolean(error)} aria-describedby={error ? 'dates-error' : undefined}
              onChange={event => {
                setError('')
                setDraft({ ...draft, [field]: event.currentTarget.value })
              }} />
          </label>
        ))}
        <Button type="submit" className="min-h-11 md:min-w-32">Consultar</Button>
        <Button type="button" variant="link" className="min-h-11" onClick={() => apply(emptyDates)}>Restablecer</Button>
      </form>
      {error ? <p id="dates-error" role="alert" className="text-sm text-destructive">{error}</p>
        : pending && <p role="status" className="text-sm text-muted-foreground">Cambios pendientes. Pulsá «Consultar» para aplicarlos.</p>}
      {state.status === 'loading' ? <LoadingStatus>Cargando sesiones…</LoadingStatus>
        : state.status === 'error' ? <QueryError error={state.error} onRetry={retry} onExpire={onExpire} />
        : state.data.total === 0 ? <EmptyStatus>{selection.range
          ? 'No hay sesiones que coincidan con estas fechas.' : 'Esta máquina aún no tiene sesiones de trabajo.'}</EmptyStatus>
        : <SessionRows result={state.data} selection={selection} path={path} onChange={entry => {
            remember(key, entry)
            if (!entry.selected) setSelection(entry)
          }} />}
    </>
  )
}

function SessionRows({ result, selection, path, onChange }: {
  result: SessionPage
  selection: ListSelection
  path: string
  onChange: (selection: ListSelection) => void
}) {
  const { asOf, page, size, total } = result
  const pageCount = Math.ceil(total / size)
  const { key } = useLocation()
  const origin = useRef<HTMLAnchorElement>(null)
  const heading = useRef<HTMLHeadingElement>(null)
  useEffect(() => {
    if (origin.current) origin.current.focus()
    else if (selection.total !== undefined) heading.current?.focus()
  }, [selection.total])

  function save(nextPage: number, selected?: string) {
    onChange({ ...selection, asOf, total, size, page: nextPage, selected })
  }

  return (
    <section className="grid gap-4" aria-label="Sesiones de trabajo">
      <h2 ref={heading} tabIndex={-1} className="text-lg font-semibold focus-visible:outline-ring">
        {total} {total === 1 ? 'sesión' : 'sesiones'}
        {selection.range && <span className="ml-2 text-sm font-normal text-muted-foreground">
          {selection.dates.from.split('-').reverse().join('/')} – {selection.dates.to.split('-').reverse().join('/')}
        </span>}
      </h2>
      <div className="divide-y border-y">
        <div className="hidden bg-muted px-3 py-3 text-sm font-semibold md:grid md:grid-cols-[1.25fr_1.25fr_1fr_1.3fr_6rem] md:gap-3" aria-hidden="true">
          <span>Inicio</span><span>Fin</span><span>Duración</span><span>Estado</span>
        </div>
        {result.items.map(item => {
          const selected = item.workSessionId === selection.selected
          return (
            <Link key={item.workSessionId} ref={selected ? origin : undefined}
              to={path + '/historico/' + encodeURIComponent(item.workSessionId)} state={{ origin: key }}
              onClick={event => {
                if (!event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey && event.button === 0) save(page, item.workSessionId)
              }}
              className="grid min-h-16 items-center gap-2 py-4 text-sm tabular-nums hover:bg-muted/50 focus-visible:outline-2 focus-visible:outline-ring md:grid-cols-[1.25fr_1.25fr_1fr_1.3fr_6rem] md:gap-3 md:px-3">
              <span><span className="mr-2 text-muted-foreground md:sr-only">Inicio</span>{sessionTime(item.startedAt)}</span>
              <span><span className="mr-2 text-muted-foreground md:sr-only">Fin</span>{item.endedAt ? sessionTime(item.endedAt) : '—'}</span>
              <span><span className="mr-2 text-muted-foreground md:sr-only">Duración</span>{duration(item.durationSeconds)}</span>
              <SessionStatus status={item.status} />
              <span className="font-semibold text-primary md:text-right">Ver sesión</span>
            </Link>
          )
        })}
      </div>
      {pageCount > 1 && (
        <nav aria-label="Paginación de sesiones" className="flex flex-wrap items-center justify-between gap-2">
          <Button variant="outline" className="min-h-11" disabled={page === 1} onClick={() => save(page - 1)}>Anterior</Button>
          <span role="status" className="text-sm">Página {page} de {pageCount}</span>
          <Button variant="outline" className="min-h-11" disabled={page === pageCount} onClick={() => save(page + 1)}>Siguiente</Button>
        </nav>
      )}
    </section>
  )
}
