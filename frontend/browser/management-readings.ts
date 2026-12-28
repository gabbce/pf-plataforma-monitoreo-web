import assert from 'node:assert/strict'
import { after, before, test, type TestContext } from 'node:test'

import { chromium, type Browser, type Page } from 'playwright'
import { createServer, type ViteDevServer } from 'vite'

import machineExample from '../../docs/contratos/web/ejemplos/machine-detail.json' with { type: 'json' }
import latestExample from '../../docs/contratos/web/ejemplos/latest-normal.json' with { type: 'json' }
import partialExample from '../../docs/contratos/web/ejemplos/latest-partial.json' with { type: 'json' }
import current from '../../docs/contratos/web/ejemplos/work-session-latest.json' with { type: 'json' }
import previous from '../../docs/contratos/web/ejemplos/work-session-detail.json' with { type: 'json' }
import sessions from '../../docs/contratos/web/ejemplos/work-session-list.json' with { type: 'json' }
import previousHistory from '../../docs/contratos/web/ejemplos/work-session-history.json' with { type: 'json' }
import previousReadings from '../../docs/contratos/web/ejemplos/work-session-readings.json' with { type: 'json' }

const machine = machineExample.value
const otherMachine = { ...machine, chassis: '000456', lastAuthenticatedContactAt: null }
const machinePath = `/api/v1/machines/${machine.chassis}`
const sessionsPath = `${machinePath}/work-sessions`
const currentPath = sessionsPath + '/' + current.value.session.workSessionId
const previousPath = sessionsPath + '/' + previous.value.session.workSessionId
const previousSeries = previousPath + '/measurements/history'
const latestPath = currentPath + '/measurements/latest'
let server: ViteDevServer | undefined
let browser: Browser | undefined
let baseUrl: string

before(async () => {
  server = await createServer({ server: { host: '127.0.0.1', port: 0 }, clearScreen: false })
  await server.listen()
  const address = server.httpServer?.address()
  assert.ok(address && typeof address === 'object')
  baseUrl = `http://127.0.0.1:${address.port}`
  browser = await chromium.launch()
})

after(async () => {
  await browser?.close()
  await server?.close()
})

function matchesQuery(item: { definitionId: string; occurredAt: string }, query: URLSearchParams) {
  const from = query.get('from')
  const to = query.get('to')
  return item.definitionId === query.get('definitionId') && (!from || !to ||
    (Date.parse(item.occurredAt) >= Date.parse(from) && Date.parse(item.occurredAt) < Date.parse(to)))
}

async function openPage(context: TestContext, hasTouch = false) {
  assert.ok(browser)
  const page = await browser.newPage({ hasTouch })
  page.setDefaultTimeout(6_000)
  context.after(() => page.context().close())

  await page.route('**/api/v1/**', async (route) => {
    const url = new URL(route.request().url())
    const method = route.request().method()
    if (url.pathname.includes('/work-sessions')) {
      const path = url.pathname.replace(otherMachine.chassis, machine.chassis)
      const summary = url.pathname.includes(otherMachine.chassis) ? partialExample.value : latestExample.value
      const prior = path.startsWith(previousPath)
      if (path === sessionsPath + '/latest') return route.fulfill({ json: current.value })
      if (path === sessionsPath && !url.searchParams.has('asOf')) return route.fulfill({ json: sessions.value })
      if (url.searchParams.get('asOf') !== current.value.asOf) return route.fulfill({ status: 400 })
      if (path === sessionsPath) return route.fulfill({ json: sessions.value })
      if (path === previousPath) return route.fulfill({ json: previous.value })
      if (path === currentPath) return route.fulfill({ json: current.value })
      if (path.endsWith('/measurements/latest')) return route.fulfill({ json: prior ? previousReadings.value : summary })
      const measurements = prior ? previousHistory.value.items : summary.items.map(item => item.measurement)
      const items = measurements.filter(item => matchesQuery(item, url.searchParams))
      return route.fulfill({ json: { asOf: current.value.asOf, page: 1, size: 100, total: items.length, items } })
    }
    switch (`${method} ${url.pathname}${url.search}`) {
      case 'GET /api/v1/machines':
        await route.fulfill({
          json: { items: [machine, otherMachine].map(({ chassis, lastAuthenticatedContactAt }) => (
            { chassis, lastAuthenticatedContactAt }
          )) },
        })
        break
      case `GET ${machinePath}`:
        await route.fulfill({ json: machine })
        break
      case `GET /api/v1/machines/${otherMachine.chassis}`:
        await route.fulfill({ json: otherMachine })
        break
      case 'GET /api/v1/auth/csrf?purpose=logout':
        await route.fulfill({ json: { token: 'logout-test-token' } })
        break
      case 'DELETE /api/v1/auth/session':
        await route.fulfill({ status: 204 })
        break
      default:
        await route.fulfill({ status: 404 })
    }
  })
  return page
}

function openDetail(page: Page) {
  return page.goto(`${baseUrl}/#/maquinas/${machine.chassis}`)
}

async function assertDetailHidden(page: Page) {
  assert.equal(await page.getByRole('heading', { name: /Chasis 000123|Últimas lecturas/ }).count(), 0)
  assert.equal(await page.getByText('Último contacto con la máquina:', { exact: false }).count(), 0)
  assert.equal(await page.getByText('RPM del motor', { exact: true }).count(), 0)
}

async function holdLatest(page: Page) {
  const pending = Promise.withResolvers<{ status: number } | { json: object }>()
  const requested = Promise.withResolvers<void>()
  let response = pending.promise
  await page.route((url) => url.pathname === latestPath, async (route) => {
    requested.resolve()
    await route.fulfill(await response)
  })
  await openDetail(page)
  await page.getByText('Cargando últimas lecturas…').waitFor()
  await page.getByRole('heading', { name: 'Chasis 000123' }).waitFor()
  await requested.promise
  return {
    finish: pending.resolve,
    prepareRetry: () => { response = Promise.resolve({ json: latestExample.value }) },
  }
}

