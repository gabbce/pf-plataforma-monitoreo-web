import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from 'react'
import { Link, useMatch, useNavigate } from 'react-router'

import { MachineBreadcrumb } from '@/components/app-layout'
import { EmptyStatus, LoadingStatus, QueryError } from '@/components/query-feedback'
import { ReadingSummary } from '@/components/reading-summary'
import { SessionPeriod, SessionSelector, SessionStatus } from '@/components/session-controls'
import { Button } from '@/components/ui/button'
import { duration, formatMeasurementTime, sessionTime, toChartSamples } from '@/readings'
import { useQuery } from '@/use-query'
import { loadSeries, sessionDomain, sessionSource, type SessionSource, type WorkSession } from '@/work-sessions'
import type { Interval, Machine, WebError } from '@/web-data'

const MeasurementChart = lazy(() => import('@/components/measurement-chart').then(module => ({ default: module.MeasurementChart })))

type Props = { machine: Machine; onExpire: () => void; source?: SessionSource }

export function MachineCatalogView(props: Props) {
  const [denied, setDenied] = useState<WebError>()
  if (denied) return <QueryError error={denied} onExpire={props.onExpire} onRetry={() => {}} />
  return <SessionWorkspace {...props} onDenied={setDenied} />
}

function SessionWorkspace({ machine, onExpire, source, onDenied }: Props & { onDenied: (error: WebError) => void }) {
  const { chassis, definitions, lastAuthenticatedContactAt } = machine
  const api = useMemo(() => source ?? sessionSource(chassis), [source, chassis])
  const path = '/maquinas/' + encodeURIComponent(chassis)
  const history = Boolean(useMatch('/maquinas/:chassis/historico'))
  const navigate = useNavigate()
  const [selected, setSelected] = useState<string>()
  const [range, setRange] = useState<Interval>()
  const [page, setPage] = useState(1)
  const listPage = history ? page : 1

  useEffect(() => {
    if (history) return
    function onKey(event: KeyboardEvent) {
      if (event.key.toLowerCase() !== 'h' || event.altKey || event.ctrlKey || event.metaKey ||
        event.defaultPrevented || document.querySelector('[role="dialog"], [role="listbox"]') ||
        (event.target instanceof HTMLElement && event.target.closest('input,textarea,select,[contenteditable]'))) return
      event.preventDefault()
      void navigate(path + '/historico')
    }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [history, navigate, path])

  function select(id: string) {
    setSelected(id)
    setRange(undefined)
    if (history) void navigate(path)
  }

  const latest = useQuery(api.latest)
  const snapshot = latest.state.status === 'success' ? latest.state.data : undefined
  const asOf = snapshot?.asOf
  const current = snapshot?.session
  const id = selected ?? current?.workSessionId
  const previous = id !== current?.workSessionId
  const readList = useCallback((signal: AbortSignal) => api.list(asOf!, listPage, signal), [api, asOf, listPage])
  const list = useQuery(asOf && current ? readList : undefined)
  const readDetail = useCallback((signal: AbortSignal) => api.detail(id!, asOf!, signal), [api, id, asOf])
  const detail = useQuery(!history && id && asOf && previous ? readDetail : undefined)
  const session = previous ? (detail.state.status === 'success' ? detail.state.data : undefined) : current
  const readSummary = useCallback((signal: AbortSignal) => api.summary(id!, asOf!, signal), [api, id, asOf])
  const summary = useQuery(!history && session && asOf ? readSummary : undefined)
  const readSeries = useCallback((signal: AbortSignal) =>
    loadSeries(api, session!, asOf!, definitions.map(d => d.definitionId), range, signal),
  [api, session, asOf, definitions, range])
  const trends = useQuery(!history && session && asOf ? readSeries : undefined)

  const failures = [latest, list, detail, summary, trends].flatMap(query =>
    query.state.status === 'error' ? [{ error: query.state.error, retry: query.retry }] : [])
  const denied = failures.find(({ error }) => error.status === 401 || error.status === 403)
  const denial = denied?.error
  useEffect(() => {
    if (denial) onDenied(denial)
  }, [denial, onDenied])
  if (denial) return null

  const pageData = list.state.status === 'success' ? list.state.data : undefined
  const readings = summary.state.status === 'success' ? summary.state.data : undefined
  const series = trends.state.status === 'success' ? trends.state.data : undefined
  const domain = session && series && asOf ? range ?? sessionDomain(session, asOf, series) : undefined
  const issue = failures[0]
  const feedback = issue && <QueryError error={issue.error} onRetry={issue.retry} onExpire={onExpire} />
  const noSessions = current === null && <EmptyStatus>Esta máquina aún no tiene sesiones de trabajo.</EmptyStatus>

  if (history) return (
    <div className="grid gap-6">
      <MachineBreadcrumb chassis={chassis} history />
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div>
          <h1 className="text-2xl font-bold tracking-tight md:text-4xl">Histórico de sesiones</h1>
          <p className="mt-2 text-muted-foreground">Chasis {chassis} · Embolsadora de forrajes</p>
        </div>
        <Button variant="link" asChild className="min-h-11 px-0"><Link to={path}>Volver al resumen</Link></Button>
      </div>
      {feedback || noSessions || (pageData ?
        <section className="grid gap-4" aria-label="Sesiones de trabajo">
          <h2 className="text-lg font-semibold">{pageData.total} {pageData.total === 1 ? 'sesión' : 'sesiones'}</h2>
          <div className="divide-y border-y">
            {pageData.items.map(item => <SessionRow key={item.workSessionId} item={item} onSelect={select} />)}
          </div>
          {pageData.total > pageData.size && (
            <div className="flex flex-wrap items-center justify-between gap-2">
              <Button variant="outline" className="min-h-11" disabled={page === 1} onClick={() => setPage(page - 1)}>Anterior</Button>
              <span className="text-sm">Página {page} de {Math.ceil(pageData.total / pageData.size)}</span>
              <Button variant="outline" className="min-h-11" disabled={page * pageData.size >= pageData.total}
                onClick={() => setPage(page + 1)}>Siguiente</Button>
            </div>
          )}
        </section> : <LoadingStatus>Cargando sesiones…</LoadingStatus>)}
    </div>
  )

  return (
    <div className="grid min-w-0 gap-6 md:gap-8">
      <MachineBreadcrumb chassis={chassis} />
      <div className="grid grid-cols-[1fr_auto] items-center gap-1.5">
        <h1 className="text-2xl font-bold tracking-tight md:text-4xl">Chasis {chassis}</h1>
        <Button asChild className="min-h-11"><Link to={path + '/historico'} aria-label="Ver historial">
          <span className="hidden sm:inline">Ver historial</span><span className="sm:hidden">Historial</span>
        </Link></Button>
        <p className="col-span-2 text-muted-foreground md:text-xl">Embolsadora de forrajes</p>
        <p className="col-span-2 text-sm text-muted-foreground">
          Último contacto con la máquina:{' '}
          {lastAuthenticatedContactAt ? <time dateTime={lastAuthenticatedContactAt}>{formatMeasurementTime(lastAuthenticatedContactAt)}</time> : 'Sin contacto registrado'}
        </p>
      </div>

      {session && pageData && (
        <SessionSelector session={session} recent={pageData.items} previous={previous} onSelect={select}
          onList={() => void navigate(path + '/historico')} />
      )}
      {noSessions || (
        <section aria-label="Últimas lecturas" className="grid min-w-0 gap-4">
          {feedback}
          {(previous || session?.status === 'FINISHED') && <h2 className="text-lg font-semibold">Resumen histórico</h2>}
          {!readings && (issue ? <ul>{definitions.map(d => <li key={d.definitionId}>{d.name}</li>)}</ul>
            : <LoadingStatus>Cargando últimas lecturas…</LoadingStatus>)}
          {readings && !readings.items.length && <EmptyStatus>Sin mediciones en esta sesión.</EmptyStatus>}
          {session && asOf && (
            <div key={session.workSessionId} className="grid min-w-0 gap-6 md:grid-cols-2 lg:gap-x-12">
              <div className="md:col-span-2 md:row-start-2 md:border-t md:pt-5">
                <SessionPeriod session={session} asOf={asOf} range={range} onApply={setRange} />
              </div>
              {definitions.map((definition, index) => {
                const { definitionId, name, unit } = definition
                const gaps = api.knownGaps?.(session.workSessionId, definitionId) ?? []
                const visibleGaps = domain ? gaps.filter(t => t >= domain.from && (range ? t < domain.to : t <= domain.to)) : []
                return (
                  <div key={definitionId} className="grid min-w-0 gap-3 md:contents">
                    <div className="md:row-start-1">
                      {readings && (
                        <ReadingSummary definition={definition} reading={readings.items.find(item => item.measurement.definitionId === definitionId)}
                          chassis={chassis} asOf={Date.parse(asOf)} heading="h3" showAllStatuses />
                      )}
                    </div>
                    {series && domain && (
                      <div className="min-w-0 md:row-start-3">
                        <Suspense fallback={<LoadingStatus>Cargando gráfico…</LoadingStatus>}>
                          <MeasurementChart key={domain.from + ':' + domain.to}
                            chassis={chassis} name={name} unit={unit} samples={toChartSamples(series[index], visibleGaps)}
                            from={domain.from} to={domain.to} asOf={Date.parse(asOf)} />
                        </Suspense>
                      </div>
                    )}
                  </div>
                )
              })}
              {!series && !issue && <LoadingStatus>Cargando tendencias…</LoadingStatus>}
            </div>
          )}
        </section>
      )}
    </div>
  )
}

function SessionRow({ item, onSelect }: { item: WorkSession; onSelect: (id: string) => void }) {
  return (
    <button type="button" onClick={() => onSelect(item.workSessionId)}
      className="grid w-full cursor-pointer items-center gap-2 py-4 text-left text-sm hover:bg-muted/50 focus-visible:outline-ring md:grid-cols-[1fr_1fr_0.8fr_1.2fr_auto] md:gap-4 md:px-2">
      <span><span className="block text-xs text-muted-foreground">Inicio</span>{sessionTime(item.startedAt)}</span>
      <span><span className="block text-xs text-muted-foreground">Fin</span>{item.endedAt ? sessionTime(item.endedAt) : '—'}</span>
      <span><span className="block text-xs text-muted-foreground">Duración</span>{duration(item.durationSeconds)}</span>
      <SessionStatus status={item.status} />
      <span className="font-semibold text-primary">Ver en la ficha</span>
    </button>
  )
}
