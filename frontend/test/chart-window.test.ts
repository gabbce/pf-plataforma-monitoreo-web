import assert from 'node:assert/strict'
import test from 'node:test'

import { fitWindow, scaleWindow, timeTicks } from '../src/chart-window.ts'

test('zoom preserves the instant under the fingers, including motion of their midpoint', () => {
  const full = { from: 1000, to: 2000 }
  const zoom = scaleWindow(full, full, 0.5, 0.25, 0.4)
  assert.deepEqual(zoom, { from: 1050, to: 1550 })
  assert.deepEqual(scaleWindow(full, zoom, 2, 0.4, 0.25), full)
  assert.deepEqual(scaleWindow(full, zoom, 10), full)
  assert.deepEqual(scaleWindow(full, zoom, 0.00001), { from: 1300, to: 1301 })
})

test('a growing session keeps the visible window and a corrected boundary constrains it', () => {
  const selection = { from: 15, to: 25 }
  assert.deepEqual(fitWindow({ from: 10, to: 30 }, selection), selection)
  assert.deepEqual(fitWindow({ from: 10, to: 20 }, selection), { from: 10, to: 20 })
  assert.deepEqual(fitWindow({ from: 13, to: 19 }, selection), { from: 13, to: 19 })
})

test('time labels remain distinct from millisecond zoom to sessions crossing midnight', () => {
  const from = Date.parse('2026-12-29T02:59:59.999Z')
  for (const span of [1, 250, 3000, 65_000, 180_000, 3_600_000, 86_400_000, 7 * 86_400_000]) {
    const { ticks, format } = timeTicks({ from, to: from + span })
    assert.ok(ticks.length >= 2 && ticks.length <= 7)
    assert.ok(ticks.every(tick => from <= tick && tick <= from + span))
    assert.equal(new Set(ticks.map(format)).size, ticks.length)
  }
})