for (const [status, message] of [
  [401, 'La sesión venció. Vuelve a ingresar.'],
  [403, 'Acceso denegado'],
] as const) {
  test(`latest ${status} removes authorized detail and contact`, { timeout: 15_000 }, async (context) => {
    const page = await openPage(context)
    const pending = await holdLatest(page)
    pending.finish({ status })

    await page.getByText(message, { exact: true }).waitFor()
    await assertDetailHidden(page)
  })
}

test('latest 500 keeps the machine detail and retries only the readings', { timeout: 15_000 }, async (context) => {
  const page = await openPage(context)
  let detailRequests = 0
  page.on('request', (request) => {
    if (new URL(request.url()).pathname === machinePath) detailRequests++
  })
  const pending = await holdLatest(page)
  pending.finish({ status: 500 })

  await page.getByRole('alert').getByText('No se pudo completar la consulta').waitFor()
  await page.getByRole('heading', { name: 'Chasis 000123' }).waitFor()
  await page.getByText('Último contacto con la máquina:', { exact: false }).waitFor()
  await page.getByRole('region', { name: 'Últimas lecturas' }).getByText('RPM del motor', { exact: true }).waitFor()
  const detailRequestsBeforeRetry = detailRequests
  assert.ok(detailRequestsBeforeRetry > 0)
  pending.prepareRetry()
  await page.getByRole('region', { name: 'Últimas lecturas' }).getByRole('button', { name: 'Reintentar' }).click()

  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).waitFor()
  assert.equal(await page.getByRole('alert').count(), 0)
  assert.equal(detailRequests, detailRequestsBeforeRetry)
})

async function holdLatestWithoutNetworkCancellation(page: Page) {
  // Deliver a late response even when fetch would normally be cancelled by the app.
  await page.addInitScript((path) => {
    const fetchWithAbort = window.fetch.bind(window)
    window.fetch = (input, init) => fetchWithAbort(input, input === path ? { ...init, signal: null } : init)
  }, latestPath + '?asOf=' + encodeURIComponent(current.value.asOf))
  return holdLatest(page)
}

async function deliverLateReadings(page: Page, pending: Awaited<ReturnType<typeof holdLatest>>) {
  const arriving = page.waitForResponse((response) => new URL(response.url()).pathname === latestPath)
  pending.finish({ json: latestExample.value })
  const response = await arriving
  assert.equal(await response.finished(), null)
  await page.evaluate(() => new Promise<void>((resolve) => {
    requestAnimationFrame(() => requestAnimationFrame(() => resolve()))
  }))
}

test('late latest readings cannot overwrite a different machine', { timeout: 15_000 }, async (context) => {
  const page = await openPage(context)
  const pending = await holdLatestWithoutNetworkCancellation(page)

  await page.getByRole('link', { name: 'Máquinas' }).first().click()
  await page.getByRole('link', { name: `Ver máquina ${otherMachine.chassis}` }).click()
  await page.getByRole('heading', { name: `Chasis ${otherMachine.chassis}` }).waitFor()
  await page.getByRole('button', { name: 'Ver detalle de Temperatura del refrigerante' }).waitFor()
  await deliverLateReadings(page, pending)

  await page.getByRole('heading', { name: `Chasis ${otherMachine.chassis}` }).waitFor()
  await page.getByText('Sin mediciones disponibles.', { exact: true }).waitFor()
  assert.equal(await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).count(), 0)
})

test('late latest readings remain hidden after sign-out', { timeout: 15_000 }, async (context) => {
  const page = await openPage(context)
  const pending = await holdLatestWithoutNetworkCancellation(page)

  await page.getByRole('button', { name: 'Cerrar sesión' }).click()
  await page.getByText('La sesión se cerró.', { exact: true }).waitFor()
  await deliverLateReadings(page, pending)

  await assertDetailHidden(page)
  await page.getByRole('heading', { name: 'Ingresar' }).waitFor()
})

