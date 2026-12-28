import { compareInstants } from './readings.ts'
import { WebError, type Interval, type Machine } from './web-data.ts'
import { authorizedResults, loadSeries, type SessionSource } from './work-sessions.ts'

export type SessionSelection = {
  id?: string
  range?: Interval
  latestWhenSelected?: string
}

export function refreshDelay(value?: string) {
  const delay = Number(value)
  return Number.isSafeInteger(delay) && delay > 0 && delay <= 2_147_483_647 ? delay : 3000
}

// A single publication boundary for the selector, summary and all trend pages.
export async function readSessionView(
  api: SessionSource, catalog: Promise<Machine>, selection: SessionSelection, signal: AbortSignal,
  previousCut?: string,
) {
  const [machine, { asOf, session: latest }] = await authorizedResults([catalog, api.latest(signal)])
  signal.throwIfAborted()
  if (previousCut && compareInstants(asOf, previousCut) < 0) throw new WebError(500)
  if (!latest) {
    if (selection.id) throw new WebError(500)
    return { machine, asOf, latest, session: null }
  }
  const id = selection.id ?? latest.workSessionId
  const [page, session] = await authorizedResults([
    api.list(asOf, 1, signal),
    id === latest.workSessionId ? Promise.resolve(latest) : api.detail(id, asOf, signal),
  ])
  signal.throwIfAborted()
  const definitions = machine.definitions.map(item => item.definitionId)
  const [readings, series] = await authorizedResults([
    api.summary(id, asOf, signal),
    loadSeries(api, session, asOf, definitions, selection.range, signal),
  ])
  signal.throwIfAborted()
  return { machine, asOf, latest, session, recent: page.items, readings, series }
}

export type SessionView = Awaited<ReturnType<typeof readSessionView>>
