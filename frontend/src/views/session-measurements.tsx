import { useCallback, useEffect, useMemo, useState } from 'react'

import { HistoryTable } from '@/components/history-table'
import { MeasurementChart } from '@/components/measurement-chart'
import { EmptyStatus, LoadingStatus, QueryError } from '@/components/query-feedback'
import { SessionStatus } from '@/components/session-controls'
import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Select, SelectContent, SelectGroup, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select'
import { duration, formatDateInput, formatMeasurementTime, sessionTime, toChartSamples } from '@/readings'
import { useQuery } from '@/use-query'
import { sessionDomain, sessionInterval, tableResults, type SessionSource, type WorkSession } from '@/work-sessions'
import type { Interval, Machine, WebError } from '@/web-data'

type Props = {
  machine: Machine
  api: SessionSource
  id: string
  asOf: string
  onExpire: () => void
  onDenied: (error: WebError) => void
}

type Draft = { definitionId: string; custom: boolean; from: string; to: string }
type Query = { fields: Draft; range?: Interval }

export function SessionMeasurements(props: Props) {
  const { machine, api, id, asOf, onExpire, onDenied } = props
  const load = useCallback((signal: AbortSignal) => api.detail(id, asOf, signal), [api, id, asOf])
  const { state, retry } = useQuery(load)

  return (
    <div className="grid min-w-0 gap-6">
      <h1 className="text-2xl font-bold tracking-tight md:text-4xl">Mediciones de la sesión</h1>
      {state.status === 'loading' ? <LoadingStatus>Cargando sesión…</LoadingStatus>
        : state.status === 'error' ? <HistoryError error={state.error} retry={retry} onExpire={onExpire} onDenied={onDenied} />
        : (
          <>
            <div className="grid gap-3">
              <div className="flex flex-wrap items-center gap-3">
                <h2 className="text-lg font-semibold">Chasis {machine.chassis}</h2>
                <SessionStatus status={state.data.status} />
              </div>
              <div className="flex flex-wrap gap-x-6 gap-y-2 text-sm text-muted-foreground">
                <span>Inicio · {sessionTime(state.data.startedAt)}</span>
                <span>Fin · {state.data.endedAt ? sessionTime(state.data.endedAt) : '—'}</span>
                <span>Duración · {duration(state.data.durationSeconds)}</span>
              </div>
            </div>
            {machine.definitions.length ? <MeasurementQuery {...props} session={state.data} />
              : <EmptyStatus>No hay variables disponibles para esta máquina.</EmptyStatus>}
          </>
        )}
    </div>
  )
}

function HistoryError({ error, retry, onExpire, onDenied }: Pick<Props, 'onDenied' | 'onExpire'> & {
  error: WebError
  retry: () => void
}) {
  const denied = error.status === 401 || error.status === 403
  useEffect(() => { if (denied) onDenied(error) }, [denied, onDenied, error])
  return denied ? null : <QueryError error={error} onRetry={retry} onExpire={onExpire} />
}

