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
      if (url.searchParams.get('asOf') !== current.value.asOf) return route.fulfill({ status: 400 })
      if (path === sessionsPath) return route.fulfill({ json: sessions.value })
      if (path === previousPath) return route.fulfill({ json: previous.value })
      if (path.endsWith('/measurements/latest')) return route.fulfill({ json: prior ? previousReadings.value : summary })
      const items = (prior ? previousHistory.value.items : summary.items.map(item => item.measurement)).filter(item => {
        const from = url.searchParams.get('from')
        const to = url.searchParams.get('to')
        return item.definitionId === url.searchParams.get('definitionId') && (!from || !to ||
          (Date.parse(item.occurredAt) >= Date.parse(from) && Date.parse(item.occurredAt) < Date.parse(to)))
      })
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
    const page = await openPage(context)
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
    await page.getByRole('link', { name: 'Volver al resumen' }).click()
    await page.getByRole('button', { name: 'Restablecer' }).click()
    await zero.waitFor()
    await page.getByRole('button', { name: 'Volver a la actual' }).click()
    await page.getByText('En curso', { exact: true }).waitFor()
    assert.equal(await page.getByText('Resumen histórico').count(), 0)
  })
}

test('direct history and selector open the list first, with full-session selection', async context => {
  const page = await openPage(context)
  await page.goto(baseUrl + '/#/maquinas/000123/historico')
  await page.getByRole('button', { name: /Finalizada.*Ver en la ficha/ }).click()
  await page.getByText('Resumen histórico').waitFor()
  await page.getByRole('combobox', { name: 'Elegir sesión' }).click()
  await page.getByRole('option', { name: 'Ver todas las sesiones' }).click()
  await page.getByRole('heading', { name: 'Histórico de sesiones' }).waitFor()
})

test('denial on a later page removes the open sheet and survives navigation after a parallel failure', async context => {
  const page = await openPage(context)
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
  await openDetail(page)
  await second.promise
  await page.getByRole('button', { name: 'Ver detalle de RPM del motor' }).click()
  await page.getByRole('dialog').waitFor()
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
