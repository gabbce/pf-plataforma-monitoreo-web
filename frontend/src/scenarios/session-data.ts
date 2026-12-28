import current from '../../../docs/contratos/web/ejemplos/work-session-latest.json'
import previous from '../../../docs/contratos/web/ejemplos/work-session-detail.json'
import unconfirmed from '../../../docs/contratos/web/ejemplos/work-session-unconfirmed.json'
import none from '../../../docs/contratos/web/ejemplos/work-session-none.json'
import history from '../../../docs/contratos/web/ejemplos/work-session-history.json'
import readings from '../../../docs/contratos/web/ejemplos/work-session-readings.json'
import latest from '../../../docs/contratos/web/ejemplos/latest-normal.json'

import { WebError } from '@/web-data'
import type { SessionSnapshot, SessionSource, WorkSession } from '@/work-sessions'

const overnight: WorkSession = {
  workSessionId: '00000000-0000-4000-8000-000000000100',
  status: 'FINISHED',
  startedAt: '2026-01-15T02:50:00Z',
  endedAt: '2026-01-15T03:10:00Z',
  durationSeconds: 1200,
}

// Fictional readings cross midnight in Argentina and exceed one table page.
const overnightReadings = latest.value.items.flatMap(({ measurement }, variable) =>
  Array.from({ length: 21 }, (_, index) => {
    const time = Date.parse(overnight.startedAt!) + index * 60_000
    const invalid = variable === 0 && index === 7
    return {
      ...measurement,
      recordId: '00000000-0000-4000-8000-' + String(300 + variable * 21 + index).padStart(12, '0'),
      value: invalid ? null : variable === 0 ? (index === 20 ? 0 : 1200 + index * 20) : 55 + index,
      quality: invalid ? 'INVALID' : 'VALID',
      occurredAt: new Date(time).toISOString(),
      receivedAt: new Date(time + 4000).toISOString(),
    }
  }))

export function sessionScenario(name: string | null): SessionSource | undefined {
  if (!['sessions', 'session-history', 'unconfirmed', 'no-sessions', 'finished'].includes(name ?? '')) return
  const snapshot = (name === 'no-sessions' ? none : name === 'unconfirmed' ? unconfirmed :
    name === 'finished' ? previous : current).value as SessionSnapshot
  const { asOf, session } = snapshot
  const prior = previous.value.session as WorkSession
  const items = !session ? [] : session.workSessionId === prior.workSessionId ? [prior] : [session, prior]
  if (name === 'session-history') items.push(overnight)

  return {
    async latest() { return snapshot },
    async list(_cut, page, _signal, range) {
      const size = name === 'session-history' ? 2 : 20
      const filtered = items.filter(item => {
        if (!range) return true
        const start = item.startedAt ?? item.endedAt
        return start && Date.parse(start) < range.to && Date.parse(item.endedAt ?? asOf) >= range.from
      })
      return { asOf, page, size, total: filtered.length, items: filtered.slice((page - 1) * size, page * size) }
    },
    async detail(id) {
      const match = items.find(item => item.workSessionId === id)
      if (!match) throw new WebError(404)
      return match
    },
    async summary(id) {
      if (id === overnight.workSessionId) {
        return { asOf, items: overnightReadings.filter(item => Date.parse(item.occurredAt) === Date.parse(overnight.endedAt!))
          .map(measurement => ({ measurement, freshness: 'UNKNOWN' })) }
      }
      return { asOf, items: id === prior.workSessionId ? readings.value.items : [] }
    },
    async series(id, _asOf, definition, range) {
      const records = id === overnight.workSessionId ? overnightReadings : id === prior.workSessionId ? history.value.items : []
      return records.filter(item => {
        const at = Date.parse(item.occurredAt)
        return item.definitionId === definition &&
          (!range || (at >= range.from && at < range.to))
      })
    },
  }
}
