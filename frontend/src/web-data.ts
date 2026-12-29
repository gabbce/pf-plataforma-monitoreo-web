import type { Measurement } from '@/readings'

export class WebError extends Error {
  readonly status: 401 | 403 | 404 | 500

  constructor(status: 401 | 403 | 404 | 500) {
    super(String(status))
    this.status = status
  }
}

export type MachineSummary = {
  chassis: string
  lastAuthenticatedContactAt: string | null
}

export type MeasurementDefinition = {
  definitionId: string
  name: string
  unit: string
}

export type Machine = MachineSummary & { definitions: MeasurementDefinition[] }
export type LatestReadings = {
  asOf: string
  items: { measurement: Measurement; freshness: string }[]
}

export type Interval = { from: number; to: number }
export type HistoryQuery = Interval & { definitionId: string }
export type HistoryPage = {
  asOf: string
  page: number
  size: number
  total: number
  items: Measurement[]
}
export type HistoryResult = {
  pages: HistoryPage[]
  items: Measurement[]
  asOf: string
  total: number
}

export interface CatalogDataSource {
  signIn: (identifier: string, password: string, signal: AbortSignal, rememberMe?: boolean) => Promise<void>
  machines: (signal: AbortSignal) => Promise<MachineSummary[]>
  machine: (chassis: string, signal: AbortSignal) => Promise<Machine>
}

export interface WebDataSource extends CatalogDataSource {
  latest: (chassis: string, signal: AbortSignal) => Promise<LatestReadings>
  history: (
    chassis: string,
    query: HistoryQuery,
    page: number,
    asOf: string | undefined,
    signal: AbortSignal,
  ) => Promise<HistoryPage>
  knownGaps: (definitionId: string) => number[]
}

export async function loadHistory(
  readPage: WebDataSource['history'],
  chassis: string,
  query: HistoryQuery,
  signal: AbortSignal,
  asOf?: string,
): Promise<HistoryResult> {
  return collectHistory((page, cutoff) => readPage(chassis, query, page, cutoff, signal), asOf)
}

export async function collectHistory(
  readPage: (page: number, cutoff?: string) => Promise<HistoryPage>,
  asOf?: string,
): Promise<HistoryResult> {
  const first = await readPage(1, asOf)
  if (!Number.isSafeInteger(first.total) || first.total < 0 || !Number.isInteger(first.size) ||
    first.size < 1 || first.page !== 1 || first.items.length !== Math.min(first.size, first.total) ||
    (asOf && first.asOf !== asOf)) {
    throw new WebError(500)
  }
  const pageCount = Math.max(1, Math.ceil(first.total / first.size))
  const pages = [first]
  for (let page = 2; page <= pageCount; page++) {
    const next = await readPage(page, first.asOf)
    if (next.asOf !== first.asOf || next.page !== page || next.size !== first.size || next.total !== first.total ||
      next.items.length !== Math.min(first.size, first.total - (page - 1) * first.size)) {
      throw new WebError(500)
    }
    pages.push(next)
  }

  const items = pages.flatMap((page) => page.items)
  if (items.length !== first.total) {
    throw new WebError(500)
  }
  return { pages, items, asOf: first.asOf, total: first.total }
}

export function recentInterval(asOf: string, minutes: number): Interval {
  const to = Date.parse(asOf)
  return { from: to - minutes * 60_000, to }
}
