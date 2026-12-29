import { useEffectEvent, useLayoutEffect, useMemo, useRef, useState } from 'react'
import { ChevronLeft, ChevronRight, Minus, Plus, RotateCcw } from 'lucide-react'
import { CartesianGrid, DefaultZIndexes, Line, LineChart, XAxis, YAxis, ZIndexLayer } from 'recharts'

import { fitWindow, scaleWindow, timeTicks } from '@/chart-window'
import { MeasurementPoints } from '@/components/measurement-points'
import { ReadingDetails } from '@/components/reading-panel'
import { Button } from '@/components/ui/button'
import { ChartContainer } from '@/components/ui/chart'
import { Sheet } from '@/components/ui/sheet'
import {
  formatAxisValue, formatMeasurementTime, formatReadingValue, qualityLabel,
  type ChartSample, type Measurement,
} from '@/readings'
import type { Interval } from '@/web-data'

// After a horizontal swipe the browser may suppress the next compatibility click.
// Handle a completed touch once, retaining native clicks for mouse and keyboard.
function SampleButton({ onActivate, ...props }: React.ComponentProps<typeof Button> & { onActivate: (button: HTMLButtonElement) => void }) {
  const contact = useRef<{ id: number; x: number; y: number; moved: boolean } | null>(null)

  function track(event: React.PointerEvent<HTMLButtonElement>) {
    const start = contact.current
    if (start && start.id === event.pointerId && Math.hypot(event.clientX - start.x, event.clientY - start.y) >= 5) {
      start.moved = true
    }
  }

  return <Button {...props}
    onPointerDown={event => {
      contact.current = event.pointerType === 'touch'
        ? { id: event.pointerId, x: event.clientX, y: event.clientY, moved: !event.isPrimary } : null
    }}
    onPointerMove={track}
    onPointerCancel={() => { contact.current = null }}
    onPointerUp={event => {
      track(event)
      const start = contact.current
      if (start?.id === event.pointerId && !start.moved &&
        event.currentTarget.contains(document.elementFromPoint(event.clientX, event.clientY))) onActivate(event.currentTarget)
    }}
    onClick={event => {
      if (!contact.current || event.detail === 0) onActivate(event.currentTarget)
    }}
  />
}

type MeasurementChartProps = Interval & {
  chassis: string
  name: string
  unit: string
  samples: ChartSample[]
  asOf?: number
  showTitle?: boolean
  onInspect?: (open: boolean) => void
  zoom?: Interval
  onZoom?: (range?: Interval) => void
}

const config = { value: { color: 'var(--chart-1)' } }