function MeasurementQuery({ session, machine, api, id, asOf, onExpire, onDenied }: Props & { session: WorkSession }) {
  const [draft, setDraft] = useState<Draft>(() => ({
    definitionId: machine.definitions.find(item => item.definitionId === 'engine.rpm')?.definitionId
      ?? machine.definitions[0].definitionId,
    custom: false,
    from: session.startedAt ? formatDateInput(Date.parse(session.startedAt), true) : '',
    to: formatDateInput(Date.parse(session.endedAt ?? asOf), true),
  }))
  const [applied, setApplied] = useState<Query>({ fields: draft })
  const [page, setPage] = useState(1)
  const [error, setError] = useState('')
  const { fields, range } = applied
  const pending = draft.definitionId !== fields.definitionId || draft.custom !== fields.custom ||
    (draft.custom && (draft.from !== fields.from || draft.to !== fields.to))
  const definition = machine.definitions.find(item => item.definitionId === fields.definitionId)
  const load = useCallback((signal: AbortSignal) =>
    api.series(id, asOf, applied.fields.definitionId, applied.range, signal), [api, id, asOf, applied])
  const { state, retry } = useQuery(load)
  const records = state.status === 'success' ? state.data : undefined
  const result = useMemo(() => {
    if (!records?.length) return
    const domain = range ?? sessionDomain(session, asOf, [records])
    const gaps = api.knownGaps?.(id, fields.definitionId) ?? []
    const visible = gaps.filter(t => t >= domain.from && (range ? t < domain.to : t <= domain.to))
    return { domain, samples: toChartSamples(records, visible), table: tableResults(records, asOf) }
  }, [api, asOf, fields.definitionId, id, range, records, session])

  function edit(patch: Partial<Draft>) {
    setDraft({ ...draft, ...patch })
    setError('')
  }

  function submit() {
    const interval = draft.custom ? sessionInterval(draft.from, draft.to, session, asOf) : undefined
    if (typeof interval === 'string') {
      setError(interval)
      return
    }
    setError('')
    setPage(1)
    setApplied({ fields: draft, range: interval })
  }

  return (
    <>
      <form aria-label="Consultar mediciones" noValidate onSubmit={event => { event.preventDefault(); submit() }}
        className="grid gap-4 md:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto] md:items-end lg:max-w-4xl">
        <div className="grid min-w-0 gap-2">
          <label htmlFor="history-variable" className="text-sm font-medium">Variable</label>
          <Select value={draft.definitionId} onValueChange={definitionId => edit({ definitionId })}>
            <SelectTrigger id="history-variable" aria-label="Variable" className="min-h-11 w-full"><SelectValue /></SelectTrigger>
            <SelectContent><SelectGroup>
              {machine.definitions.map(item => (
                <SelectItem key={item.definitionId} value={item.definitionId} className="min-h-11">{item.name}</SelectItem>
              ))}
            </SelectGroup></SelectContent>
          </Select>
        </div>
        <div className="grid min-w-0 gap-2">
          <label htmlFor="history-period" className="text-sm font-medium">Período</label>
          <Select value={draft.custom ? 'custom' : 'full'} onValueChange={value => edit({ custom: value === 'custom' })}>
            <SelectTrigger id="history-period" aria-label="Período" className="min-h-11 w-full"><SelectValue /></SelectTrigger>
            <SelectContent><SelectGroup>
              <SelectItem className="min-h-11" value="full">Sesión completa</SelectItem>
              <SelectItem className="min-h-11" value="custom">Intervalo personalizado</SelectItem>
            </SelectGroup></SelectContent>
          </Select>
        </div>
        {draft.custom && (['from', 'to'] as const).map(field => (
          <label key={field} className="grid min-w-0 gap-2 text-sm font-medium">
            {field === 'from' ? 'Desde' : 'Hasta · exclusivo'}
            <Input type="datetime-local" step="any" required name={field} className="min-h-11 min-w-0"
              value={draft[field]} onChange={event => edit({ [field]: event.currentTarget.value })}
              aria-invalid={Boolean(error)} aria-describedby={error ? 'range-error' : undefined} />
          </label>
        ))}
        <Button type="submit" className="min-h-11 md:col-start-3 md:row-start-1 md:min-w-32">Consultar</Button>
        {error ? <p id="range-error" role="alert" className="text-sm text-destructive md:col-span-full">{error}</p>
          : pending && <p role="status" className="text-sm text-muted-foreground md:col-span-full">
            Cambios pendientes. Pulsá «Consultar» para aplicarlos.
          </p>}
      </form>
      {state.status === 'loading' ? <LoadingStatus>Cargando mediciones…</LoadingStatus>
        : state.status === 'error' ? <HistoryError error={state.error} retry={retry} onExpire={onExpire} onDenied={onDenied} />
        : !definition ? <EmptyStatus>La variable ya no está disponible.</EmptyStatus>
        : (
          <section aria-label="Resultado de la consulta" className="grid min-w-0 gap-5">
            <div>
              <h2 className="text-lg font-semibold">{definition.name} · {definition.unit}</h2>
              <p className="text-sm text-muted-foreground">{range
                ? formatMeasurementTime(new Date(range.from).toISOString(), true) + ' – ' +
                  formatMeasurementTime(new Date(range.to).toISOString(), true) + ' (fin exclusivo)'
                : 'Sesión completa'}</p>
            </div>
            {result ? (
              <>
                <MeasurementChart chassis={machine.chassis} name={definition.name} unit={definition.unit}
                  samples={result.samples} from={result.domain.from} to={result.domain.to}
                  asOf={Date.parse(asOf)} showTitle={false} />
                <HistoryTable definition={definition} chassis={machine.chassis} results={result.table}
                  page={page} onPageChange={setPage} />
              </>
            ) : <EmptyStatus>{range ? 'Sin mediciones en este intervalo.' : 'Sin mediciones de esta variable en la sesión.'}</EmptyStatus>}
          </section>
        )}
    </>
  )
}
