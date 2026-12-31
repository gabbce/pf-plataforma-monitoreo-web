import assert from 'node:assert/strict'
import { after, before, test, type TestContext } from 'node:test'

import { chromium, type Browser, type Locator, type Page } from 'playwright'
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
  const workspace = await browser.newContext({ hasTouch })
  workspace.setDefaultTimeout(10_000)
  workspace.setDefaultNavigationTimeout(20_000)
  context.after(() => workspace.close())

  await workspace.route('**/api/v1/**', async (route) => {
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
      case 'GET /api/v1/auth/session':
        return route.fulfill({ json: {
          identity: 'browser-workspace', accountIdentity: 'operator', serverTime: current.value.asOf, rememberUntil: null,
          expiresAt: '2026-01-15T16:11:00Z', absoluteExpiresAt: '2026-01-16T00:11:00Z',
        } })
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
  return workspace.newPage()
}

function openDetail(page: Page) {
  return page.goto(`${baseUrl}/#/maquinas/${machine.chassis}`)
}

async function assertDetailHidden(page: Page) {
  assert.equal(await page.getByRole('heading', { name: /Chasis 000123|Últimas lecturas/ }).count(), 0)
  assert.equal(await page.getByText('Último contacto con la máquina:', { exact: false }).count(), 0)
  assert.equal(await page.getByText('RPM del motor', { exact: true }).count(), 0)
}

for (const outcome of ['restored', 'revoked', 'not remembered'] as const) {
  test(`foreground expiration with a historical query: ${outcome}`, { timeout: 35_000 }, async context => {
    const page = await openPage(context)
    await page.clock.install({ time: new Date(current.value.asOf) })
    const deadline = '2026-01-15T12:12:00Z'
    const session = {
      identity: 'browser-workspace', accountIdentity: 'operator', serverTime: current.value.asOf,
      rememberUntil: outcome === 'not remembered' ? null : '2026-02-01T12:11:00Z',
      expiresAt: deadline, absoluteExpiresAt: deadline,
    }
    const pending = Promise.withResolvers<void>()
    let expired = false
    let restored = false
    const requests: URL[] = []
    let checks = 0
    let attempts = 0
    await page.route('**/api/v1/auth/**', async route => {
      const request = route.request()
      const url = new URL(request.url())
      if (request.method() === 'GET' && url.pathname.endsWith('/session')) {
        if (expired && !restored) {
          checks++
          return route.fulfill({ status: 401 })
        }
        return route.fulfill({ json: session })
      }
      if (request.method() === 'GET' && url.pathname.endsWith('/csrf') && !url.search) {
        return route.fulfill({ json: { token: 'restore-test-token' } })
      }
      if (request.method() === 'POST' && url.pathname.endsWith('/session/restore')) {
        attempts++
        await pending.promise
        if (outcome !== 'restored') return route.fulfill({ status: outcome === 'revoked' ? 403 : 401 })
        restored = true
        session.serverTime = deadline
        session.expiresAt = '2026-01-15T16:12:00Z'
        session.absoluteExpiresAt = '2026-01-16T00:12:00Z'
        return route.fulfill({ json: session })
      }
      return route.fallback()
    })
    // The latest cut advances while the original historical query stays fixed.
    await page.route(url => url.pathname === sessionsPath + '/latest', route =>
      route.fulfill({ json: { ...current.value, asOf: restored ? deadline : current.value.asOf } }))
    page.on('request', request => {
      const url = new URL(request.url())
      if (url.pathname.startsWith(machinePath)) requests.push(url)
    })
    await page.goto(baseUrl + '/#/maquinas/000123/historico')
    await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
    await page.getByRole('combobox', { name: 'Variable' }).click()
    await page.getByRole('option', { name: 'Temperatura del refrigerante' }).click()
    await page.getByRole('combobox', { name: 'Período' }).click()
    await page.getByRole('option', { name: 'Intervalo personalizado' }).click()
    await page.getByLabel('Desde', { exact: true }).fill('2026-01-15T09:01')
    await page.getByLabel(/Hasta/).fill('2026-01-15T09:02')
    await page.getByRole('button', { name: 'Consultar', exact: true }).click()
    const result = page.getByText('Sin mediciones en este intervalo.', { exact: true })
    await result.waitFor()
    const original = requests.findLast(url => url.pathname === previousSeries)!
    assert.equal(original.searchParams.get('definitionId'), 'engine.coolant_temperature')
    assert.equal(original.searchParams.get('from'), '2026-01-15T12:01:00.000Z')
    assert.equal(original.searchParams.get('asOf'), current.value.asOf)
    requests.length = 0
    expired = true
    const restore = outcome === 'not remembered' ? undefined : page.waitForRequest('**/auth/session/restore')
    await page.clock.fastForward(61_000)
    if (restore) {
      const request = await restore
      assert.equal(await request.headerValue('X-CSRF-TOKEN'), 'restore-test-token')
    }
    await page.getByRole('heading', { name: 'Mediciones de la sesión' }).waitFor({ state: 'detached' })
    assert.equal(await result.count(), 0)
    assert.equal(requests.length, 0)
    pending.resolve()
    if (outcome === 'restored') {
      await result.waitFor()
      assert.ok(requests.some(url => url.pathname === machinePath))
      assert.ok(requests.some(url => url.pathname === previousPath))
      const queries = requests.filter(url => url.pathname === previousSeries)
      assert.ok(queries.length > 0 && queries.every(url => url.href === original.href))
      assert.equal(await page.getByLabel('Desde', { exact: true }).inputValue(), '2026-01-15T09:01')
    } else {
      if (outcome === 'revoked') await page.getByText('Acceso denegado', { exact: true }).waitFor()
      else await page.getByRole('heading', { name: 'Ingresar' }).waitFor()
      await page.clock.fastForward(60_000)
      assert.equal(await page.getByRole('button', { name: 'Reintentar' }).count(), 0)
      assert.equal(requests.length, 0)
      assert.equal(await result.count(), 0)
    }
    assert.ok(checks > 0)
    assert.equal(attempts, outcome === 'not remembered' ? 0 : 1)
    if (outcome === 'not remembered') {
      await page.route('**/auth/session', route => {
        if (route.request().method() === 'POST') return route.fulfill({ status: 204 })
        return route.fulfill({ json: {
          ...session, identity: 'new-login', serverTime: deadline,
          expiresAt: '2026-01-15T16:12:00Z', absoluteExpiresAt: '2026-01-16T00:12:00Z',
        } })
      })
      await page.getByLabel('Usuario').fill('operator')
      await page.getByLabel('Contraseña').fill('test')
      await page.getByRole('button', { name: 'Ingresar' }).click()
      await result.waitFor()
      assert.ok(requests.some(url => url.pathname === machinePath))
      assert.equal(requests.findLast(url => url.pathname === previousSeries)?.href, original.href)
    }
  })
}

test('sign-out in another tab removes the active machine and its reading panel', { timeout: 15_000 }, async context => {
  const page = await openPage(context)
  const other = await page.context().newPage()
  await openDetail(page)
  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
  await page.getByRole('dialog').waitFor()
  await other.goto(baseUrl + '/#/maquinas')
  await other.getByRole('button', { name: 'Cerrar sesión' }).click()
  await other.getByText('La sesión se cerró.', { exact: true }).waitFor()
  await page.getByRole('heading', { name: 'Ingresar' }).waitFor()
  await assertDetailHidden(page)
  assert.equal(await page.getByRole('dialog').count(), 0)
})

test('a revoked session stays inaccessible in both tabs after the background tab resumes', async context => {
  const page = await openPage(context)
  const workspace = page.context()
  await page.clock.install({ time: new Date(current.value.asOf) })
  const other = await workspace.newPage()
  let revoked = false
  let restores = 0
  const reads: string[] = []
  await workspace.route('**/api/v1/auth/session', route => revoked
    ? route.fulfill({ status: 403 })
    : route.fulfill({ json: {
        identity: 'browser-workspace', accountIdentity: 'operator', serverTime: current.value.asOf,
        expiresAt: '2026-01-15T12:12:00Z', absoluteExpiresAt: '2026-01-15T12:12:00Z',
        rememberUntil: '2026-02-01T12:11:00Z',
      } }))
  await workspace.route('**/api/v1/auth/session/restore', route => {
    restores++
    return route.fulfill({ status: 403 })
  })
  for (const tab of [page, other]) {
    await openDetail(tab)
    await tab.getByRole('region', { name: 'Últimas lecturas' }).waitFor()
    await tab.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
    await tab.getByRole('dialog').waitFor()
    await setHidden(tab, true)
  }
  revoked = true
  workspace.on('request', request => {
    if (new URL(request.url()).pathname.startsWith(machinePath)) reads.push(request.url())
  })
  await page.clock.fastForward(61_000)
  for (const tab of [page, other]) {
    await tab.getByText('Sesión en pausa').waitFor()
    await assertDetailHidden(tab)
    assert.equal(await tab.getByRole('dialog').count(), 0)
    await tab.bringToFront()
    await setHidden(tab, false)
    await tab.getByText('Acceso denegado', { exact: true }).waitFor()
    await assertDetailHidden(tab)
  }
  await page.clock.fastForward(301_000)
  assert.equal(restores, 0)
  assert.deepEqual(reads, [])
})

test('remember me is opt-in and a manual deadline gives five minutes of notice', async context => {
  const page = await openPage(context)
  await page.clock.install({ time: new Date(current.value.asOf) })
  let login: unknown
  let restores = 0
  let expired = false
  await page.route('**/api/v1/auth/**', async route => {
    const request = route.request()
    const path = new URL(request.url()).pathname
    if (path.endsWith('/csrf')) return route.fulfill({ json: { token: 'context' } })
    if (path.endsWith('/restore')) {
      restores++
      return route.fulfill({ status: 401 })
    }
    if (request.method() === 'POST' && path.endsWith('/session')) {
      login = request.postDataJSON()
      return route.fulfill({ status: 204 })
    }
    if (!login || expired) return route.fulfill({ status: 401 })
    return route.fulfill({ json: {
      identity: 'login', accountIdentity: 'account', serverTime: current.value.asOf,
      expiresAt: '2026-01-15T12:17:00Z', absoluteExpiresAt: '2026-01-15T13:00:00Z',
      rememberUntil: '2026-01-15T12:17:00Z',
    } })
  })
  await page.goto(baseUrl)
  const checkbox = page.getByRole('checkbox', { name: /Recordarme/ })
  assert.equal(await checkbox.isChecked(), false)
  await page.getByLabel('Usuario').fill('operator')
  await page.getByLabel('Contraseña').fill('test')
  await checkbox.check()
  await page.getByRole('button', { name: 'Ingresar' }).click()
  await page.getByRole('link', { name: 'Ver máquina 000123' }).waitFor()
  assert.deepEqual(login, { identifier: 'operator', password: 'test', rememberMe: true })
  const warning = page.getByText(/Tu sesión vence/)
  assert.equal(await warning.count(), 0)
  await page.clock.fastForward(61_000)
  await warning.waitFor()
  expired = true
  await page.clock.fastForward(300_000)
  await page.getByText('La sesión venció. Vuelve a ingresar.').waitFor()
  assert.equal(restores, 1)
  assert.equal(await checkbox.isChecked(), false)
})

test('passive observation renews access, interactions coalesce and background tabs stop', async context => {
  const page = await openPage(context)
  await page.clock.install({ time: new Date(current.value.asOf) })
  let renewals = 0
  await page.route('**/auth/session/activity', async route => {
    assert.equal(route.request().method(), 'POST')
    assert.equal(await route.request().headerValue('X-CSRF-TOKEN'), 'logout-test-token')
    renewals++
    return route.fulfill({ json: {
      identity: 'browser-workspace', accountIdentity: 'operator', serverTime: current.value.asOf,
      expiresAt: '2026-01-15T16:11:00Z', absoluteExpiresAt: '2026-01-16T00:11:00Z', rememberUntil: null,
    } })
  })
  await page.goto(baseUrl + '/#/maquinas')
  await page.getByRole('link', { name: 'Ver máquina 000123' }).waitFor()
  const passive = page.waitForResponse('**/auth/session/activity')
  await page.clock.fastForward(301_000)
  await (await passive).finished()
  await page.keyboard.press('Tab')
  await page.clock.fastForward(61_000)
  const active = page.waitForResponse('**/auth/session/activity')
  await page.keyboard.press('Tab')
  await (await active).finished()
  await page.keyboard.press('Tab')
  await page.evaluate(() => {
    Object.defineProperty(document, 'hasFocus', { configurable: true, value: () => false })
    window.dispatchEvent(new Event('blur'))
  })
  await page.clock.fastForward(301_000)
  await page.keyboard.press('Tab')
  await setHidden(page, true)
  await page.clock.fastForward(301_000)
  assert.equal(renewals, 2)
})

test('losing focus during the CSRF exchange prevents a background restore', async context => {
  const page = await openPage(context)
  const pending = Promise.withResolvers<void>()
  let restores = 0
  await page.route('**/auth/session', route => route.fulfill({ status: 401 }))
  await page.route('**/auth/csrf', async route => {
    await pending.promise
    await route.fulfill({ json: { token: 'context' } })
  })
  await page.route('**/auth/session/restore', route => {
    restores++
    return route.fulfill({ status: 401 })
  })
  const csrf = page.waitForRequest('**/auth/csrf')
  await page.goto(baseUrl)
  await csrf
  await setHidden(page, true)
  pending.resolve()
  await page.getByText('Sesión en pausa').waitFor()
  assert.equal(restores, 0)
  await setHidden(page, false)
  await page.getByRole('heading', { name: 'Ingresar' }).waitFor()
  assert.equal(restores, 1)
})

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

async function expandMeasurements(page: Page) {
  const show = page.getByRole('button', { name: /^Mostrar mediciones/ })
  await show.waitFor()
  assert.equal(await page.getByRole('table').count(), 0)
  await show.click()
  await page.getByRole('table').waitFor()
}

const explorer = 'g[aria-label^="Explorar muestras"]'

for (const width of [360, 768, 1366]) {
  test('session selection, endpoint sample and return from history at ' + width, async context => {
    const page = await openPage(context, width === 360)
    await page.setViewportSize({ width, height: 820 })
    await openDetail(page)
    const selector = page.getByRole('combobox', { name: 'Elegir sesión' })
    await selector.click()
    await page.getByRole('option', { name: /Finalizada/ }).click()
    await page.getByText('Resumen histórico').waitFor()
    assert.equal(await page.getByText(/Nueva sesión de trabajo|Sesión finalizada/).count(), 0)
    assert.equal(await page.getByText(/Medición hace|Vigencia desconocida|^Vigente$|Desactualizada/).count(), 0)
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
      await tip.locator('time[datetime="' + previous.value.session.endedAt + '"]').waitFor()
      const text = await tip.innerText()
      assert.match(text, /15\/01\/2026.*09:03:00/)
      assert.match(text, /Válida/)
      assert.doesNotMatch(text, /Antigüedad|8 min/)
      assert.doesNotMatch(text, /Fuente|rpm-a|Configuración|cfg-a|Recepción|09:03:02/)
      await page.mouse.move(0, 0)
      await tip.waitFor({ state: 'hidden' })
      await zero.click()
      await page.getByRole('dialog').waitFor()
      await page.keyboard.press('Escape')
      await rpm.locator(explorer + ':focus').waitFor()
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
    assert.equal(await zero.getAttribute('data-record-id'), previousHistory.value.items[0].recordId)
    if (width === 360) await zero.tap()
    else await zero.click()
    const panel = page.getByRole('dialog')
    await panel.getByText('Contexto del registro').click()
    await panel.getByText('rpm-a', { exact: true }).waitFor()
    const chartDetails = await panel.innerText()
    assert.doesNotMatch(chartDetails, /Antigüedad/)
    assert.match(chartDetails, /Recepción/)
    await page.keyboard.press('Escape')
    await rpm.locator(explorer + ':focus').waitFor()
    await expandMeasurements(page)
    const row = page.getByRole('row').filter({ hasText: '0 rpm' })
    const trigger = row.getByRole('button')
    if (width === 360) await row.tap({ position: { x: 12, y: 22 } })
    else await trigger.press('Enter')
    await panel.locator('time[datetime="' + previous.value.session.endedAt + '"]').waitFor()
    await panel.getByText('Contexto del registro').click()
    await panel.getByText('cfg-a', { exact: true }).waitFor()
    assert.equal(await panel.innerText(), chartDetails)
    await page.keyboard.press('Escape')
    await row.locator('button:focus').waitFor()
    assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true)
    await page.getByRole('link', { name: 'Volver al resumen' }).click()
    await rpm.getByText('Sin mediciones en este período.').waitFor()
    await page.getByRole('button', { name: 'Restablecer', exact: true }).click()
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
  assert.ok(original, 'Expected the original chart before the refresh')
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

test('live zoom and detail follow the same record after insertion at the same instant', async context => {
  const { page, chart } = await openLiveSummary(context)
  const asOf = '2026-01-15T12:11:03Z'
  const sample = latestExample.value.items[0].measurement
  const late = {
    ...sample, recordId: '00000000-0000-4000-8000-000000000009', value: 900,
    receivedAt: '2026-01-15T12:11:02Z', context: { ...sample.context, sourceId: 'rpm-late' },
  }
  await page.route(url => url.pathname.startsWith(sessionsPath), route => {
    const { pathname, searchParams } = new URL(route.request().url())
    if (pathname === sessionsPath + '/latest') return route.fulfill({ json: { ...current.value, asOf } })
    if (searchParams.get('asOf') !== asOf) return route.fulfill({ status: 400 })
    if (pathname === sessionsPath) return route.fulfill({ json: { ...sessions.value, asOf } })
    if (pathname === latestPath) return route.fulfill({ json: { ...latestExample.value, asOf } })
    const items = searchParams.get('definitionId') === sample.definitionId
      ? [late, sample] : [latestExample.value.items[1].measurement]
    return route.fulfill({ json: { asOf, items, total: items.length, size: 100, page: 1 } })
  })
  const full = await chartWindow(chart)
  await chart.getByRole('button', { name: 'Ampliar' }).press('Enter')
  const zoom = await chartWindow(chart)
  assert.ok(zoom.to - zoom.from < full.to - full.from)
  const other = page.getByRole('figure', { name: 'Tendencia de Temperatura del refrigerante' })
  assert.deepEqual(await chartWindow(other), full)
  await other.getByRole('button', { name: 'Ampliar' }).press('Enter')
  await other.getByRole('button', { name: 'Ampliar' }).press('Enter')
  const coolantZoom = await chartWindow(other)
  assert.notDeepEqual(coolantZoom, zoom)
  await chart.locator(explorer).press('Enter')
  const panel = page.getByRole('dialog')
  await panel.getByText('Contexto del registro').click()
  await page.clock.runFor(3_000)
  await chart.locator('.recharts-dot[data-record-id="' + late.recordId + '"]').waitFor()
  assert.deepEqual(await chartWindow(chart), zoom)
  await panel.getByText(sample.context.sourceId, { exact: true }).waitFor()
  await panel.getByText('2 min 3 s', { exact: true }).waitFor()
  await page.keyboard.press('Escape')
  await panel.waitFor({ state: 'hidden' })
  assert.deepEqual(await chartWindow(other), coolantZoom)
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
    await page.getByText(label, { exact: true }).waitFor()
    assert.equal(await page.getByText('Sesión finalizada', { exact: true }).count(), state === 'FINISHED' ? 1 : 0)
    assert.equal(await page.getByText('Nueva sesión de trabajo', { exact: true }).count(), 0)
    const live = state === 'IN_PROGRESS'
    if (live) await panel.getByText(age, { exact: true }).waitFor()
    else assert.equal(await panel.getByText('Antigüedad').count(), 0)
    if (state === 'FINISHED') assert.equal(await page.getByText(/Medición hace/).count(), 0)
    else await page.getByText('Medición hace ' + age + ' ·').first().waitFor()
    assert.equal(await page.getByText('Vigencia desconocida', { exact: true }).count(), live ? 1 : 0)
    assert.equal(await page.getByText('Desactualizada', { exact: true }).count(), live ? 1 : 0)
    assert.equal(await chart.locator('.recharts-dot').count(), 1)
  }
  const notice = page.locator('[role="status"]').filter({ hasText: 'Sesión finalizada' })
  await notice.getByText(/10:11:06/).waitFor()
  await panel.getByRole('button', { name: /Cerrar/ }).first().click()
  await page.clock.runFor(6_000)
  assert.ok(await notice.isVisible())
  await page.clock.runFor(3_000)
  assert.equal(await notice.count(), 0)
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
    const notice = page.getByRole('status').filter({ hasText: 'Nueva sesión de trabajo' })
    await notice.getByText(/09:12:00/).waitFor()
    assert.ok(await notice.evaluate(element => getComputedStyle(element).position === 'fixed' &&
      getComputedStyle(element).pointerEvents === 'none'))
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

test('invalid samples and their focus ring use amber and stay distinct from valid dots', async context => {
  const page = await openPage(context)
  const sample = latestExample.value.items[0].measurement
  const items = [{ ...sample, quality: 'INVALID', value: null, occurredAt: '2026-01-15T12:06:00Z',
    recordId: '00000000-0000-4000-8000-000000000009' }, sample]
  await page.route(url => url.pathname.endsWith('/measurements/history') &&
    url.searchParams.get('definitionId') === sample.definitionId, route =>
    route.fulfill({ json: { asOf: current.value.asOf, items, total: items.length, size: 100, page: 1 } }))
  await openDetail(page)
  const chart = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  const cross = chart.locator('path[data-record-id]')
  const stroke = await cross.evaluate(node => getComputedStyle(node).stroke)
  assert.equal(stroke, 'rgb(161, 98, 7)')
  assert.notEqual(stroke, await chart.locator('.recharts-dot').evaluate(node => getComputedStyle(node).fill))
  await cross.hover()
  assert.equal(await chart.locator('[data-guide] + circle').evaluate(node => getComputedStyle(node).stroke), stroke)
})

async function openWithOverlaps(context: TestContext, width: number, freezeRefresh = false) {
  const page = await openPage(context, width !== 1366)
  if (freezeRefresh) {
    // Isolate user-triggered requests from the independent three-second live refresh.
    await page.clock.install({ time: new Date(current.value.asOf) })
  }
  await page.setViewportSize({ width, height: 800 })
  const sample = latestExample.value.items[0].measurement
  const first = {
    ...sample, recordId: '00000000-0000-4000-8000-000000000009', value: 890,
    occurredAt: '2026-01-15T12:06:00Z', receivedAt: '2026-01-15T12:06:05Z',
  }
  const last = {
    ...sample, recordId: '00000000-0000-4000-8000-000000000011',
    context: { ...sample.context, sourceId: 'rpm-second' },
  }
  const items = [first, sample, last]
  await page.route(url => url.pathname.endsWith('/measurements/history') &&
    url.searchParams.get('definitionId') === sample.definitionId, route =>
    route.fulfill({ json: { asOf: current.value.asOf, items, total: items.length, size: 100, page: 1 } }))
  await openDetail(page)
  const chart = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  await chart.locator('.recharts-dot').nth(2).waitFor()
  const plot = chart.locator('rect[data-plot]')
  await plot.scrollIntoViewIfNeeded()
  const box = await plot.boundingBox()
  assert.ok(box)
  const tip = (reading: typeof sample) => chart.locator('[role="tooltip"][data-record-id="' + reading.recordId + '"]')
  return { page, chart, first, sample, last, box, tip }
}

test('a click moving across dense readings opens the highlighted record at release', async context => {
  const page = await openPage(context)
  await page.setViewportSize({ width: 1366, height: 820 })
  const sample = latestExample.value.items[0].measurement
  const second = { ...sample, recordId: '00000000-0000-4000-8000-000000000011', occurredAt: '2026-01-15T12:09:02Z' }
  await page.route(url => url.pathname.endsWith('/measurements/history') &&
    url.searchParams.get('definitionId') === sample.definitionId, route =>
    route.fulfill({ json: { asOf: current.value.asOf, items: [sample, second], total: 2, size: 100, page: 1 } }))
  await openDetail(page)
  const chart = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  const dots = chart.locator('.recharts-dot')
  await dots.first().scrollIntoViewIfNeeded()
  const a = await dots.first().boundingBox()
  const b = await dots.last().boundingBox()
  assert.ok(a && b && b.x > a.x && b.x - a.x < 5)
  await page.mouse.move(a.x + a.width / 2, a.y + a.height / 2)
  await page.mouse.down()
  await page.mouse.move(b.x + b.width / 2, b.y + b.height / 2)
  await chart.locator('[role="tooltip"][data-record-id="' + second.recordId + '"]').waitFor()
  await page.mouse.up()
  await page.getByRole('dialog').locator('time[datetime="' + second.occurredAt + '"]').waitFor()
})

test('a transient error retains the published variable, chart and table until retry', async context => {
  const page = await openPage(context)
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
  await expandMeasurements(page)
  const pending = Promise.withResolvers<void>()
  await page.route(url => url.pathname === previousSeries, async route => {
    await pending.promise
    await route.fulfill({ status: 500 })
  }, { times: 1 })
  await page.getByRole('combobox', { name: 'Variable' }).click()
  await page.getByRole('option', { name: 'Temperatura del refrigerante' }).click()
  await page.getByRole('button', { name: 'Consultar', exact: true }).click()
  const rpm = page.getByRole('figure', { name: 'Tendencia de RPM del motor' })
  await page.getByText('Cargando mediciones…').waitFor()
  assert.ok(await rpm.isVisible())
  pending.resolve()
  await page.getByText('Se conserva la consulta anterior.').waitFor()
  assert.ok(await rpm.isVisible())
  assert.ok(await page.getByRole('row').filter({ hasText: '0 rpm' }).isVisible())
  await page.getByRole('button', { name: 'Reintentar' }).click()
  await page.getByRole('heading', { name: /Temperatura del refrigerante/ }).waitFor()
  assert.equal(await rpm.count(), 0)
})

test('hover reaches the X axis and click or keyboard opens the highlighted record', async context => {
  const { page, chart, first, sample, last, box, tip } = await openWithOverlaps(context, 1366)
  const group = chart.locator(explorer)
  const dots = chart.locator('.recharts-dot')
  await dots.first().hover()
  await tip(first).waitFor()
  const dot = await dots.last().boundingBox()
  assert.ok(dot)
  const x = dot.x + dot.width / 2
  const y = box.y + box.height - 4
  await page.mouse.move(x, y)
  await tip(sample).waitFor()
  const guide = chart.locator('line[data-guide]')
  assert.equal(await guide.getAttribute('x1'), await guide.getAttribute('x2'))
  assert.equal(await guide.getAttribute('x1'), await dots.last().getAttribute('cx'))
  await page.mouse.click(x, y)
  const panel = page.getByRole('dialog')
  await panel.getByText('Contexto del registro').click()
  await panel.getByText(sample.context.sourceId, { exact: true }).waitFor()
  await page.keyboard.press('Escape')
  await chart.locator(explorer + ':focus').waitFor()
  await page.mouse.move(0, 0)
  await group.press('Escape')
  await group.press('ArrowRight')
  await tip(first).waitFor()
  await group.press('ArrowRight')
  await tip(sample).waitFor()
  await group.press('ArrowRight')
  await tip(last).waitFor()
  await group.press('Enter')
  await panel.getByText('Contexto del registro').click()
  await panel.getByText(last.context.sourceId, { exact: true }).waitFor()
  await page.keyboard.press('Escape')
  await chart.locator(explorer + ':focus').waitFor()
  await group.press('ArrowLeft')
  await chart.getByRole('tooltip').waitFor()
  await group.press('Escape')
  await chart.getByRole('tooltip').waitFor({ state: 'hidden' })
})

async function touchGesture(page: Page, box: { x: number; y: number; width: number; height: number },
  start: number[], end: number[]) {
  const session = await page.context().newCDPSession(page)
  const points = (positions: number[]) => positions.map((position, id) => ({
    id, x: box.x + box.width * position, y: box.y + box.height / 2,
  }))
  try {
    await session.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: points(start) })
    await session.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: points(end) })
    await session.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] })
  } finally {
    await session.detach()
  }
}

