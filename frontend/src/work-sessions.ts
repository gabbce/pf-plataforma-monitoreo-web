import { request } from './management-data.ts'
import { collectHistory, WebError, type HistoryPage, type HistoryResult, type Interval, type LatestReadings } from './web-data.ts'
import { compareReadings, parseDateInput, type Measurement } from './readings.ts'

export type WorkSession = {
  workSessionId: string
  status: 'IN_PROGRESS' | 'END_UNCONFIRMED' | 'FINISHED'
  startedAt: string | null
  endedAt: string | null
  durationSeconds: number | null
}

export type SessionPage = Omit<HistoryPage, 'items'> & { items: WorkSession[] }
export type SessionSnapshot = { asOf: string; session: WorkSession | null }
export type SessionSource = {
  latest(signal: AbortSignal): Promise<SessionSnapshot>
  list(asOf: string | undefined, page: number, signal: AbortSignal, range?: Interval): Promise<SessionPage>
  detail(id: string, asOf: string, signal: AbortSignal): Promise<WorkSession>
  summary(id: string, asOf: string, signal: AbortSignal): Promise<LatestReadings>
  series(id: string, asOf: string, definition: string, range: Interval | undefined, signal: AbortSignal): Promise<Measurement[]>
  knownGaps?(id: string, definition: string): number[]
}

export function sessionSource(chassis: string): SessionSource {
  const base = '/machines/' + encodeURIComponent(chassis) + '/work-sessions'
  const sessionPath = (id: string) => '/' + encodeURIComponent(id)

  async function get<T extends { asOf: string }>(path: string, signal: AbortSignal, params: Record<string, string> = {}) {
    const query = new URLSearchParams(params).toString()
    const response = await request(base + path + (query ? '?' + query : ''),
      AbortSignal.any([signal, AbortSignal.timeout(30_000)]))
    const result: T = await response.json()
    if (!Number.isFinite(Date.parse(result.asOf)) || (params.asOf && result.asOf !== params.asOf)) {
      throw new WebError(500)
    }
    return result
  }

  return {
    latest: signal => get<SessionSnapshot>('/latest', signal),
    async list(asOf, page, signal, range) {
      const params: Record<string, string> = { page: String(page), ...rangeParams(range) }
      if (asOf) params.asOf = asOf
      const result = await get<SessionPage>('', signal, params)
      if (result.page !== page || !Number.isSafeInteger(result.size) || result.size < 1 ||
        !Number.isSafeInteger(result.total) || result.total < 0 ||
        result.items.length !== Math.max(0, Math.min(result.size, result.total - (page - 1) * result.size)) ||
        new Set(result.items.map(item => item.workSessionId)).size !== result.items.length) throw new WebError(500)
      return result
    },
    async detail(id, asOf, signal) {
      const { session } = await get<SessionSnapshot>(sessionPath(id), signal, { asOf })
      if (session?.workSessionId !== id) throw new WebError(500)
      return session
    },
    summary: (id, asOf, signal) => get<LatestReadings>(sessionPath(id) + '/measurements/latest', signal, { asOf }),
    async series(id, asOf, definitionId, range, signal) {
      const params = { definitionId, asOf, size: '100', ...rangeParams(range) }
      const { items } = await collectHistory(page => {
        signal.throwIfAborted()
        return get<HistoryPage>(sessionPath(id) + '/measurements/history', signal, { ...params, page: String(page) })
      }, asOf)
      const ids = new Set<string>()
      for (const [index, item] of items.entries()) {
        if (item.definitionId !== definitionId || ids.has(item.recordId) ||
          (index > 0 && compareReadings(items[index - 1], item) > 0)) throw new WebError(500)
        ids.add(item.recordId)
      }
      return items
    },
  }
}

// Complete sessions include samples at endedAt. Only explicit ranges are half-open.
function rangeParams(range?: Interval): Record<string, string> {
  return range ? { from: new Date(range.from).toISOString(), to: new Date(range.to).toISOString() } : {}
}

export function sessionDates(start: string, end: string): Interval | string | undefined {
  if (!start && !end) return undefined
  const from = parseDateInput(start + 'T00:00')
  const last = parseDateInput(end + 'T00:00')
  if (from === null || last === null) return 'Completá ambas fechas o dejá las dos vacías.'
  if (last < from) return 'La fecha final no puede ser anterior a la inicial.'
  // Advance the calendar day before interpreting midnight in Argentina.
  const next = new Date(end + 'T00:00Z')
  next.setUTCDate(next.getUTCDate() + 1)
  const to = parseDateInput(next.toISOString().split('T')[0] + 'T00:00')
  return to === null ? 'La fecha final no es válida.' : { from, to }
}

export function tableResults(items: Measurement[], asOf: string): HistoryResult {
  const size = 20
  const pages: HistoryPage[] = []
  for (let i = 0; i < items.length; i += size) {
    pages.push({ asOf, page: pages.length + 1, size, total: items.length, items: items.slice(i, i + size) })
  }
  return { asOf, total: items.length, items, pages }
}

export function sessionInterval(start: string, end: string, session: WorkSession, asOf: string): Interval | string {
  const from = parseDateInput(start)
  const to = parseDateInput(end)
  if (from === null || to === null) return 'Completá las dos fechas y horas.'
  if (from >= to) return 'El fin debe ser posterior al inicio.'
  if (session.startedAt && from < Date.parse(session.startedAt)) return 'El intervalo empieza antes de la sesión.'
  if (to > Date.parse(session.endedAt ?? asOf)) return 'El intervalo supera el límite de la sesión.'
  return { from, to }
}

export function sessionDomain(session: WorkSession, asOf: string, series: Measurement[][]): Interval {
  const times = series.filter(items => items.length).flatMap(items =>
    [Date.parse(items[0].occurredAt), Date.parse(items[items.length - 1].occurredAt)])
  // Missing limits stay unknown in the session. The domain only positions visible samples.
  const start = session.startedAt ? Date.parse(session.startedAt) : undefined
  const end = Date.parse(session.endedAt ?? asOf)
  const from = Math.min(start ?? end, ...times)
  const to = Math.max(end, ...times)
  return from === to ? { from: from - 1000, to: to + 1000 } : { from, to }
}

export async function loadSeries(
  source: SessionSource, session: WorkSession, asOf: string, definitions: string[],
  range: Interval | undefined, signal: AbortSignal,
) {
  return authorizedResults(definitions.map(definition =>
    source.series(session.workSessionId, asOf, definition, range, signal)))
}

// Fail immediately on denial, but don't let a transient error mask a sibling denial.
export async function authorizedResults<const T extends readonly Promise<unknown>[]>(requests: T) {
  const results = await Promise.all(requests.map(request => request.catch((error: unknown) => {
    if (error instanceof WebError && (error.status === 401 || error.status === 403)) throw error
    return error instanceof WebError ? error : new WebError(500)
  })))
  for (const result of results) {
    if (result instanceof WebError) throw result
  }
  return results as { [K in keyof T]: Awaited<T[K]> }
}
