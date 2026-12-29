import { ReadingPanel } from '@/components/reading-panel'
import { formatAge, formatMeasurementTime, formatReadingValue, freshnessLabel, qualityLabel } from '@/readings'
import type { LatestReadings, MeasurementDefinition } from '@/web-data'
import type { WorkSession } from '@/work-sessions'

export function ReadingSummary({
  definition,
  reading,
  chassis,
  asOf,
  heading: Heading = 'h2',
  showAllStatuses = false,
  status = 'IN_PROGRESS',
  onInspect,
}: {
  definition: MeasurementDefinition
  reading: LatestReadings['items'][number] | undefined
  chassis: string
  asOf: number
  heading?: 'h2' | 'h3'
  showAllStatuses?: boolean
  status?: WorkSession['status']
  onInspect?: (open: boolean) => void
}) {
  const { name, unit } = definition

  if (!reading) {
    return (
      <div className="grid gap-2">
        <div className="flex flex-wrap items-baseline gap-x-2">
          <Heading className="text-xl font-semibold">{name}</Heading>
          <span className="text-sm text-muted-foreground">{unit}</span>
        </div>
        <p className="text-sm text-muted-foreground">Sin mediciones disponibles.</p>
      </div>
    )
  }

  const { measurement, freshness } = reading
  const qualityText = showAllStatuses || measurement.quality !== 'VALID'
    ? qualityLabel(measurement.quality)
    : null
  const live = status === 'IN_PROGRESS'
  const age = status !== 'FINISHED' && Date.parse(measurement.occurredAt) <= asOf
    ? formatAge(measurement.occurredAt, asOf) : null
  const freshnessText = showAllStatuses && freshness === 'CURRENT' ? 'Vigente' : freshnessLabel(freshness)
  return (
    <div className="grid gap-2">
      <Heading className="text-xl font-semibold md:text-2xl">{name}</Heading>
      <div className="flex flex-wrap items-baseline gap-2 tabular-nums">
        <span className="text-4xl font-bold tracking-tight md:text-5xl">{formatReadingValue(measurement)}</span>
        <span className="text-xl font-semibold">{unit}</span>
      </div>
      <p className="text-sm text-muted-foreground">
        Medición{age ? ' hace ' + age + ' · ' : ': '}
        <time dateTime={measurement.occurredAt}>{formatMeasurementTime(measurement.occurredAt, true)}</time>
      </p>
      {qualityText && <p className="text-sm font-medium">{qualityText}</p>}
      {live && freshnessText && <p className="text-sm font-medium">{freshnessText}</p>}
      <div><ReadingPanel chassis={chassis} name={name} reading={measurement} asOf={live ? asOf : undefined} onInspect={onInspect} /></div>
    </div>
  )
}
