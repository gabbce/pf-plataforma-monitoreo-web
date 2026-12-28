import current from '../../../docs/contratos/web/ejemplos/work-session-latest.json'
import previous from '../../../docs/contratos/web/ejemplos/work-session-detail.json'
import unconfirmed from '../../../docs/contratos/web/ejemplos/work-session-unconfirmed.json'
import none from '../../../docs/contratos/web/ejemplos/work-session-none.json'
import history from '../../../docs/contratos/web/ejemplos/work-session-history.json'
import readings from '../../../docs/contratos/web/ejemplos/work-session-readings.json'

import { WebError } from '@/web-data'
import type { SessionSnapshot, SessionSource, WorkSession } from '@/work-sessions'

export function sessionScenario(name: string | null): SessionSource | undefined {
  if (!['sessions', 'unconfirmed', 'no-sessions', 'finished'].includes(name ?? '')) return
  const snapshot = (name === 'no-sessions' ? none : name === 'unconfirmed' ? unconfirmed :
    name === 'finished' ? previous : current).value as SessionSnapshot
  const { asOf, session } = snapshot
  const prior = previous.value.session as WorkSession
  const items = !session ? [] : session.workSessionId === prior.workSessionId ? [prior] : [session, prior]

  return {
    async latest() { return snapshot },
    async list() { return { asOf, page: 1, size: 20, total: items.length, items } },
    async detail(id) {
      const match = items.find(item => item.workSessionId === id)
      if (!match) throw new WebError(404)
      return match
    },
    async summary(id) { return { asOf, items: id === prior.workSessionId ? readings.value.items : [] } },
    async series(id, _asOf, definition, range) {
      return history.value.items.filter(item => {
        const at = Date.parse(item.occurredAt)
        return id === prior.workSessionId && item.definitionId === definition &&
          (!range || (at >= range.from && at < range.to))
      })
    },
  }
}