export function MeasurementChart({
  chassis, name, unit, samples, from, to, asOf, showTitle = true, onInspect, zoom, onZoom,
}: MeasurementChartProps) {
  const [localZoom, setLocalZoom] = useState<Interval>()
  const [activeId, setActiveId] = useState<string>()
  const [panelId, setPanelId] = useState<string>()
  const [touch, setTouch] = useState(false)
  const origin = useRef<SVGGElement>(null)
  const opener = useRef<HTMLButtonElement | null>(null)
  const bounds = from === to ? { from: from - 1000, to: to + 1000 } : { from, to }
  const selected = onZoom ? zoom : localZoom
  const visible = selected ? fitWindow(bounds, selected) : bounds
  const enlarged = visible.from !== bounds.from || visible.to !== bounds.to
  const axis = useMemo(() => timeTicks({ from: visible.from, to: visible.to }), [visible.from, visible.to])
  const { data, records } = useMemo(() => {
    const data = samples.filter(sample => sample.timestamp >= visible.from && sample.timestamp <= visible.to)
      .map(sample => ({ ...sample, value: sample.reading?.quality === 'VALID' ? sample.reading.value : null }))
    return { data, records: data.flatMap(sample => sample.reading ? [sample.reading] : []) }
  }, [samples, visible.from, visible.to])
  const index = records.findIndex(record => record.recordId === activeId)
  const active = records[index]
  const panel = records.find(record => record.recordId === panelId)

  if (activeId && !active) setActiveId(undefined)
  if (panelId && !panel) setPanelId(undefined)

  const inspect = useEffectEvent((open: boolean) => onInspect?.(open))
  useLayoutEffect(() => {
    if (!panelId) return
    inspect(true)
    return () => inspect(false)
  }, [panelId])

  function changeZoom(next?: Interval) {
    const full = next?.from === bounds.from && next.to === bounds.to
    const update = onZoom ?? setLocalZoom
    update(full ? undefined : next)
  }

  function step(direction: number) {
    const next = index < 0 ? (direction > 0 ? 0 : records.length - 1) : index + direction
    if (records[next]) setActiveId(records[next].recordId)
  }

  function open(reading: Measurement, trigger?: HTMLButtonElement) {
    opener.current = trigger ?? null
    setActiveId(reading.recordId)
    setPanelId(reading.recordId)
  }

  const anchor = active ? (Date.parse(active.occurredAt) - visible.from) / (visible.to - visible.from) : 0.5
  return (
    <figure className="min-w-0" aria-label={`Tendencia de ${name}`} data-from={visible.from} data-to={visible.to}>
      <figcaption className="mb-1 flex flex-wrap items-center justify-between gap-1">
        <span>
          {showTitle && <span className="block text-base font-semibold">{name}</span>}
          <span className="text-xs text-muted-foreground">{unit}</span>
        </span>
        {(records.length > 0 || enlarged) && (
          <div role="group" aria-label="Zoom temporal" className="flex items-center rounded-md border">
            <Button variant="ghost" size="icon" className="size-11" aria-label="Reducir" title="Reducir"
              disabled={!enlarged} onClick={() => changeZoom(scaleWindow(bounds, visible, 2, anchor))}><Minus /></Button>
            <Button variant="ghost" size="icon" className="size-11" aria-label="Ampliar" title="Ampliar"
              disabled={visible.to - visible.from <= 1} onClick={() => changeZoom(scaleWindow(bounds, visible, 0.5, anchor))}><Plus /></Button>
            <Button variant="ghost" size="icon" className="size-11" aria-label="Restablecer zoom" title="Restablecer zoom"
              disabled={!enlarged} onClick={() => changeZoom()}><RotateCcw /></Button>
          </div>
        )}
      </figcaption>
      {!records.length && !enlarged ? (
        <p className="py-8 text-sm text-muted-foreground">Sin mediciones en este período.</p>
      ) : (
        <div className="relative touch-pan-y select-none"
          onPointerDownCapture={event => setTouch(event.pointerType !== 'mouse')}
          onBlur={event => {
            if (!touch && !panelId && !event.currentTarget.contains(event.relatedTarget)) setActiveId(undefined)
          }}>
          <ChartContainer config={config} className="aspect-auto h-56 w-full">
            <LineChart accessibilityLayer={false} title={name} data={data} margin={{ top: 14, right: 18, bottom: 0, left: 0 }}>
              <CartesianGrid vertical={false} stroke="var(--border)" />
              <XAxis dataKey="timestamp" type="number" domain={[visible.from, visible.to]}
                ticks={axis.ticks} allowDataOverflow tickFormatter={axis.format} tickLine={false}
                axisLine={false} minTickGap={14} tickMargin={15} height={42} />
              <YAxis width={48} tickFormatter={formatAxisValue} tickLine={false} axisLine={false} domain={['auto', 'auto']} />
              <Line dataKey="value" type="linear" stroke="var(--color-value)" strokeWidth={2}
                dot={data.length === 1 ? () => <g /> : false} activeDot={false} connectNulls={false} isAnimationActive={false} />
              <ZIndexLayer zIndex={DefaultZIndexes.label + 1}>
                <MeasurementPoints {...{ bounds, visible, records, active, name, origin, open, step }}
                  preview={record => setActiveId(record?.recordId)} zoom={changeZoom} />
              </ZIndexLayer>
            </LineChart>
          </ChartContainer>
          {!records.length && <p className="pointer-events-none absolute inset-x-0 top-1/3 text-center text-sm">
            Sin mediciones en este intervalo.
          </p>}
          {active && !panel && (
            <div role="tooltip" data-record-id={active.recordId}
              className={`pointer-events-none absolute top-2 z-10 grid max-w-full gap-0.5 rounded-md border bg-background px-3 py-2 text-xs shadow-sm ${anchor > 0.5 ? 'left-0' : 'right-0'}`}>
              <time dateTime={active.occurredAt}>{formatMeasurementTime(active.occurredAt, true)}</time>
              <strong className="text-base">{formatReadingValue(active)} {active.unit}</strong>
              <span>Calidad · {qualityLabel(active.quality)}</span>
            </div>
          )}
        </div>
      )}
      {touch && active && (
        <div role="group" aria-label="Recorrer mediciones" className="flex touch-manipulation flex-wrap items-center justify-center gap-2 text-xs">
          <SampleButton variant="outline" size="icon" className="size-11" aria-label="Muestra anterior"
            disabled={index === 0} onActivate={() => step(-1)}><ChevronLeft /></SampleButton>
          <span aria-live="polite">{index + 1} de {records.length}</span>
          <SampleButton variant="outline" size="icon" className="size-11" aria-label="Muestra siguiente"
            disabled={index === records.length - 1} onActivate={() => step(1)}><ChevronRight /></SampleButton>
          <SampleButton variant="outline" className="min-h-11" onActivate={button => open(active, button)}>Ver detalle</SampleButton>
        </div>
      )}
      <Sheet open={Boolean(panel)} onOpenChange={show => { if (!show) setPanelId(undefined) }}>
        {panel && <ReadingDetails chassis={chassis} name={name} reading={panel} asOf={asOf}
          onCloseAutoFocus={event => {
            event.preventDefault()
            const target = opener.current?.isConnected ? opener.current : origin.current
            target?.focus({ preventScroll: true })
            opener.current = null
          }} />}
      </Sheet>
    </figure>
  )
}