test('swipe and tactile controls separate overlapping readings, while tap opens directly', async context => {
  const { page, chart, first, sample, last, box, tip } = await openWithOverlaps(context, 360)
  await touchGesture(page, box, [0.67], [0.17])
  await tip(first).waitFor()
  const panel = page.getByRole('dialog')
  assert.equal(await panel.count(), 0)
  const next = chart.getByRole('button', { name: 'Muestra siguiente' })
  const control = await next.boundingBox()
  assert.ok(control)
  await touchGesture(page, control, [0.2], [0.8])
  assert.ok(await tip(first).isVisible())
  await next.tap()
  await tip(sample).waitFor()
  await next.tap()
  await tip(last).waitFor()
  await chart.getByRole('button', { name: 'Muestra anterior' }).tap()
  await tip(sample).waitFor()
  await next.tap()
  await chart.getByRole('button', { name: 'Ver detalle' }).tap()
  await panel.getByText('Contexto del registro').tap()
  await panel.getByText('rpm-second', { exact: true }).waitFor()
  await panel.getByRole('button', { name: 'Cerrar' }).tap()
  await chart.locator('button:focus').filter({ hasText: 'Ver detalle' }).waitFor()
  await chart.locator('.recharts-dot').first().tap()
  await panel.locator('time[datetime="' + first.occurredAt + '"]').waitFor()
})