for (const width of [360, 768, 1366]) {
  test('session selection, endpoint sample and return from history at ' + width, async context => {
    const page = await openPage(context, width === 360)
    await page.setViewportSize({ width, height: 820 })
    await openDetail(page)
    const selector = page.getByRole('combobox', { name: 'Elegir sesión' })
    await selector.click()
    await page.getByRole('option', { name: /Finalizada/ }).click()
    await page.getByText('Resumen histórico').waitFor()
    const rpm = page.locator('figure[aria-label="Tendencia de RPM del motor"]')
    const zero = rpm.locator('.recharts-dot')
    await zero.waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    if (width === 360) {
      const temperature = page.getByRole('heading', { name: 'Temperatura del refrigerante' })
      assert.ok((await rpm.boundingBox())!.y < (await temperature.boundingBox())!.y)
    }
    if (width === 1366) {
      await zero.hover()
      const tip = page.getByRole('tooltip')
      await tip.getByText('0 rpm').waitFor()
      await tip.getByText(/Fuente · rpm-a/).waitFor()
      await page.mouse.move(0, 0)
      await tip.waitFor({ state: 'hidden' })
      await zero.click()
      await page.getByRole('dialog').waitFor()
      await page.keyboard.press('Escape')
      await page.locator('g[aria-label^="Explorar muestras"]:focus').waitFor()
    }
    await page.getByRole('button', { name: 'Sesión completa', exact: true }).click()
    await page.getByLabel('Desde', { exact: true }).fill('2026-01-15T09:03')
    await page.getByRole('button', { name: 'Aplicar' }).click()
    await page.getByText('El fin debe ser posterior al inicio.').waitFor()
    await page.getByLabel('Desde', { exact: true }).fill('2026-01-15T09:01')
    await page.getByRole('button', { name: 'Aplicar' }).click()
    await rpm.getByText('Sin mediciones en este período.').waitFor()
    await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).waitFor()
    if (width === 1366) await page.keyboard.press('h')
    else await page.getByRole('link', { name: 'Ver historial' }).click()
    await page.getByRole('heading', { name: 'Histórico de sesiones' }).waitFor()
    await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
    await page.getByRole('heading', { name: 'Mediciones de la sesión' }).waitFor()
    await page.getByRole('combobox', { name: 'Variable' }).getByText('RPM del motor').waitFor()
    await page.getByRole('combobox', { name: 'Período' }).getByText('Sesión completa').waitFor()
    await zero.waitFor()
    const row = page.getByRole('row').filter({ hasText: '0 rpm' })
    const trigger = row.getByRole('button')
    if (width === 360) await row.tap({ position: { x: 12, y: 22 } })
    else await trigger.press('Enter')
    const panel = page.getByRole('dialog')
    await panel.locator('time[datetime="' + previous.value.session.endedAt + '"]').waitFor()
    await panel.getByText('Contexto del registro').click()
    await panel.getByText('cfg-a', { exact: true }).waitFor()
    await page.keyboard.press('Escape')
    await row.locator('button:focus').waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    await page.getByRole('link', { name: 'Volver al resumen' }).click()
    await rpm.getByText('Sin mediciones en este período.').waitFor()
    await page.getByRole('button', { name: 'Restablecer' }).click()
    await zero.waitFor()
    await page.getByRole('button', { name: 'Volver a la actual' }).click()
    await page.getByText('En curso', { exact: true }).waitFor()
    assert.equal(await page.getByText('Resumen histórico').count(), 0)
  })
}

test('direct history and selector open the list first without changing the machine selection', async context => {
  const page = await openPage(context)
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
  await page.getByRole('heading', { name: 'Mediciones de la sesión' }).waitFor()
  await page.getByRole('link', { name: 'Volver al resumen' }).click()
  await page.getByText('En curso', { exact: true }).waitFor()
  await page.getByRole('combobox', { name: 'Elegir sesión' }).click()
  await page.getByRole('option', { name: 'Ver todas las sesiones' }).click()
  await page.getByRole('heading', { name: 'Histórico de sesiones' }).waitFor()
})

async function openLiveSummary(context: TestContext) {
  const page = await openPage(context)
  await page.clock.install({ time: new Date(current.value.asOf) })
  await openDetail(page)
  const chart = page.locator('figure[aria-label="Tendencia de RPM del motor"]')
  await chart.locator('.recharts-dot').waitFor()
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now() + 500)))
  const requests: URL[] = []
  page.on('request', request => {
    const url = new URL(request.url())
    if (url.pathname.startsWith(machinePath)) requests.push(url)
  })
  return { page, chart, requests }
}

test('a live refresh publishes a complete cut, keeps the chart and preserves the open sample', async context => {
  const { page, chart, requests } = await openLiveSummary(context)
  const asOf = '2026-01-15T12:11:03.123456Z'
  const contact = '2026-01-15T12:11:02Z'
  const [rpm, coolant] = latestExample.value.items
  const sample = {
    ...rpm.measurement, recordId: '00000000-0000-4000-8000-000000000011', value: 950,
    occurredAt: '2026-01-15T12:10:59Z', receivedAt: contact,
  }
  const release = Promise.withResolvers<void>()
  await page.route(url => url.pathname === machinePath, route =>
    route.fulfill({ json: { ...machine, lastAuthenticatedContactAt: contact } }))
  await page.route(url => url.pathname === sessionsPath + '/latest', route =>
    route.fulfill({ json: { ...current.value, asOf } }))
  await page.route(url => url.pathname === sessionsPath, route =>
    route.fulfill({ json: { ...sessions.value, asOf } }))
  await page.route(url => url.pathname === latestPath, route =>
    route.fulfill({ json: { asOf, items: [{ ...rpm, measurement: sample }, coolant] } }))
  const series = currentPath + '/measurements/history'
  await page.route(url => url.pathname === series, async route => {
    const query = new URL(route.request().url()).searchParams
    const isRpm = query.get('definitionId') === rpm.measurement.definitionId
    if (isRpm) await release.promise
    const items = isRpm ? [rpm.measurement, sample] : [coolant.measurement]
    await route.fulfill({ json: { asOf, page: 1, size: 100, total: items.length, items } })
  })
  const original = await chart.locator('svg.recharts-surface').first().elementHandle()
  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
  const panel = page.getByRole('dialog')
  await panel.waitFor()
  const pending = page.waitForRequest(request => {
    const url = new URL(request.url())
    return url.pathname === series && url.searchParams.get('definitionId') === rpm.measurement.definitionId
  })
  await page.clock.runFor(3_000)
  await pending
  await page.clock.runFor(9_000)
  assert.equal(requests.filter(url => url.pathname === sessionsPath + '/latest').length, 1)
  assert.equal(requests.filter(url => url.pathname === machinePath).length, 1)
  assert.equal(await page.locator('time[datetime="' + contact + '"]').count(), 0)
  assert.equal(await page.getByText('950', { exact: true }).count(), 0)
  assert.equal(await chart.locator('.recharts-dot').count(), 1)
  release.resolve()
  await page.locator('section[aria-label="Últimas lecturas"]').getByText('950', { exact: true }).waitFor()
  await page.locator('time[datetime="' + contact + '"]').waitFor()
  await chart.locator('.recharts-dot').nth(1).waitFor()
  assert.ok(await original.evaluate(element => element.isConnected))
  await panel.locator('time[datetime="' + rpm.measurement.occurredAt + '"]').waitFor()
  const dependent = requests.filter(url => [sessionsPath, latestPath, series].includes(url.pathname))
  assert.deepEqual(dependent.map(url => url.pathname).sort(), [sessionsPath, latestPath, series, series].sort())
  assert.ok(dependent.every(url => url.searchParams.get('asOf') === asOf))
  requests.length = 0
  await page.clock.runFor(2_999)
  assert.deepEqual(requests, [])
  const next = page.waitForRequest(request => new URL(request.url()).pathname === sessionsPath + '/latest')
  await page.clock.runFor(1)
  await next
})

