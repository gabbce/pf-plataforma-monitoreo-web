import { useRef, useState, type MouseEvent } from 'react'
import {
  CartesianGrid, DefaultZIndexes, Line, LineChart, usePlotArea, useXAxisScale, useYAxisScale, XAxis, YAxis, ZIndexLayer,
} from 'recharts'

import { ReadingDetails } from '@/components/reading-panel'
import { ChartContainer, type ChartConfig } from '@/components/ui/chart'
import { Select, SelectContent, SelectGroup, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select'
import { Sheet } from '@/components/ui/sheet'
import {
  formatAge,
  formatAxisValue,
  formatClockTime,
  formatMeasurementTime,
  formatReadingValue,
  qualityLabel,
  type ChartSample,
  type Measurement,
} from '@/readings'

type MeasurementChartProps = {
  chassis: string
  name: string
  unit: string
  samples: ChartSample[]
  from: number
  to: number
  asOf: number
  showTitle?: boolean
  onInspect?: (open: boolean) => void
}

const chartValue = (reading: Measurement | null) => {
  if (!reading) return 'Sin datos'
  return reading.quality === 'VALID'
    ? `${formatReadingValue(reading)} ${reading.unit}`
    : qualityLabel(reading.quality)
}

type Point = { x: number; y: number; reading: Measurement }

function MeasurementPoints({ records, name, asOf, onSelect }: {
  records: Measurement[]
  name: string
  asOf: number
  onSelect: (group: Measurement[], origin: SVGGElement) => void
}) {
  const area = usePlotArea()
  const scaleX = useXAxisScale()
  const scaleY = useYAxisScale()
  const [activeId, setActiveId] = useState<string>()
  const touch = useRef(false)
  if (!area || !scaleX) return null

  const points: Point[] = []
  for (const reading of records) {
    const x = scaleX(Date.parse(reading.occurredAt))
    // Invalid readings are marked below the plot, never projected as a zero.
    const y = reading.quality === 'VALID' && reading.value !== null
      ? scaleY?.(reading.value)
      : area.y + area.height + 10
    if (x !== undefined && y !== undefined) points.push({ x, y, reading })
  }
  if (points.length === 0) return null
  const index = points.findIndex(({ reading }) => reading.recordId === activeId)
  const active = points[index]

  function near(event: MouseEvent<SVGGElement>, radius: number) {
    const matrix = event.currentTarget.getScreenCTM()
    if (!matrix) return { group: [], closest: undefined }
    const cursor = new DOMPoint(event.clientX, event.clientY).matrixTransform(matrix.inverse())
    const group = points.filter(({ x, y }) => (
      Math.abs(x - cursor.x) <= radius && Math.abs(y - cursor.y) <= radius
    ))
    const distance = (point: Point) => Math.hypot(point.x - cursor.x, point.y - cursor.y)
    const closest = group.reduce<Point | undefined>((best, point) =>
      !best || distance(point) < distance(best) ? point : best, undefined)
    return { group, closest }
  }

  function choose(group: Point[], origin: SVGGElement) {
    if (!group.length) return
    setActiveId(undefined)
    onSelect(group.map((point) => point.reading), origin)
  }

  return (
    <g
      tabIndex={0}
      role="button"
      aria-label={`Explorar muestras de ${name} con las flechas. Intro abre la lectura.`}
      className="focus-visible:outline-2 focus-visible:outline-ring"
      aria-description={active && `${formatMeasurementTime(active.reading.occurredAt, true)} · ${chartValue(active.reading)}`}
      onPointerDown={(event) => { touch.current = event.pointerType !== 'mouse' }}
      onPointerMove={(event) => {
        if (event.pointerType !== 'touch') setActiveId(near(event, 8).closest?.reading.recordId)
      }}
      onPointerLeave={() => setActiveId(undefined)}
      onBlur={() => setActiveId(undefined)}
      onClick={(event) => choose(near(event, touch.current ? 22 : 8).group, event.currentTarget)}
      onKeyDown={(event) => {
        if (event.key === 'Escape') setActiveId(undefined)
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault()
          choose([active ?? points[0]], event.currentTarget)
        }
        if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
          event.preventDefault()
          const next = index + (event.key === 'ArrowRight' ? 1 : -1)
          setActiveId(points[Math.max(0, Math.min(next, points.length - 1))].reading.recordId)
        }
      }}
    >
      {points.map(({ x, y, reading }) => (
        <rect key={reading.recordId} x={x - 22} y={y - 22} width={44} height={44} fill="transparent" />
      ))}
      {points.map(({ x, y, reading }) => (
        reading.quality === 'VALID' && reading.value !== null ? (
          <circle key={reading.recordId} className="recharts-dot cursor-pointer" cx={x} cy={y}
            r={reading.recordId === activeId ? 5 : 3} fill="var(--color-value)" />
        ) : (
          <path key={reading.recordId} className="cursor-pointer" transform={`translate(${x} ${y})`}
            d="M-4 -4L4 4M-4 4L4 -4" stroke="var(--destructive)" strokeWidth={2} />
        )
      ))}
      {active && (
        <foreignObject
          pointerEvents="none"
          x={active.x > area.x + area.width / 2 ? 0 : area.x + area.width - Math.min(270, area.width)}
          y={area.y}
          width={Math.min(270, area.width)}
          height={area.height + 20}
        >
          <div role="tooltip" className="grid gap-0.5 rounded-md border bg-background px-3 py-2 text-left text-xs shadow-sm">
            <span>{formatMeasurementTime(active.reading.occurredAt, true)}</span>
            <strong className="text-base">{chartValue(active.reading)}</strong>
            <span>Calidad · {qualityLabel(active.reading.quality)}</span>
            <span>Recepción · {formatMeasurementTime(active.reading.receivedAt, true)}</span>
            <span>Antigüedad · {formatAge(active.reading.occurredAt, asOf)}</span>
            <span className="break-all">Fuente · {active.reading.context.sourceId}</span>
            <span className="break-all">Configuración · {active.reading.context.appliedConfigVersion ?? 'Sin referencia'}</span>
          </div>
        </foreignObject>
      )}
    </g>
  )
}