async function chartWindow(chart: Locator) {
  const from = Number(await chart.getAttribute('data-from'))
  const to = Number(await chart.getAttribute('data-to'))
  assert.ok(from > 0 && to > from)
  return { from, to }
}

test('hybrid pinch, drag and buttons zoom independently without opening a sheet', async context => {
  const { page, chart, box } = await openWithOverlaps(context, 768, true)
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now() + 500)))
  const other = page.getByRole('figure', { name: 'Tendencia de Temperatura del refrigerante' })
  const full = await chartWindow(chart)
  const queries: string[] = []
  page.on('request', request => {
    if (request.url().includes('/measurements/history')) queries.push(request.url())
  })
  const reset = chart.getByRole('button', { name: 'Restablecer zoom' })
  async function verifyZoom() {
    const zoom = await chartWindow(chart)
    assert.ok(zoom.from > full.from && zoom.to < full.to)
    assert.deepEqual(await chartWindow(other), full)
    assert.equal(await page.getByRole('dialog').count(), 0)
    return zoom.to - zoom.from
  }
  await touchGesture(page, box, [0.35, 0.65], [0.2, 0.8])
  await verifyZoom()
  await reset.tap()
  assert.deepEqual(await chartWindow(other), full)

  const plot = chart.locator('rect[data-plot]')
  await plot.scrollIntoViewIfNeeded()
  const area = await plot.boundingBox()
  assert.ok(area)
  const y = area.y + area.height / 2
  await page.mouse.move(area.x + area.width * 0.2, y)
  await page.mouse.down()
  await page.mouse.move(area.x + area.width * 0.8, y, { steps: 5 })
  await page.mouse.up()
  const dragged = await verifyZoom()
  await chart.getByRole('button', { name: 'Ampliar' }).press('Enter')
  const narrower = await verifyZoom()
  assert.ok(narrower < dragged)
  const rpmZoom = await chartWindow(chart)
  await other.getByRole('button', { name: 'Ampliar' }).click()
  const coolantZoom = await chartWindow(other)
  assert.notDeepEqual(coolantZoom, full)
  assert.deepEqual(await chartWindow(chart), rpmZoom)
  await reset.click()
  assert.deepEqual(await chartWindow(chart), full)
  assert.deepEqual(await chartWindow(other), coolantZoom)
  await other.getByRole('button', { name: 'Reducir' }).click()
  assert.deepEqual(await chartWindow(other), full)
  assert.deepEqual(queries, [])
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
  await expandMeasurements(page)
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

