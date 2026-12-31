import { useEffect, useRef, useState, type Ref } from 'react'
import { ChevronDown, CirclePlay, CircleStop } from 'lucide-react'

import { Button } from '@/components/ui/button'
import { Input } from '@/components/ui/input'
import { Select, SelectContent, SelectGroup, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select'
import { duration, formatDateInput, formatMeasurementTime, sessionTime } from '@/readings'
import { sessionInterval, type WorkSession } from '@/work-sessions'
import type { Interval } from '@/web-data'

const labels = {
  IN_PROGRESS: 'En curso',
  END_UNCONFIRMED: 'Finalización sin confirmar',
  FINISHED: 'Finalizada',
}

export function SessionStatus({ status }: { status: WorkSession['status'] }) {
  const theme = status === 'END_UNCONFIRMED' ? 'bg-amber-50 text-amber-900' : 'bg-muted'
  return <span className={`inline-flex w-fit rounded-md px-3 py-1 text-sm font-semibold ${theme}`}>{labels[status]}</span>
}

export function SessionChangeNotice({ latest }: { latest: WorkSession | null }) {
  const [previous, setPrevious] = useState(latest)
  const [notice, setNotice] = useState<WorkSession>()
  if (previous?.workSessionId !== latest?.workSessionId || previous?.status !== latest?.status) {
    setPrevious(latest)
    // A fresh pulse can resume the same unconfirmed cycle without a new start.
    if (latest?.status === 'FINISHED' || previous?.workSessionId !== latest?.workSessionId) {
      setNotice(latest ?? undefined)
    }
  }

  useEffect(() => {
    if (!notice) return
    const timer = window.setTimeout(() => setNotice(undefined), 8000)
    return () => window.clearTimeout(timer)
  }, [notice])

  const finished = notice?.status === 'FINISHED'
  const Icon = finished ? CircleStop : CirclePlay
  const time = finished ? notice.endedAt : notice?.startedAt
  return (
    <div role="status" aria-atomic="true" className="pointer-events-none fixed inset-x-3 top-4 z-40 flex justify-center">
      {notice && (
        <div className="flex items-center gap-3 rounded-lg bg-foreground px-4 py-3 text-sm text-background shadow-lg">
          <Icon aria-hidden="true" className="size-5 shrink-0" />
          <div className="flex flex-wrap gap-x-3">
            <strong>{finished ? 'Sesión finalizada' : 'Nueva sesión de trabajo'}</strong>{' '}
            {time && <time dateTime={time}>{sessionTime(time)}</time>}
          </div>
        </div>
      )}
    </div>
  )
}

function sessionLabel(session: WorkSession) {
  if (session.startedAt) return sessionTime(session.startedAt)
  return session.endedAt ? 'Fin ' + sessionTime(session.endedAt) : 'Inicio sin determinar'
}

export function SessionSelector({ trigger, session, recent, previous, newCycle, asOf, onSelect, onList }: {
  trigger: Ref<HTMLButtonElement>
  session: WorkSession
  recent: WorkSession[]
  previous: boolean
  newCycle: boolean
  asOf: string
  onSelect: (id: string) => void
  onList: () => void
}) {
  const choices = recent.slice(0, 3)
  if (!choices.some(item => item.workSessionId === session.workSessionId)) choices.push(session)
  const title = previous ? 'Sesión anterior' : session.status === 'IN_PROGRESS' ? 'Sesión actual' : 'Última sesión'
  const elapsed = session.status === 'IN_PROGRESS' && session.startedAt
    ? Math.floor((Date.parse(asOf) - Date.parse(session.startedAt)) / 1000)
    : null
  const dates = [
    ['Inicio', sessionTime(session.startedAt)],
    ['Fin', session.endedAt ? sessionTime(session.endedAt) : '—'],
    elapsed !== null && elapsed >= 0 ? ['Tiempo transcurrido', duration(elapsed)] : ['Duración', duration(session.durationSeconds)],
  ]

  return (
    <section aria-label="Sesión de trabajo" className="grid gap-5 rounded-lg bg-muted/60 p-3 md:p-5 xl:grid-cols-2 xl:items-center">
      <div className="grid gap-2">
        {newCycle && <p className="text-sm font-medium">Comenzó una nueva sesión de trabajo.</p>}
        <div className="flex flex-wrap items-center justify-between gap-x-2">
          <h2 className="text-sm font-semibold">Sesión de trabajo</h2>
          {previous && recent.length > 0 && (
            <Button variant="link" className="min-h-11 p-0" onClick={() => onSelect(recent[0].workSessionId)}>
              {recent[0].status === 'IN_PROGRESS'
                ? newCycle ? 'Ver sesión actual' : 'Volver a la actual'
                : 'Volver a la última'}
            </Button>
          )}
        </div>
        <div className="flex flex-wrap items-center gap-3">
          <Select value={session.workSessionId} onValueChange={id => id === 'list' ? onList() : onSelect(id)}>
            <SelectTrigger ref={trigger} aria-label="Elegir sesión" className="min-h-11 w-full bg-background text-xs sm:w-80 sm:text-sm">
              <SelectValue>{title} · {sessionLabel(session)}</SelectValue>
            </SelectTrigger>
            <SelectContent position="popper" align="start" className="max-w-[calc(100vw-2rem)]">
              <SelectGroup>
                {choices.map(item => (
                  <SelectItem key={item.workSessionId} value={item.workSessionId} className="min-h-12">
                    <span className="flex flex-wrap gap-x-3">
                      <span>{sessionLabel(item)}</span>
                      <span className="text-muted-foreground">{labels[item.status]}</span>
                    </span>
                  </SelectItem>
                ))}
                <SelectItem value="list" className="min-h-12 border-t font-semibold text-primary">Ver todas las sesiones</SelectItem>
              </SelectGroup>
            </SelectContent>
          </Select>
          <SessionStatus status={session.status} />
        </div>
      </div>
      <dl className="grid grid-cols-[1fr_1fr_0.8fr] gap-2 text-xs md:text-sm">
        {dates.map(([label, text]) => (
          <div key={label}>
            <dt className="mb-1 text-muted-foreground">{label}</dt>
            <dd className="font-semibold tabular-nums">{text}</dd>
          </div>
        ))}
      </dl>
    </section>
  )
}

export function SessionPeriod({ session, asOf, range, onApply, onEditing }: {
  session: WorkSession
  asOf: string
  range?: Interval
  onApply: (interval?: Interval) => void
  onEditing: (open: boolean) => void
}) {
  const [editing, setEditing] = useState<Interval>()
  const [error, setError] = useState('')
  const trigger = useRef<HTMLButtonElement>(null)
  function close() {
    setEditing(undefined)
    onEditing(false)
    setError('')
    trigger.current?.focus()
  }
  function apply(next?: Interval) {
    onApply(next)
    close()
  }
  return (
    <div className="grid gap-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h2 className="text-xl font-semibold"><span>Tendencias</span><span className="hidden sm:inline"> de la sesión</span></h2>
        <Button ref={trigger} variant="outline" className="min-h-11" aria-expanded={Boolean(editing)}
          onClick={() => {
            if (editing) return close()
            onEditing(true)
            setEditing(range ?? { from: Date.parse(session.startedAt ?? ''), to: Date.parse(session.endedAt ?? asOf) })
          }}>
          {range ? 'Intervalo personalizado' : 'Sesión completa'} <ChevronDown />
        </Button>
      </div>
      {range && !editing && (
        <div className="flex flex-wrap items-center gap-x-3 text-sm">
          {formatMeasurementTime(new Date(range.from).toISOString(), true)} – {formatMeasurementTime(new Date(range.to).toISOString(), true)}
          <Button variant="link" onClick={() => apply()} className="min-h-11 p-0">Restablecer</Button>
        </div>
      )}
      {editing && (
        <form className="grid w-full gap-4 rounded-lg border bg-background p-4 sm:max-w-xl sm:justify-self-end"
          aria-label="Intervalo personalizado"
          onKeyDown={event => { if (event.key === 'Escape') close() }}
          onSubmit={event => {
            event.preventDefault()
            const form = new FormData(event.currentTarget)
            const next = sessionInterval(String(form.get('from')), String(form.get('to')), session, asOf)
            if (typeof next === 'string') setError(next)
            else apply(next)
          }}>
          <div className="flex items-center justify-between">
            <h3 className="font-semibold">Intervalo personalizado</h3>
            <Button type="button" className="min-h-11" variant="link" onClick={close}>Cerrar</Button>
          </div>
          <div className="grid min-w-0 gap-3 sm:grid-cols-2">
            <label className="grid min-w-0 gap-1 text-sm">Desde
              <Input className="min-h-11" type="datetime-local" step="any" name="from" required
                defaultValue={Number.isFinite(editing.from) ? formatDateInput(editing.from, true) : ''} />
            </label>
            <label className="grid min-w-0 gap-1 text-sm">Hasta · exclusivo
              <Input className="min-h-11" type="datetime-local" step="any" name="to" required
                defaultValue={formatDateInput(editing.to, true)} />
            </label>
          </div>
          {error ? <p role="alert" className="text-sm text-destructive">{error}</p>
            : <p className="text-sm text-muted-foreground">Solo se recortan las tendencias.</p>}
          <div className="flex flex-wrap justify-between gap-2">
            <Button type="button" variant="outline" className="min-h-11" onClick={() => apply()}>Sesión completa</Button>
            <Button className="min-h-11" type="submit">Aplicar</Button>
          </div>
        </form>
      )}
    </div>
  )
}
