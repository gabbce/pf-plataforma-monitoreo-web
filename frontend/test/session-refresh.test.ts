import assert from 'node:assert/strict'
import { test } from 'node:test'

import { formatAge } from '../src/readings.ts'
import { readSessionView, refreshDelay } from '../src/session-refresh.ts'
import { WebError } from '../src/web-data.ts'
import type { SessionSource, WorkSession } from '../src/work-sessions.ts'

import machine from '../../docs/contratos/web/ejemplos/machine-detail.json' with { type: 'json' }
import current from '../../docs/contratos/web/ejemplos/work-session-latest.json' with { type: 'json' }
import previous from '../../docs/contratos/web/ejemplos/work-session-detail.json' with { type: 'json' }
import history from '../../docs/contratos/web/ejemplos/work-session-history.json' with { type: 'json' }

const catalog = Promise.resolve(machine.value)
const signal = new AbortController().signal
const session = current.value.session as WorkSession
const prior = previous.value.session as WorkSession
const reading = history.value.items[0]
const { asOf } = current.value

function source(): SessionSource {
  return {
    async latest() { return { asOf, session } },
    async list(cut, page) { return { asOf: cut!, items: [session, prior], total: 2, size: 20, page } },
    async detail() { return prior },
    async summary(_id, cut) { return { asOf: cut, items: [] } },
    async series() { return [] },
  }
}

test('refresh cadence uses positive timer values and defaults to three seconds', () => {
  assert.equal(refreshDelay('4250'), 4250)
  for (const invalid of [undefined, '', '0', '-1', '3s', '1.5', 'Infinity', '2147483648']) {
    assert.equal(refreshDelay(invalid), 3000)
  }
})

test('no session, first cycle and authoritative state transitions without new measurements', async () => {
  const api = source()
  api.latest = async () => ({ asOf, session: null })
  const empty = await readSessionView(api, catalog, {}, signal)
  assert.equal(empty.session, null)
  assert.equal(empty.series, undefined)
  const start = Date.parse(asOf)
  for (const [elapsed, status] of [
    [0, 'IN_PROGRESS'], [3_599_999, 'IN_PROGRESS'], [3_600_000, 'END_UNCONFIRMED'],
    [3_601_000, 'IN_PROGRESS'], [3_602_000, 'FINISHED'],
  ] as const) {
    const cut = new Date(start + elapsed).toISOString()
    const next = { ...session, status, endedAt: status === 'FINISHED' ? cut : null }
    api.latest = async () => ({ asOf: cut, session: next })
    api.list = async () => ({ asOf: cut, items: [next], total: 1, size: 20, page: 1 })
    const view = await readSessionView(api, catalog, {}, signal)
    assert.equal(view.session?.status, status)
    assert.deepEqual(view.series, [[], []])
    assert.equal(view.readings?.asOf, cut)
  }
})

test('a pinned interval uses the selected cycle, while age advances independently of contact and freshness', async () => {
  const api = source()
  const range = { from: Date.parse(prior.startedAt!), to: Date.parse(prior.endedAt!) }
  const selection = { id: prior.workSessionId, range }
  let cut = asOf
  api.latest = async () => ({ asOf: cut, session })
  api.summary = async (id, instant) => {
    assert.equal(id, prior.workSessionId)
    assert.equal(instant, cut)
    return { asOf: cut, items: [{ measurement: reading, freshness: 'UNKNOWN' }] }
  }
  api.series = async (id, instant, _definition, interval) => {
    assert.equal(id, prior.workSessionId)
    assert.equal(instant, cut)
    assert.deepEqual(interval, range)
    return []
  }
  for (const seconds of [0, 3]) {
    cut = new Date(Date.parse(asOf) + seconds * 1000).toISOString()
    const contact = Promise.resolve({ ...machine.value, lastAuthenticatedContactAt: cut })
    const view = await readSessionView(api, contact, selection, signal)
    assert.equal(view.session, prior)
    assert.equal(view.latest, session)
    assert.equal(view.readings?.items[0].freshness, 'UNKNOWN')
    assert.equal(formatAge(reading.occurredAt, Date.parse(view.asOf)), seconds ? '8 min 3 s' : '8 min')
  }
})

test('stale cuts and cancelled rounds cannot publish or request subsequent pages', async () => {
  const api = source()
  api.latest = async () => ({ asOf: '2026-01-15T12:11:00.000000001Z', session })
  let lists = 0
  api.list = async () => { lists++; throw new Error('Unexpected list') }
  await assert.rejects(readSessionView(api, catalog, {}, signal, '2026-01-15T12:11:00.000000002Z'), WebError)
  const controller = new AbortController()
  const pending = readSessionView(api, catalog, {}, controller.signal)
  controller.abort()
  await assert.rejects(pending, { name: 'AbortError' })
  assert.equal(lists, 0)
})

test('a catalog denial stops publication immediately even while the latest session is pending', async () => {
  const api = source()
  api.latest = () => new Promise(() => {})
  await assert.rejects(readSessionView(api, Promise.reject(new WebError(403)), {}, signal), { status: 403 })
})
