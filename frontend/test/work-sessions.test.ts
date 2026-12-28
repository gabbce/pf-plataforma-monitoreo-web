import assert from 'node:assert/strict'
import { test } from 'node:test'
import { compareReadings, duration, formatDateInput, parseDateInput, toChartSamples } from '../src/readings.ts'
import { loadSeries, sessionDomain, sessionInterval, sessionSource, type WorkSession } from '../src/work-sessions.ts'
import { WebError } from '../src/web-data.ts'
import detail from '../../docs/contratos/web/ejemplos/work-session-detail.json' with { type: 'json' }
import page from '../../docs/contratos/web/ejemplos/work-session-history.json' with { type: 'json' }

const { asOf } = detail.value
const session = detail.value.session as WorkSession
const id = session.workSessionId
const signal = new AbortController().signal
const source = sessionSource('000123')
const point = page.value.items[0]

test('sub-millisecond occurrences sort by time before record ID', () => {
  const earlier = { ...point, occurredAt: '2026-01-15T12:03:00.123000001Z', recordId: 'z' }
  const later = { ...point, occurredAt: '2026-01-15T12:03:00.123000002Z', recordId: 'a' }
  assert.ok(compareReadings(earlier, later) < 0)
})

test('complete session preserves a single zero at the close and the exact server cutoff on every page', async context => {
  const urls: URL[] = []
  const cutoff = '2026-01-15T12:11:00.123456Z'
  context.mock.method(globalThis, 'fetch', async (path: string, init: RequestInit) => {
    const url = new URL(path, 'http://localhost')
    urls.push(url)
    assert.equal(init.signal, signal)
    assert.equal(init.cache, 'no-store')
    assert.equal(init.credentials, 'same-origin')
    assert.equal(url.pathname, '/api/v1/machines/000123/work-sessions/' + id + '/measurements/history')
    assert.equal(url.searchParams.get('asOf'), cutoff)
    assert.equal(url.searchParams.has('from') || url.searchParams.has('to'), false)
    return Response.json({ ...page.value, asOf: cutoff })
  })
  const records = await source.series(id, cutoff, point.definitionId, undefined, signal)
  assert.equal(records[0].value, 0)
  assert.equal(records[0].occurredAt, session.endedAt)
  assert.equal(urls.length, 1)
  const unknownStart = { ...session, startedAt: null, durationSeconds: null }
  const domain = sessionDomain(unknownStart, cutoff, [records, []])
  assert.ok(domain.from < domain.to)
  assert.equal(duration(unknownStart.durationSeconds), 'Sin determinar')
  assert.equal(duration(0), '0 s')
})

test('only explicit ranges send both UTC boundaries and paginated series use a stable order', async context => {
  const range = { from: Date.parse(session.startedAt!), to: Date.parse(session.endedAt!) }
  const first = { ...point, occurredAt: session.startedAt }
  const second = { ...point, recordId: 'second', occurredAt: session.startedAt }
  const requested: string[] = []
  context.mock.method(globalThis, 'fetch', async (path: string) => {
    const query = new URL(path, 'http://localhost').searchParams
    requested.push(query.get('page')!)
    assert.equal(query.get('asOf'), asOf)
    assert.equal(query.get('definitionId'), 'engine.rpm')
    assert.equal(query.get('from'), new Date(range.from).toISOString())
    assert.equal(query.get('to'), new Date(range.to).toISOString())
    return Response.json({ asOf, size: 1, page: requested.length, total: 2, items: [requested.length === 1 ? first : second] })
  })
  assert.deepEqual(await source.series(id, asOf, 'engine.rpm', range, signal), [first, second])
  assert.deepEqual(requested, ['1', '2'])
})

test('Argentina inputs cross midnight with second precision, validating only known limits', () => {
  const cycle = { ...session, startedAt: '2026-01-16T02:55:00Z', endedAt: '2026-01-16T03:04:00Z' }
  const from = '2026-01-15T23:58:12.123'
  const to = '2026-01-16T00:03'
  const interval = sessionInterval(from, to, cycle, '2026-01-16T03:11:00Z')
  assert.deepEqual(interval, { from: Date.parse('2026-01-16T02:58:12.123Z'), to: Date.parse('2026-01-16T03:03:00Z') })
  assert.equal(formatDateInput(parseDateInput(from)!, true), from)
  assert.equal(parseDateInput('2026-02-31T12:00'), null)
  for (const [a, b] of [[to, from], [to, to], ['', to], ['2026-01-15T23:54', to], [from, '2026-01-16T00:05']]) {
    assert.equal(typeof sessionInterval(a, b, cycle, asOf), 'string')
  }
  assert.equal(typeof sessionInterval('2026-01-15T23:54', to, { ...cycle, startedAt: null }, asOf), 'object')
  assert.equal(typeof sessionInterval(from, to, { ...cycle, endedAt: null }, '2026-01-16T03:01:00Z'), 'string')
})

test('an authorization error supersedes a transient failure of the other variable', async () => {
  const mock = { ...source, async series(_id: string, _cut: string, definition: string) {
    if (definition === 'rpm') throw new WebError(500)
    await Promise.resolve()
    throw new WebError(403)
  } }
  await assert.rejects(loadSeries(mock, session, asOf, ['rpm', 'temperature'], undefined, signal), { status: 403 })
})

test('only known gaps create additional samples and invalid measurements keep their identity', () => {
  const invalid = { ...point, occurredAt: asOf, value: null, quality: 'INVALID' }
  assert.equal(toChartSamples([point, invalid], []).length, 2)
  const result = toChartSamples([point, invalid], [Date.parse(point.occurredAt) + 60000])
  assert.deepEqual(result.map(sample => sample.reading), [point, null, invalid])
})

test('session detail rejects mismatched identity, opaque 404 and inconsistent cutoff', async context => {
  const responses = [
    Response.json({ asOf, session: { ...session, workSessionId: 'other' } }),
    new Response(null, { status: 404 }),
    Response.json({ ...page.value, asOf: '2026-01-15T13:00:00Z' }),
  ]
  context.mock.method(globalThis, 'fetch', async () => responses.shift())
  await assert.rejects(source.detail(id, asOf, signal), { status: 500 })
  await assert.rejects(source.detail(id, asOf, signal), { status: 404 })
  await assert.rejects(source.series(id, asOf, 'engine.rpm', undefined, signal), { status: 500 })
})