async function activateWithoutJump(page: Page, button: Locator, ready: Locator) {
  await button.scrollIntoViewIfNeeded()
  await button.focus()
  const before = await page.evaluate(() => scrollY)
  assert.ok(before > 0)
  await button.press('Enter')
  await ready.waitFor()
  assert.ok(await button.evaluate(element => element === document.activeElement))
  assert.ok(Math.abs(await page.evaluate(() => scrollY) - before) <= 1)
}

test('one complete chart spans server and table pages until a new variable and interval are applied', async context => {
  const page = await openPage(context)
  await page.setViewportSize({ width: 360, height: 600 })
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
  await expandMeasurements(page)
  assert.equal(await page.locator('tbody tr').count(), 20)
  // StrictMode can abort the initial mount after the first request has reached the server.
  assert.deepEqual([...new Set(requests.map(query => query.get('page')))], ['1', '2'])
  const beforeEdit = requests.length
  assert.ok(requests.every(query => query.get('asOf') === current.value.asOf &&
    query.get('definitionId') === 'engine.rpm' && !query.has('from') && !query.has('to')))
  const zero = page.getByRole('row').filter({ hasText: '0 rpm' })
  await activateWithoutJump(page, page.getByRole('button', { name: 'Siguiente', exact: true }), zero)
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
  const response = page.waitForResponse(response => {
    const url = new URL(response.url())
    return url.pathname === previousSeries && url.searchParams.get('definitionId') === 'engine.coolant_temperature'
  })
  await activateWithoutJump(page, run, page.getByRole('row').filter({ hasText: '55 °C' }))
  assert.equal(await (await response).finished(), null)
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
    await expandMeasurements(page)
    await reading.waitFor()
    assert.equal(lastCut, cuts[index])
    if (!index) await all.click()
  }
  await page.goBack()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  await page.goBack()
  await expandMeasurements(page)
  await reading.waitFor()
  assert.equal(lastCut, cuts[0])
  await page.goForward()
  await row.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  await page.goBack()
  await expandMeasurements(page)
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

test('login centers below the header and stays scrollable on short screens', async context => {
  const page = await openPage(context)
  await page.route('**/auth/session', route => route.fulfill({ status: 401 }))
  await page.route('**/auth/csrf', route => route.fulfill({ json: { token: 'context' } }))
  await page.route('**/auth/session/restore', route => route.fulfill({ status: 401 }))
  await page.goto(baseUrl)
  await page.getByRole('heading', { name: 'Ingresar' }).waitFor()
  await page.evaluate(() => document.fonts.ready.then(() => true))
  for (const [width, height] of [[1258, 624], [1366, 900], [768, 800], [360, 740], [740, 360]]) {
    await page.setViewportSize({ width, height })
    const form = (await page.locator('main section').boundingBox())!
    const header = (await page.getByRole('banner').boundingBox())!
    assert.ok(Math.abs(width - form.width - 2 * form.x) < 2)
    assert.ok(form.y >= header.height)
    if (form.height + header.height + 32 <= height) {
      assert.ok(Math.abs(form.y - header.height - (height - form.y - form.height)) < 2)
    } else {
      await page.getByRole('button', { name: 'Ingresar' }).scrollIntoViewIfNeeded()
      assert.ok(await page.evaluate(() => window.scrollY > 0))
    }
  }
})

test('machine and history navigation use compact vertical spacing', async context => {
  const page = await openPage(context)
  for (const path of ['', '/historico', '/historico/' + previous.value.session.workSessionId]) {
    await page.goto(baseUrl + '/#/maquinas/000123' + path)
    const heading = path === '' ? 'Chasis 000123' : path.endsWith('historico') ? 'Histórico de sesiones' : 'Mediciones de la sesión'
    await page.getByRole('heading', { name: heading, exact: true }).waitFor()
    const gaps = await page.getByRole('navigation', { name: 'Ubicación' }).evaluate(nav => {
      const bar = nav.getBoundingClientRect()
      return [bar.top - document.querySelector('header')!.getBoundingClientRect().bottom,
        nav.nextElementSibling!.getBoundingClientRect().top - bar.bottom]
    })
    assert.deepEqual(gaps, [16, 12])
  }
})

test('machine list and session details group their headings above the next section', async context => {
  const page = await openPage(context)
  for (const path of ['/maquinas', '/maquinas/000123/historico/' + previous.value.session.workSessionId]) {
    await page.goto(baseUrl + '/#' + path)
    const list = path === '/maquinas'
    const subtitle = list ? page.getByText('Selecciona una máquina para consultar su ficha.')
      : page.getByRole('heading', { name: 'Chasis 000123' })
    const next = list ? page.getByRole('link', { name: 'Ver máquina 000123' }) : page.getByRole('combobox', { name: 'Variable' })
    await next.waitFor()
    for (const width of [360, 768, 1366]) {
      await page.setViewportSize({ width, height: 800 })
      const title = (await page.getByRole('heading', { level: 1 }).boundingBox())!
      const description = (await subtitle.boundingBox())!
      assert.equal(description.y - title.y - title.height, 8)
      const sectionGap = await page.locator('h1').evaluate(heading => {
        const group = heading.parentElement!
        return group.nextElementSibling!.getBoundingClientRect().top - group.getBoundingClientRect().bottom
      })
      assert.equal(sectionGap, 24)
    }
  }
})