test('without new samples the same cycle follows server activity, age, freshness and late closure', async context => {
  const { page, chart } = await openLiveSummary(context)
  const rpm = latestExample.value.items[0]
  let asOf = current.value.asOf
  let status = 'IN_PROGRESS'
  let endedAt: string | null = null
  await page.route(url => url.pathname.startsWith(machinePath), route => {
    const { pathname, searchParams } = new URL(route.request().url())
    const session = { ...current.value.session, status, endedAt,
      durationSeconds: endedAt ? (Date.parse(endedAt) - Date.parse(current.value.session.startedAt)) / 1000 : null }
    if (pathname === machinePath) return route.fulfill({ json: { ...machine, lastAuthenticatedContactAt: asOf } })
    if (pathname === sessionsPath + '/latest') return route.fulfill({ json: { asOf, session } })
    if (searchParams.get('asOf') !== asOf) return route.fulfill({ status: 400 })
    if (pathname === sessionsPath) return route.fulfill({ json: {
      ...sessions.value, asOf, items: [session, previous.value.session],
    } })
    if (pathname === latestPath) return route.fulfill({ json: { asOf, items: [
      { ...rpm, freshness: 'UNKNOWN' }, { ...latestExample.value.items[1], freshness: 'STALE' },
    ] } })
    const items = latestExample.value.items.map(item => item.measurement).filter(item => matchesQuery(item, searchParams))
    return route.fulfill({ json: { asOf, items, total: items.length, page: 1, size: 100 } })
  })

  await chart.locator('g[aria-label^="Explorar muestras"]').press('Enter')
  const panel = page.getByRole('dialog')
  await panel.waitFor()
  // Only the server infers inactivity. Contact and measurement timestamps have different roles.
  for (const [cut, state, label, age, end] of [
    ['13:10:59', 'IN_PROGRESS', 'En curso', '61 min 59 s', null],
    ['13:11:00', 'END_UNCONFIRMED', 'Finalización sin confirmar', '62 min', null],
    ['13:11:03', 'IN_PROGRESS', 'En curso', '62 min 3 s', null],
    ['13:11:12', 'FINISHED', 'Finalizada', '62 min 12 s', '13:11:06'],
  ] as const) {
    asOf = '2026-01-15T' + cut + 'Z'
    status = state
    endedAt = end && '2026-01-15T' + end + 'Z'
    await page.clock.runFor(3_000)
    await panel.getByText(age, { exact: true }).waitFor()
    await page.getByText(label, { exact: true }).waitFor()
    await page.getByText('Vigencia desconocida', { exact: true }).waitFor()
    await page.getByText('Desactualizada', { exact: true }).waitFor()
    assert.equal(await chart.locator('.recharts-dot').count(), 1)
  }
})

test('a failed refresh retains the last complete summary until automatic recovery', async context => {
  const { page, chart } = await openLiveSummary(context)
  await page.route(url => url.pathname === latestPath, route => route.fulfill({ status: 500 }), { times: 1 })
  await page.clock.runFor(3_000)
  const warning = page.getByText(/Actualización pendiente/)
  await warning.waitFor()
  assert.ok(await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).isVisible())
  assert.equal(await chart.locator('.recharts-dot').count(), 1)
  await page.clock.runFor(3_000)
  await warning.waitFor({ state: 'hidden' })
  assert.equal(await chart.locator('.recharts-dot').count(), 1)
})

async function setHidden(page: Page, hidden: boolean) {
  await page.evaluate(value => {
    Object.defineProperty(document, 'hidden', { configurable: true, value })
    Object.defineProperty(document, 'visibilityState', { configurable: true, value: value ? 'hidden' : 'visible' })
    document.dispatchEvent(new Event('visibilitychange'))
  }, hidden)
}

test('hiding cancels a refresh and visibility resumes it immediately, while history stays frozen', async context => {
  const { page, requests } = await openLiveSummary(context)
  const release = Promise.withResolvers<void>()
  await page.route(url => url.pathname === latestPath, async route => {
    await release.promise
    await route.fulfill({ status: 403 })
  }, { times: 1 })
  const pending = page.waitForRequest(request => new URL(request.url()).pathname === latestPath)
  await page.clock.runFor(3_000)
  const held = await pending
  const cancelled = page.waitForEvent('requestfailed', request => request === held)
  await setHidden(page, true)
  release.resolve()
  await cancelled
  requests.length = 0
  await page.clock.runFor(9_000)
  assert.deepEqual(requests, [])
  const resumed = page.waitForResponse(response => new URL(response.url()).pathname === latestPath)
  await setHidden(page, false)
  assert.equal((await resumed).status(), 200)
  // Let React complete the lazy route transition before advancing the clock again.
  await page.clock.resume()
  await page.getByRole('link', { name: 'Ver historial' }).click()
  await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).waitFor()
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now() + 500)))
  requests.length = 0
  await page.clock.runFor(9_000)
  await setHidden(page, true)
  await setHidden(page, false)
  assert.deepEqual(requests, [])
})