export function MeasurementChart({
  chassis,
  name,
  unit,
  samples,
  from,
  to,
  asOf,
  showTitle = true,
  onInspect,
}: MeasurementChartProps) {
  const [reading, setReading] = useState<Measurement>()
  const [panelOpen, setPanelOpen] = useState(false)
  const opensPanel = useRef(false)
  const sampleTrigger = useRef<HTMLButtonElement>(null)
  const chartOrigin = useRef<SVGGElement | null>(null)
  const [choices, setChoices] = useState<Measurement[]>()
  const data = samples.map((sample) => ({
    ...sample,
    value: sample.reading?.quality === 'VALID' ? sample.reading.value : null,
  }))
  const records = data.flatMap((sample) => sample.reading ? [sample.reading] : [])
  const config = { value: { label: name, color: 'var(--chart-1)' } } satisfies ChartConfig

  function restoreFocus() {
    const origin = chartOrigin.current ?? sampleTrigger.current
    origin?.focus()
    chartOrigin.current = null
  }

  function selectReading(recordId: string) {
    const record = records.find((item) => item.recordId === recordId)
    if (!record) return
    opensPanel.current = true
    onInspect?.(true)
    setReading(record)
    setPanelOpen(true)
  }

  return (
    <figure className="min-w-0" aria-label={`Tendencia de ${name}`}>
      <figcaption className="mb-2">
        {showTitle && <span className="block text-base font-semibold">{name}</span>}
        <span className="text-xs text-muted-foreground">{unit}</span>
      </figcaption>
      {records.length === 0 ? (
        <p className="py-8 text-sm text-muted-foreground">Sin mediciones en este período.</p>
      ) : (
        <ChartContainer
          config={config}
          className="aspect-auto h-56 w-full [&_.recharts-surface:focus-visible]:outline-2 [&_.recharts-surface:focus-visible]:outline-ring"
        >
          <LineChart accessibilityLayer={false} title={name} data={data} margin={{ top: 22, right: 22, bottom: 0, left: 0 }}>
            <CartesianGrid vertical={false} stroke="var(--border)" />
            <XAxis
              dataKey="timestamp"
              type="number"
              domain={from === to ? [from - 1000, to + 1000] : [from, to]}
              ticks={from === to ? [from] : undefined}
              allowDataOverflow
              tickFormatter={formatClockTime}
              tickLine={false}
              axisLine={false}
              minTickGap={18}
              tickMargin={15}
              height={42}
            />
            <YAxis
              width={44}
              tickFormatter={formatAxisValue}
              tickLine={false}
              axisLine={false}
              domain={['auto', 'auto']}
            />
            <Line
              dataKey="value"
              type="linear"
              stroke="var(--color-value)"
              strokeWidth={2}
              // Recharts forces a default dot for a singleton even with dot={false}.
              dot={data.length === 1 ? () => <g /> : false}
              activeDot={false}
              connectNulls={false}
              isAnimationActive={false}
            />
            <ZIndexLayer zIndex={DefaultZIndexes.scatter}>
              <MeasurementPoints records={records} name={name} asOf={asOf} onSelect={(group, origin) => {
                chartOrigin.current = origin
                onInspect?.(true)
                if (group.length > 1) setChoices(group)
                else {
                  setReading(group[0])
                  setPanelOpen(true)
                }
              }} />
            </ZIndexLayer>
          </LineChart>
        </ChartContainer>
      )}
      {records.length > 0 && (
        <Select value="" open={choices !== undefined} onOpenChange={(open) => {
          if (open || !opensPanel.current) onInspect?.(open)
          setChoices(open ? records : undefined)
        }} onValueChange={selectReading}>
          <SelectTrigger
            ref={sampleTrigger}
            aria-label={`Consultar muestras de ${name}`}
            className="mt-2 min-h-11 max-w-full"
          >
            <SelectValue placeholder="Consultar muestras" />
          </SelectTrigger>
          <SelectContent
            aria-label={`Muestras cercanas de ${name}`}
            position="popper"
            align="start"
            onCloseAutoFocus={(event) => {
              event.preventDefault()
              if (!opensPanel.current) restoreFocus()
              opensPanel.current = false
            }}
          >
            <SelectGroup>
              {choices?.map((record, index) => (
                <SelectItem key={record.recordId} value={record.recordId} className="min-h-11 whitespace-normal">
                  {formatMeasurementTime(record.occurredAt, true)} · {chartValue(record)}
                  {(choices[index - 1]?.occurredAt === record.occurredAt || choices[index + 1]?.occurredAt === record.occurredAt)
                    && ` · #${index + 1}`}
                </SelectItem>
              ))}
            </SelectGroup>
          </SelectContent>
        </Select>
      )}
      <Sheet open={panelOpen} onOpenChange={open => {
        onInspect?.(open)
        setPanelOpen(open)
      }}>
        {reading && (
          <ReadingDetails
            chassis={chassis}
            name={name}
            reading={reading}
            asOf={asOf}
            onCloseAutoFocus={(event) => {
              event.preventDefault()
              restoreFocus()
            }}
          />
        )}
      </Sheet>
    </figure>
  )
}
