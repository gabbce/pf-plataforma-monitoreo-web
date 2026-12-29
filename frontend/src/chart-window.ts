import { formatClockTime } from './readings.ts'
import type { Interval } from './web-data.ts'

export function fitWindow(bounds: Interval, requested: Interval): Interval {
  const span = Math.min(bounds.to - bounds.from, Math.max(1, Math.round(requested.to - requested.from)))
  const from = Math.max(bounds.from, Math.min(bounds.to - span, Math.round(requested.from)))
  return { from, to: from + span }
}

// Keep the instant under the gesture's midpoint anchored while the fingers move.
export function scaleWindow(bounds: Interval, current: Interval, factor: number, anchor = 0.5, target = anchor) {
  const span = current.to - current.from
  const width = Math.max(1, span * factor)
  const from = current.from + span * anchor - width * target
  return fitWindow(bounds, { from, to: from + width })
}

export function timeTicks({ from, to }: Interval) {
  const span = to - from
  const step = [1, 2, 5, 10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10_000, 15_000, 30_000,
    60_000, 120_000, 300_000, 600_000, 900_000, 1_800_000, 3_600_000, 7_200_000, 14_400_000,
    21_600_000, 43_200_000, 86_400_000].find(size => size * 6 >= span) ?? Math.ceil(span / 6)
  const ticks = []
  for (let time = Math.ceil(from / step) * step; time <= to; time += step) ticks.push(time)
  if (span < 86_400_000 && step >= 60_000) return { ticks, format: formatClockTime }
  const clock = new Intl.DateTimeFormat('es-AR', {
    timeZone: 'America/Argentina/Buenos_Aires', hourCycle: 'h23', hour: '2-digit', minute: '2-digit',
    ...(span >= 86_400_000 && { day: '2-digit', month: '2-digit', year: '2-digit' }),
    ...(step < 60_000 && { second: '2-digit' }),
    ...(step < 1000 && { fractionalSecondDigits: 3 }),
  })
  return { ticks, format: clock.format }
}