async function startNextCycle(page: Page) {
  const asOf = '2026-01-15T12:12:03Z'
  const next = {
    ...current.value.session, startedAt: '2026-01-15T12:12:00Z',
    workSessionId: '00000000-0000-4000-8000-000000000103',
  }
  const ended = {
    ...current.value.session, status: 'FINISHED', endedAt: '2026-01-15T12:11:30Z', durationSeconds: 390,
  }
  await page.route(url => url.pathname.startsWith(sessionsPath), route => {
    const { pathname, searchParams } = new URL(route.request().url())
    if (pathname === sessionsPath + '/latest') return route.fulfill({ json: { asOf, session: next } })
    if (searchParams.get('asOf') !== asOf) return route.fulfill({ status: 400 })
    if (pathname === sessionsPath) return route.fulfill({ json: {
      ...sessions.value, asOf, items: [next, ended, previous.value.session], total: 3,
    } })
    if (pathname === currentPath) return route.fulfill({ json: { asOf, session: ended } })
    if (pathname === previousPath) return route.fulfill({ json: { ...previous.value, asOf } })
    const prior = pathname.startsWith(previousPath)
    const readings = prior ? previousReadings.value.items : pathname.startsWith(currentPath) ? latestExample.value.items : []
    if (pathname.endsWith('/latest')) return route.fulfill({ json: { asOf, items: readings } })
    const measurements = prior ? previousHistory.value.items : readings.map(item => item.measurement)
    const items = measurements.filter(item => matchesQuery(item, searchParams))
    return route.fulfill({ json: { asOf, items, total: items.length, page: 1, size: 100 } })
  })
}

test('closing a reading keeps the interval editor and its focus through a cycle change', async context => {
  const { page, chart } = await openLiveSummary(context)
  await page.getByRole('button', { name: 'Sesión completa', exact: true }).click()
  const from = page.getByLabel('Desde', { exact: true })
  const to = page.getByLabel(/Hasta/)
  await from.fill('2026-01-15T09:10')
  const end = await to.inputValue()
  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
  await page.getByRole('dialog').waitFor()
  await page.keyboard.press('Escape')
  await page.getByRole('dialog').waitFor({ state: 'hidden' })
  await page.clock.runFor(100)
  await from.focus()
  await startNextCycle(page)
  await page.clock.runFor(3_000)
  await page.getByRole('button', { name: 'Ver sesión actual' }).waitFor()
  assert.equal(await from.inputValue(), '2026-01-15T09:10')
  assert.equal(await to.inputValue(), end)
  assert.ok(await from.evaluate(input => input === document.activeElement))
  await page.getByRole('button', { name: 'Aplicar' }).click()
  await chart.getByText('Sin mediciones en este período.').waitFor()
  await page.locator('button:focus').filter({ hasText: 'Intervalo personalizado' }).waitFor()
})

for (const choice of ['automatic', 'previous', 'interval']) {
  test('a new empty cycle respects the ' + choice + ' selection', async context => {
    const { page, chart } = await openLiveSummary(context)
    const selector = page.getByRole('combobox', { name: 'Elegir sesión' })
    if (choice === 'automatic') {
      await chart.locator('g[aria-label^="Explorar muestras"]').focus()
      await chart.locator('g[aria-label^="Explorar muestras"]:focus').waitFor()
    } else if (choice === 'previous') {
      await selector.click()
      await page.getByRole('option', { name: /Finalizada/ }).click()
      await page.getByText('Resumen histórico').waitFor()
    } else if (choice === 'interval') {
      await page.getByRole('button', { name: 'Sesión completa', exact: true }).click()
      await page.getByLabel('Desde', { exact: true }).fill('2026-01-15T09:10')
      await page.getByRole('button', { name: 'Aplicar' }).click()
      await chart.getByText('Sin mediciones en este período.').waitFor()
    }
    await startNextCycle(page)
    await page.clock.runFor(3_000)
    if (choice !== 'automatic') {
      const follow = page.getByRole('button', { name: 'Ver sesión actual' })
      await follow.waitFor()
      assert.ok(await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).isVisible())
      await page.getByText('Finalizada', { exact: true }).waitFor()
      if (choice === 'interval') {
        await page.getByRole('button', { name: 'Intervalo personalizado' }).waitFor()
      } else {
        await chart.locator('.recharts-dot').waitFor()
      }
      await follow.click()
    }
    await page.getByText('Sin mediciones en esta sesión.').waitFor()
    await selector.getByText(/09:12:00/).waitFor()
    if (choice === 'automatic') assert.ok(await selector.evaluate(control => control === document.activeElement))
    assert.equal(await page.locator('.recharts-dot').count(), 0)
    assert.equal(await page.getByRole('button', { name: /Ver detalle/ }).count(), 0)
  })
}

test('expiry during refresh clears the session without waiting for a pending series', async context => {
  const { page } = await openLiveSummary(context)
  const release = Promise.withResolvers<void>()
  const pending = page.waitForRequest(request => new URL(request.url()).pathname === currentPath + '/measurements/history')
  await page.route(url => url.pathname === currentPath + '/measurements/history', async route => {
    await release.promise
    await route.fallback()
  })
  await page.route(url => url.pathname === latestPath, async route => {
    await pending
    await route.fulfill({ status: 401 })
  })
  await page.clock.runFor(3_000)
  try {
    await page.getByText('La sesión venció. Vuelve a ingresar.', { exact: true }).waitFor()
    await assertDetailHidden(page)
  } finally {
    release.resolve()
  }
})

