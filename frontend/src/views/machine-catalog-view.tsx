import { lazy, Suspense, useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { Link, useLocation, useMatch, useNavigate } from 'react-router'

import { MachinePage } from '@/components/app-layout'
import { EmptyStatus, LoadingStatus, QueryError } from '@/components/query-feedback'
import { ReadingSummary } from '@/components/reading-summary'
import { SessionChangeNotice, SessionPeriod, SessionSelector } from '@/components/session-controls'
import { Button } from '@/components/ui/button'
import { formatMeasurementTime, toChartSamples } from '@/readings'
import { useQuery } from '@/use-query'
import { useSessionRefresh } from '@/use-session-refresh'
import type { SessionSelection } from '@/session-refresh'
import { sessionDomain, sessionSource, type SessionSource } from '@/work-sessions'
import type { Interval, Machine, WebError } from '@/web-data'
import type { ListSelection } from '@/views/session-history-view'
import { useWorkspaceControls } from '@/workspace-context'

const SessionHistoryView = lazy(() => import('@/views/session-history-view'))
const MeasurementChart = lazy(() => import('@/components/measurement-chart').then(module => ({ default: module.MeasurementChart })))

type Props = { machine: Machine; onExpire: () => void; source?: SessionSource }

export function MachineCatalogView(props: Props) {
  const [denied, setDenied] = useState<WebError>()
  const { clear } = useWorkspaceControls()
  useLayoutEffect(() => {
    if (denied?.status === 403) clear()
  }, [denied, clear])
  if (denied) return <QueryError error={denied} onExpire={props.onExpire} onRetry={() => {}} />
  return <SessionWorkspace {...props} onDenied={setDenied} />
}

function SessionWorkspace({ machine, onExpire, source, onDenied }: Props & { onDenied: (error: WebError) => void }) {
  const { chassis } = machine
  const api = useMemo(() => source ?? sessionSource(chassis), [source, chassis])
  const path = '/maquinas/' + encodeURIComponent(chassis)
  const history = useMatch('/maquinas/:chassis/historico/:workSessionId?')
  const navigate = useNavigate()
  const { key, state } = useLocation()
  const { resume, save } = useWorkspaceControls()
  const [selection, setSelection] = useState<SessionSelection>(resume?.selection ?? {})
  const [zoom, setZoom] = useState(resume?.zoom)
  const [origins, setOrigins] = useState<Record<string, ListSelection>>(() => {
    const origin = history?.params.workSessionId ? state?.origin : key
    return origin && resume?.list ? { [origin]: resume.list } : {}
  })
  useLayoutEffect(() => {
    save({ selection, zoom })
  }, [save, selection, zoom])
  const selector = useRef<HTMLButtonElement>(null)
  const sessionContent = useCallback((node: HTMLDivElement | null) => {
    if (!node) return
    return () => {
      // A new cycle may have no samples and therefore no chart to receive focus.
      if (node.contains(document.activeElement)) selector.current?.focus({ preventScroll: true })
    }
  }, [])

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

  const { view, displayed, error, retry, inspect, edit, release } =
    useSessionRefresh(api, machine, selection, Boolean(history), !source, onDenied)
  const direct = useQuery(history && !view ? api.latest : undefined)
  const directError = direct.state.status === 'error' ? direct.state.error : undefined
  useEffect(() => {
    if (directError?.status === 401 || directError?.status === 403) onDenied(directError)
  }, [directError, onDenied])

  const { definitions, lastAuthenticatedContactAt } = view?.machine ?? machine
  const { asOf, latest, session, recent, readings, series } = view ?? {}
  const { range } = displayed
  const query = [chassis, session?.workSessionId, range?.from, range?.to].join(':')
  const previous = session?.workSessionId !== latest?.workSessionId
  const live = !previous && session?.status === 'IN_PROGRESS'
  const newCycle = previous && displayed.latestWhenSelected !== latest?.workSessionId
  const domain = session && series && asOf ? range ?? sessionDomain(session, asOf, series) : undefined

  function select(id: string) {
    release()
    setSelection(id === latest?.workSessionId ? {} : { id, latestWhenSelected: latest?.workSessionId })
  }

  function apply(range?: Interval) {
    release()
    setSelection(range || previous
      ? { id: session?.workSessionId, range, latestWhenSelected: displayed.latestWhenSelected ?? session?.workSessionId }
      : {})
  }

  function hold(open: boolean) {
    inspect(open ? session?.workSessionId : undefined)
  }

  if (history) {
    const cut = asOf ?? (direct.state.status === 'success' ? direct.state.data.asOf : undefined)
    if (directError) return <QueryError error={directError} onRetry={direct.retry} onExpire={onExpire} />
    if (!cut) return <LoadingStatus>Cargando sesiones…</LoadingStatus>
    return (
      <Suspense fallback={<LoadingStatus>Cargando histórico…</LoadingStatus>}>
        <SessionHistoryView machine={view?.machine ?? machine} api={api} initialCut={cut} sessionId={history.params.workSessionId?.toLowerCase()}
          origins={origins} remember={(key, entry) => setOrigins(previous => ({ ...previous, [key]: entry }))}
          onDenied={onDenied} onExpire={onExpire} />
      </Suspense>
    )
  }

  return (
    <MachinePage chassis={chassis}>
      {latest !== undefined && <SessionChangeNotice latest={latest} />}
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

      {view && error && (
        <p role="status" className="rounded-md border border-amber-600 bg-amber-50 p-3 text-sm text-amber-950">
          Actualización pendiente. Se conserva la última consulta disponible. Se reintentará automáticamente.
        </p>
      )}
      {session && recent && asOf && (
        <SessionSelector trigger={selector} session={session} recent={recent} previous={previous}
          newCycle={newCycle} asOf={asOf} onSelect={select}
          onList={() => void navigate(path + '/historico')} />
      )}
      {session === null ? <EmptyStatus>Esta máquina aún no tiene sesiones de trabajo.</EmptyStatus> : (
        <section aria-label="Últimas lecturas" aria-busy={displayed !== selection && !error} className="grid min-w-0 gap-4">
          {error && !view && <QueryError error={error} onRetry={retry} onExpire={onExpire} />}
          {(previous || session?.status === 'FINISHED') && <h2 className="text-lg font-semibold">Resumen histórico</h2>}
          {!readings && (error ? <ul>{definitions.map(d => <li key={d.definitionId}>{d.name}</li>)}</ul>
            : <LoadingStatus>Cargando últimas lecturas…</LoadingStatus>)}
          {readings && !readings.items.length && <EmptyStatus>Sin mediciones en esta sesión.</EmptyStatus>}
          {session && asOf && (
            <div key={session.workSessionId} ref={sessionContent} className="grid min-w-0 gap-6 md:grid-cols-2 lg:gap-x-12">
              <div className="md:col-span-2 md:row-start-2 md:border-t md:pt-5">
                <SessionPeriod session={session} asOf={asOf} range={range} onApply={apply}
                  onEditing={open => edit(open ? session.workSessionId : undefined)} />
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
                          chassis={chassis} asOf={Date.parse(asOf)} heading="h3" showAllStatuses
                          status={session.status} onInspect={hold} />
                      )}
                    </div>
                    {series && domain && (
                      <div className="min-w-0 md:row-start-3">
                        <Suspense fallback={<LoadingStatus>Cargando gráfico…</LoadingStatus>}>
                          <MeasurementChart key={query} onInspect={hold}
                            zoom={zoom?.query === query ? zoom.ranges[definitionId] : undefined}
                            onZoom={range => setZoom(current => ({
                              query,
                              ranges: { ...(current?.query === query ? current.ranges : {}), [definitionId]: range },
                            }))}
                            chassis={chassis} name={name} unit={unit} samples={toChartSamples(series[index], visibleGaps)}
                            from={domain.from} to={domain.to} asOf={live ? Date.parse(asOf) : undefined} />
                        </Suspense>
                      </div>
                    )}
                  </div>
                )
              })}
            </div>
          )}
        </section>
      )}
    </MachinePage>
  )
}
