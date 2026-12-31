import { useMemo, type RefObject } from 'react'
import { usePlotArea, useXAxisScale, useYAxisScale } from 'recharts'

import { useChartGestures } from '@/components/use-chart-gestures'
import { formatMeasurementTime, formatReadingValue, qualityLabel, type Measurement } from '@/readings'
import type { Interval } from '@/web-data'

type Props = {
  bounds: Interval
  visible: Interval
  records: Measurement[]
  active?: Measurement
  name: string
  origin: RefObject<SVGGElement | null>
  preview: (reading?: Measurement) => void
  open: (reading: Measurement) => void
  step: (direction: number) => void
  zoom: (range: Interval) => void
}

export function MeasurementPoints({ bounds, visible, records, active, name, origin, preview, open, step, zoom }: Props) {
  const area = usePlotArea()
  const scaleX = useXAxisScale()
  const scaleY = useYAxisScale()
  const points = useMemo(() => {
    if (!area || !scaleX) return []
    return records.flatMap(reading => {
      const x = scaleX(Date.parse(reading.occurredAt))
      const valid = reading.quality === 'VALID' && reading.value !== null
      const y = valid ? scaleY?.(reading.value!) : area.y + area.height + 10
      return x === undefined || y === undefined ? [] : [{ x, y, reading, valid }]
    })
  }, [area, records, scaleX, scaleY])

  function nearest({ x, y }: { x: number; y: number }) {
    // Only break temporal ties by height. Identical points retain the selected record.
    return points.reduce((best, point) => {
      const dx = Math.abs(point.x - x) - Math.abs(best.x - x)
      const dy = Math.abs(point.y - y) - Math.abs(best.y - y)
      if (dx !== 0) return dx < 0 ? point : best
      if (dy !== 0) return dy < 0 ? point : best
      return point.reading.recordId === active?.recordId ? point : best
    }).reading
  }

  const { drag, handlers } = useChartGestures({
    bounds, visible, left: area?.x ?? 0, width: area?.width ?? 1, zoom,
    preview: position => preview(position && points.length ? nearest(position) : undefined),
    open: position => { if (points.length) open(active ?? nearest(position)) },
  })
  const dots = useMemo(() => points.map(({ x, y, reading, valid }) => valid
    ? <circle key={reading.recordId} data-record-id={reading.recordId} className="recharts-dot"
        cx={x} cy={y} r={3} fill="var(--color-value)" />
    : <path key={reading.recordId} data-record-id={reading.recordId} transform={`translate(${x} ${y})`}
        d="M-4 -4L4 4M-4 4L4 -4" stroke="var(--chart-invalid)" strokeWidth={2} />
  ), [points])
  if (!area) return null
  const focus = points.find(point => point.reading.recordId === active?.recordId)

  return (
    <g {...handlers} ref={origin} tabIndex={0} role="button"
      aria-label={`Explorar muestras de ${name} con las flechas. Intro abre la lectura.`}
      aria-description={active && `${formatMeasurementTime(active.occurredAt, true)} · ${formatReadingValue(active)} ${active.unit} · ${qualityLabel(active.quality)}`}
      className="cursor-crosshair focus-visible:outline-2 focus-visible:outline-ring"
      onKeyDown={event => {
        if (event.key === 'Escape') preview()
        if (event.key === 'ArrowRight' || event.key === 'ArrowLeft') {
          event.preventDefault()
          step(event.key === 'ArrowRight' ? 1 : -1)
        }
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault()
          if (records.length) open(active ?? records[0])
        }
      }}
    >
      <rect data-plot="" x={area.x - 4} y={area.y - 6} width={area.width + 8} height={area.height + 48} fill="transparent" />
      {dots}
      {focus && <g pointerEvents="none">
        <line data-guide="" x1={focus.x} x2={focus.x} y1={area.y} y2={area.y + area.height + 14}
          stroke="var(--muted-foreground)" strokeDasharray="4 3" />
        <circle cx={focus.x} cy={focus.y} r={6} fill={focus.valid ? 'var(--color-value)' : 'none'}
          stroke={focus.valid ? 'var(--background)' : 'var(--chart-invalid)'} strokeWidth={2} />
      </g>}
      {drag && <rect {...drag} y={area.y} height={area.height} fill="var(--color-value)" opacity={0.16} pointerEvents="none" />}
    </g>
  )
}