test('denial on a later page removes the open sheet and survives navigation after a parallel failure', { timeout: 15_000 }, async context => {
  const { page } = await openLiveSummary(context)
  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
  await page.getByRole('dialog').waitFor()
  const release = Promise.withResolvers<void>()
  const second = Promise.withResolvers<void>()
  await page.route(url => url.pathname === currentPath + '/measurements/history', async route => {
    const query = new URL(route.request().url()).searchParams
    if (query.get('definitionId') !== 'engine.rpm') return route.fulfill({ status: 500 })
    if (query.get('page') === '1') {
      return route.fulfill({ json: {
        asOf: current.value.asOf, page: 1, size: 1, total: 2, items: [latestExample.value.items[0].measurement],
      } })
    }
    second.resolve()
    await release.promise
    await route.fulfill({ status: 403 })
  })
  await page.clock.runFor(3_000)
  await second.promise
  assert.ok(await page.getByRole('dialog').isVisible())
  release.resolve()
  await page.getByText('Acceso denegado', { exact: true }).waitFor()
  await assertDetailHidden(page)
  assert.equal(await page.getByRole('dialog').count(), 0)
  await page.keyboard.press('h')
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  await page.getByText('Acceso denegado', { exact: true }).waitFor()
  assert.equal(await page.getByText('Histórico de sesiones').count(), 0)
})

test('no sessions never falls back to machine readings or series', async context => {
  const page = await openPage(context)
  const calls: string[] = []
  page.on('request', request => {
    if (request.url().includes('/measurements/')) calls.push(request.url())
  })
  await page.route(url => url.pathname === sessionsPath + '/latest', route =>
    route.fulfill({ json: { asOf: current.value.asOf, session: null } }))
  await openDetail(page)
  await page.getByText('Esta máquina aún no tiene sesiones de trabajo.').waitFor()
  assert.deepEqual(calls, [])
})

test('touch separates overlapping samples, opens the chosen reading and restores focus', async context => {
  const page = await openPage(context, true)
  await page.setViewportSize({ width: 360, height: 800 })
  const sample = latestExample.value.items[0].measurement
  const items = [sample, { ...sample, recordId: 'second', context: { ...sample.context, sourceId: 'rpm-second' } }]
  await page.route(url => url.pathname.endsWith('/measurements/history') &&
    url.searchParams.get('definitionId') === sample.definitionId, route =>
    route.fulfill({ json: { asOf: current.value.asOf, items, total: 2, size: 100, page: 1 } }))
  await openDetail(page)
  const chart = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  await chart.locator('.recharts-dot').last().tap()
  const group = page.getByRole('listbox', { name: 'Muestras cercanas de RPM del motor' })
  await group.waitFor()
  const options = group.getByRole('option')
  assert.equal(await options.count(), 2)
  await options.last().tap()
  const panel = page.getByRole('dialog')
  await panel.getByText('Contexto del registro').tap()
  await panel.getByText('rpm-second', { exact: true }).waitFor()
  await panel.getByRole('button', { name: 'Cerrar' }).tap()
  await chart.locator('g[aria-label^="Explorar muestras"]:focus').waitFor()
})

test('the latest unconfirmed cycle has no inherited measurements and a separate machine contact', async context => {
  const page = await openPage(context)
  const session = { ...current.value.session, status: 'END_UNCONFIRMED' }
  await page.route(url => url.pathname === sessionsPath + '/latest', route =>
    route.fulfill({ json: { asOf: current.value.asOf, session } }))
  await page.route(url => url.pathname === sessionsPath, route =>
    route.fulfill({ json: { ...sessions.value, items: [session, previous.value.session] } }))
  await page.route(url => url.pathname.startsWith(currentPath + '/measurements/'), route =>
    route.fulfill({ json: { asOf: current.value.asOf, items: [], page: 1, size: 100, total: 0 } }))
  await openDetail(page)
  await page.getByText('Finalización sin confirmar', { exact: true }).first().waitFor()
  await page.getByText('Sin mediciones en esta sesión.').waitFor()
  await page.getByText(/Último contacto con la máquina/).waitFor()
  assert.equal(await page.locator('.recharts-dot').count(), 0)
  assert.equal(await page.getByRole('button', { name: /Ver detalle/ }).count(), 0)
})

test('previous session with unknown start keeps the known end distinct', async context => {
  const page = await openPage(context)
  const session = { ...previous.value.session, startedAt: null, durationSeconds: null }
  await page.route(url => url.pathname === previousPath, route =>
    route.fulfill({ json: { asOf: current.value.asOf, session } }))
  await openDetail(page)
  await page.getByRole('combobox', { name: 'Elegir sesión' }).click()
  await page.getByRole('option', { name: /Finalizada/ }).click()
  const region = page.getByRole('region', { name: 'Sesión de trabajo' })
  await region.getByText('Sin determinar', { exact: true }).first().waitFor()
  assert.equal(await region.getByText('Sin determinar', { exact: true }).count(), 2)
  await region.getByRole('combobox').getByText(/Fin .*09:03:00/).waitFor()
})

test('a missing session, a transient failure and a date search without matches have distinct outcomes', async context => {
  const page = await openPage(context)
  await page.route(url => url.pathname === previousPath, route => route.fulfill({ status: 404 }))
  await page.goto(baseUrl + '/#/maquinas/000123/historico/' + previous.value.session.workSessionId)
  await page.getByText('La información solicitada ya no está disponible.').waitFor()
  assert.equal(await page.getByRole('table').count(), 0)
  assert.equal(await page.getByRole('figure').count(), 0)
  await page.getByRole('link', { name: 'Todas las sesiones' }).click()
  await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).waitFor()
  let attempts = 0
  await page.route(url => url.pathname === sessionsPath && url.searchParams.has('from'), route =>
    ++attempts === 1 ? route.fulfill({ status: 500 }) :
      route.fulfill({ json: { ...sessions.value, total: 0, items: [] } }))
  await page.getByLabel('Desde', { exact: true }).fill('2026-01-10')
  await page.getByLabel('Hasta', { exact: true }).fill('2026-01-10')
  await page.getByRole('button', { name: 'Consultar', exact: true }).click()
  await page.getByRole('button', { name: 'Reintentar' }).click()
  await page.getByText('No hay sesiones que coincidan con estas fechas.').waitFor()
  assert.equal(attempts, 2)
  assert.equal(await page.getByRole('link', { name: /Ver sesión/ }).count(), 0)
})

