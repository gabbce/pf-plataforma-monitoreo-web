import assert from 'node:assert/strict'
import { test } from 'node:test'

import { accessTiming, FIVE_MINUTES } from '../src/web-access.ts'

const session = {
  identity: 'login', accountIdentity: 'account', serverTime: '2026-01-15T12:00:00Z',
  expiresAt: '2026-01-15T16:00:00Z', absoluteExpiresAt: '2026-01-16T00:00:00Z', rememberUntil: null,
}

test('deadlines use the server clock and never exceed the fixed limits', () => {
  const now = 1234
  const access = accessTiming(session, now)
  assert.equal(access.activityDue, now + FIVE_MINUTES)
  assert.equal(access.expires, now + 4 * 3600000)
  assert.equal(access.automatic, false)
  const remembered = { ...session, rememberUntil: '2026-01-16T00:00:00Z' }
  assert.equal(accessTiming(remembered, now).automatic, true)
  const end = accessTiming({ ...remembered, rememberUntil: '2026-01-15T12:02:00Z' }, now)
  assert.equal(end.expires, now + 120000)
  assert.equal(end.automatic, false)
  assert.throws(() => accessTiming({ ...session, absoluteExpiresAt: session.serverTime }, now))
  assert.throws(() => accessTiming({ ...session, rememberUntil: 'invalid' }, now))
})

test('a short remaining idle period requires activity on entry, a fixed limit does not', () => {
  const expiresAt = '2026-01-15T12:03:00Z'
  assert.equal(accessTiming({ ...session, expiresAt }, 0).activityDue, 0)
  assert.equal(accessTiming({ ...session, expiresAt }, 0, true).activityDue, FIVE_MINUTES)
  assert.equal(accessTiming({ ...session, expiresAt, absoluteExpiresAt: expiresAt }, 0).activityDue, FIVE_MINUTES)
})