test('date search uses both local midnights and restores the filtered page and cutoff on return', async context => {
  const page = await openPage(context)
  const queries: URLSearchParams[] = []
  const detailCuts: (string | null)[] = []
  let cutoff = '2026-01-15T12:12:00.123456Z'
  await page.route(url => url.pathname === sessionsPath, async route => {
    const query = new URL(route.request().url()).searchParams
    queries.push(query)
    if (!query.has('from')) return route.fallback()
    const number = Number(query.get('page'))
    if (number === 1) cutoff = query.get('asOf') ?? cutoff
    return route.fulfill({ json: {
      asOf: cutoff, page: number, total: 2, size: 1, items: [sessions.value.items[number - 1]],
    } })
  })
  await page.route(url => url.pathname === previousPath || url.pathname === previousSeries, route => {
    const url = new URL(route.request().url())
    detailCuts.push(url.searchParams.get('asOf'))
    const data = url.pathname === previousPath ? previous.value : previousHistory.value
    return route.fulfill({ json: { ...data, asOf: cutoff } })
  })
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  const from = page.getByLabel('Desde', { exact: true })
  const to = page.getByLabel('Hasta', { exact: true })
  const run = page.getByRole('button', { name: 'Consultar', exact: true })
  const previousLink = page.getByRole('link', { name: /Finalizada.*Ver sesión/ })
  await previousLink.waitFor()
  assert.equal(await from.inputValue(), '')
  assert.equal(await to.inputValue(), '')
  const first = queries.length
  await from.fill('2026-01-15')
  await run.click()
  await page.getByText('Completá ambas fechas o dejá las dos vacías.').waitFor()
  await to.fill('2026-01-14')
  await run.click()
  await page.getByText('La fecha final no puede ser anterior a la inicial.').waitFor()
  await to.fill('2026-01-15')
  assert.equal(queries.length, first)
  assert.ok(await previousLink.isVisible())
  await run.click()
  await page.getByRole('button', { name: 'Siguiente' }).press('Enter')
  await previousLink.waitFor()
  await page.locator('h2:focus').waitFor()
  const second = queries.at(-1)!
  assert.equal(second.get('from'), '2026-01-15T03:00:00.000Z')
  assert.equal(second.get('to'), '2026-01-16T03:00:00.000Z')
  assert.equal(second.get('page'), '2')
  assert.equal(second.get('asOf'), cutoff)
  await previousLink.click()
  await page.getByRole('row').filter({ hasText: '0 rpm' }).waitFor()
  assert.ok(detailCuts.length >= 2)
  assert.ok(detailCuts.every(cut => cut === cutoff))
  await page.getByRole('link', { name: 'Todas las sesiones' }).click()
  await page.locator('a:focus').filter({ hasText: 'Ver sesión' }).waitFor()
  await previousLink.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  assert.equal(await to.inputValue(), '2026-01-15')
  await page.getByText('Página 2 de 2').waitFor()
  assert.ok(await previousLink.evaluate(link => link === document.activeElement))
  assert.equal(queries.at(-1)!.get('asOf'), cutoff)
  await page.getByRole('button', { name: 'Restablecer' }).click()
  await page.getByRole('link', { name: /En curso.*Ver sesión/ }).waitFor()
  assert.equal(await from.inputValue(), '')
  assert.equal(await to.inputValue(), '')
  assert.equal(queries.at(-1)!.has('from') || queries.at(-1)!.has('to'), false)
})

test('one complete chart spans server and table pages until a new variable and interval are applied', async context => {
  const page = await openPage(context)
  const session = {
    ...previous.value.session,
    startedAt: '2026-01-15T02:50:00Z', endedAt: '2026-01-15T03:10:00Z', durationSeconds: 1200,
  }
  const sample = previousHistory.value.items[0]
  const records = Array.from({ length: 21 }, (_, index) => {
    const time = Date.parse(session.startedAt) + index * 60_000
    return {
      ...sample, recordId: '00000000-0000-4000-8000-' + String(index + 1).padStart(12, '0'),
      value: index === 20 ? 0 : 850 + index, occurredAt: new Date(time).toISOString(),
      receivedAt: new Date(time + 2_000).toISOString(),
    }
  })
  const requests: URLSearchParams[] = []
  await page.route(url => url.pathname === sessionsPath, route =>
    route.fulfill({ json: { ...sessions.value, items: [current.value.session, session] } }))
  await page.route(url => url.pathname === previousPath, route =>
    route.fulfill({ json: { ...previous.value, session } }))
  await page.route(url => url.pathname === previousSeries, route => {
    const query = new URL(route.request().url()).searchParams
    requests.push(query)
    const number = Number(query.get('page'))
    const size = 12
    const items = query.get('definitionId') === sample.definitionId ? records : [{
      ...latestExample.value.items[1].measurement,
      occurredAt: '2026-01-15T02:59:00Z', receivedAt: '2026-01-15T02:59:04Z',
    }]
    return route.fulfill({ json: {
      asOf: current.value.asOf, page: number, size, total: items.length,
      items: items.slice((number - 1) * size, number * size),
    } })
  })
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
  const chart = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  const dots = chart.locator('.recharts-dot')
  await dots.last().waitFor()
  assert.equal(await dots.count(), 21)
  assert.equal(await page.locator('tbody tr').count(), 20)
  // StrictMode can abort the initial mount after the first request has reached the server.
  assert.deepEqual([...new Set(requests.map(query => query.get('page')))], ['1', '2'])
  const beforeEdit = requests.length
  assert.ok(requests.every(query => query.get('asOf') === current.value.asOf &&
    query.get('definitionId') === 'engine.rpm' && !query.has('from') && !query.has('to')))
  await page.getByRole('button', { name: 'Siguiente' }).click()
  const zero = page.getByRole('row').filter({ hasText: '0 rpm' })
  await zero.waitFor()
  assert.equal(await page.locator('tbody tr').count(), 1)
  await page.getByRole('combobox', { name: 'Variable' }).click()
  await page.getByRole('option', { name: 'Temperatura del refrigerante' }).click()
  await page.getByRole('combobox', { name: 'Período' }).click()
  await page.getByRole('option', { name: 'Intervalo personalizado' }).click()
  const from = page.getByLabel('Desde', { exact: true })
  const to = page.getByLabel(/Hasta/)
  const run = page.getByRole('button', { name: 'Consultar', exact: true })
  await from.fill('2026-01-15T00:01')
  await to.fill('2026-01-15T00:01')
  await run.click()
  await page.getByText('El fin debe ser posterior al inicio.').waitFor()
  await from.fill('2026-01-14T23:59')
  assert.equal(requests.length, beforeEdit)
  assert.equal(await dots.count(), 21)
  assert.ok(await zero.isVisible())
  await run.click()
  await page.getByRole('row').filter({ hasText: '55 °C' }).waitFor()
  await page.getByRole('figure', { name: 'Tendencia de Temperatura del refrigerante' }).locator('.recharts-dot').waitFor()
  assert.equal(await chart.count(), 0)
  assert.equal(requests.length, beforeEdit + 1)
  const applied = requests.at(-1)!
  assert.equal(applied.get('definitionId'), 'engine.coolant_temperature')
  assert.equal(applied.get('from'), '2026-01-15T02:59:00.000Z')
  assert.equal(applied.get('to'), '2026-01-15T03:01:00.000Z')
})

for (const [status, message] of [
  [401, 'La sesión venció. Vuelve a ingresar.'],
  [403, 'Acceso denegado'],
] as const) {
  test('measurement page two returning ' + status + ' clears the entire historical consultation', async context => {
    const page = await openPage(context)
    const release = Promise.withResolvers<void>()
    await page.route(url => url.pathname === previousSeries, async route => {
      const query = new URL(route.request().url()).searchParams
      if (query.get('page') === '1') {
        return route.fulfill({ json: { ...previousHistory.value, total: 2, size: 1 } })
      }
      await release.promise
      return route.fulfill({ status })
    })
    await page.goto(baseUrl + '/#/maquinas/000123/historico')
    const second = page.waitForRequest(request => {
      const url = new URL(request.url())
      return url.pathname === previousSeries && url.searchParams.get('page') === '2'
    })
    await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
    await second
    assert.equal(await page.getByRole('table').count(), 0)
    assert.equal(await page.getByRole('figure').count(), 0)
    release.resolve()
    await page.getByText(message, { exact: true }).waitFor()
    await assertDetailHidden(page)
    assert.equal(await page.getByRole('heading', { name: 'Mediciones de la sesión' }).count(), 0)
    if (status === 403) {
      await page.goBack()
      await page.getByText(message, { exact: true }).waitFor()
      assert.equal(await page.getByRole('link', { name: /Ver sesión/ }).count(), 0)
    }
  })
}

test('back and forward retain each list origin and the cutoff used to open its measurement detail', async context => {
  const page = await openPage(context)
  const cuts = ['2026-01-15T13:11:00.123Z', '2026-01-15T14:12:00.456Z']
  let lastCut: string | null = null
  await page.route(url => url.pathname === sessionsPath && url.searchParams.has('from'), async route => {
    const query = new URL(route.request().url()).searchParams
    const asOf = query.get('asOf') ?? cuts[query.get('from')!.startsWith('2026-01-14') ? 0 : 1]
    return route.fulfill({ json: { ...sessions.value, asOf } })
  })
  await page.route(url => url.pathname === previousPath || url.pathname === previousSeries, async route => {
    const url = new URL(route.request().url())
    lastCut = url.searchParams.get('asOf')
    const data = url.pathname === previousPath ? previous.value : previousHistory.value
    return route.fulfill({ json: { ...data, asOf: lastCut } })
  })
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  const from = page.getByLabel('Desde', { exact: true })
  const row = page.getByRole('link', { name: /Finalizada.*Ver sesión/ })
  const reading = page.getByRole('row').filter({ hasText: '0 rpm' })
  const all = page.getByRole('link', { name: 'Todas las sesiones' })
  for (const index of [0, 1]) {
    await row.waitFor()
    await from.fill('2026-01-' + (14 + index))
    await page.getByLabel('Hasta', { exact: true }).fill('2026-01-15')
    await page.getByRole('button', { name: 'Consultar', exact: true }).click()
    await page.getByText((14 + index) + '/01/2026 – 15/01/2026', { exact: true }).waitFor()
    await row.click()
    await reading.waitFor()
    assert.equal(lastCut, cuts[index])
    if (!index) await all.click()
  }
  await page.goBack()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  await page.goBack()
  await reading.waitFor()
  assert.equal(lastCut, cuts[0])
  await page.goForward()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  await page.goBack()
  await reading.waitFor()
  await all.click()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-14')
  await from.fill('2026-01-15')
  await page.getByRole('button', { name: 'Consultar', exact: true }).click()
  await page.getByText('15/01/2026 – 15/01/2026', { exact: true }).waitFor()
  await page.getByRole('link', { name: 'Volver al resumen' }).click()
  await page.getByRole('link', { name: 'Ver historial' }).waitFor()
  await page.goBack()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
})

test('malformed links do not submit a session query', async context => {
  const page = await openPage(context)
  let requested = false
  page.on('request', request => {
    if (request.url().includes('/work-sessions/bad-id')) requested = true
  })
  await page.goto(baseUrl + '/#/maquinas/000123/historico/bad-id')
  await page.getByText('La información solicitada ya no está disponible.').waitFor()
  assert.equal(requested, false)
  assert.equal(await page.getByRole('button', { name: 'Reintentar' }).count(), 0)
})
