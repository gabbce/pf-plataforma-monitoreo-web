import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

import { chromium, type Page } from 'playwright'
import { capture } from './capture.ts'

type Stored = {
  context: { sourceId: string }
  original: {
    workSessionId: string
    recordId: string
    definitionId: string
    occurredAt: string
    payload: { value: string; unit: string }
    appliedConfigVersion: string
  }
  receivedAt: string
}

const [, , base, fixture] = process.argv
const password = process.env.PFC_DEMO_TECHNICIAN_PASSWORD
delete process.env.PFC_DEMO_TECHNICIAN_PASSWORD
assert.ok(password && fixture && /^http:\/\/127\.0\.0\.1:\d+$/.test(base))
type Reference = { sessionId: string; records: Stored[]; singleSession?: boolean }
const { sessionId, records, singleSession = false }: Reference = JSON.parse(await readFile(fixture, 'utf8'))
assert.equal(records.length, 120)
assert.ok(records.every(row => row.original.workSessionId === sessionId))

function series(id: string, name: string) {
  const rows = records.filter(row => row.original.definitionId === id)
  assert.equal(rows.length, 60)
  return { id, name, rows }
}

type Series = ReturnType<typeof series>
const rpm = series('engine.rpm', 'RPM del motor')
const coolant = series('engine.coolant_temperature', 'Temperatura del refrigerante')
const historyPath = '/api/v1/machines/000123/work-sessions/' + sessionId + '/measurements/history'
const decimal = new Intl.NumberFormat('es-AR')
const clock = new Intl.DateTimeFormat('es-AR', {
  timeZone: 'America/Argentina/Buenos_Aires', hourCycle: 'h23',
  day: '2-digit', month: '2-digit', year: 'numeric', hour: '2-digit', minute: '2-digit', second: '2-digit',
})

function time(instant: string) {
  return { instant, label: clock.format(Date.parse(instant)).replace(',', '') }
}

function points(page: Page, name: string) {
  return page.getByRole('figure', { name: 'Tendencia de ' + name }).locator('.recharts-dot')
}

async function checkChart(page: Page, { name, rows }: Series) {
  const dots = points(page, name)
  await dots.nth(rows.length - 1).waitFor()
  assert.deepEqual(await dots.evaluateAll(nodes => nodes.map(node => node.getAttribute('data-record-id'))),
    rows.map(row => row.original.recordId))
}

async function checkPanel(page: Page, name: string, { original, receivedAt, context }: Stored) {
  const panel = page.getByRole('dialog')
  await panel.getByRole('heading', { name, exact: true }).waitFor()
  await panel.getByText(decimal.format(Number(original.payload.value)), { exact: true }).waitFor()
  await panel.getByText(original.payload.unit, { exact: true }).waitFor()
  await panel.getByText('Válida', { exact: true }).waitFor()
  if (!singleSession && page.viewportSize()?.width === 360) await capture(page, 'detalle', false)
  assert.deepEqual(await panel.locator('time').evaluateAll(times => times.map(node => ({
    instant: node.getAttribute('datetime'), label: node.textContent?.replace(',', ''),
  }))), [time(original.occurredAt), time(receivedAt)])
  await panel.getByText('Contexto del registro').click()
  await panel.getByText(context.sourceId, { exact: true }).waitFor()
  await panel.getByText(original.appliedConfigVersion, { exact: true }).waitFor()
  await page.keyboard.press('Escape')
  await panel.waitFor({ state: 'hidden' })
}

async function checkPages(page: Page, variable: Series) {
  const { name, rows } = variable
  const table = page.locator('tbody tr')
  for (const [index, sample] of [0, 30, 59].entries()) {
    if (index) await page.getByRole('button', { name: 'Siguiente', exact: true }).click()
    await page.getByText('Página ' + (index + 1) + ' de 3', { exact: true }).waitFor()
    await checkChart(page, variable)
    const visible = await table.evaluateAll(items => items.map(item => {
      const stamp = item.querySelector('time')!
      return { instant: stamp.dateTime, label: stamp.innerText.replace(',', ''),
        cells: Array.from(item.querySelectorAll('td:nth-child(2) span'), node => node.textContent) }
    }))
    const pageRows = rows.slice(index * 20, index * 20 + 20)
    assert.deepEqual(visible, pageRows.map(({ original }) => ({
      ...time(original.occurredAt),
      cells: [decimal.format(Number(original.payload.value)) + ' ' + original.payload.unit, 'Válida'],
    })))
    for (const [offset, row] of pageRows.entries()) {
      if (!singleSession && row !== rows[sample]) continue
      await table.nth(offset).getByRole('button').click()
      await checkPanel(page, name, row)
    }
    const dot = points(page, name).nth(sample)
    await dot.hover()
    const tip = page.getByRole('tooltip')
    await tip.locator('time[datetime="' + rows[sample].original.occurredAt + '"]').waitFor()
    assert.equal(await tip.getAttribute('data-record-id'), rows[sample].original.recordId)
    await dot.click()
    await checkPanel(page, name, rows[sample])
  }
}

async function run(page: Page) {
  page.setDefaultTimeout(15_000)
  await page.goto(base)
  await page.getByLabel('Usuario', { exact: true }).waitFor()
  if (!singleSession) await capture(page, 'ingreso')
  await page.getByLabel('Usuario', { exact: true }).fill('tecnico-ejemplo')
  await page.getByLabel('Contraseña', { exact: true }).fill(password!).catch(() => {
    throw new Error('Unable to fill password')
  })
  await page.getByRole('button', { name: 'Ingresar' }).click()
  const machine = page.getByRole('link', { name: /Ver máquina.*000123/ })
  await machine.waitFor()
  if (!singleSession) await capture(page, 'maquinas')
  await machine.click()
  if (singleSession) {
    await page.getByRole('region', { name: 'Sesión de trabajo' }).getByText('Finalizada', { exact: true }).waitFor()
  } else {
    await page.getByText('Sin mediciones en esta sesión.').waitFor()
    assert.equal(await page.locator('.recharts-dot').count(), 0)
    await page.getByRole('combobox', { name: 'Elegir sesión' }).click()
    await page.getByRole('option', { name: /Finalizada/ }).click()
    await page.getByText('Resumen histórico').waitFor()
  }
  for (const variable of [rpm, coolant]) await checkChart(page, variable)
  if (!singleSession) await capture(page, 'ficha')

  await page.getByRole('link', { name: 'Ver historial' }).click()
  if (!singleSession) {
    await page.getByRole('link', { name: /Finalizada.*Ver sesión/ }).waitFor()
    await capture(page, 'sesiones')
  }
  const consult = page.getByRole('button', { name: 'Consultar', exact: true })
  const from = page.getByLabel('Desde', { exact: true })
  const to = page.getByLabel(/^Hasta/)
  for (const day of ['2026-01-14', '2026-01-15']) {
    await from.fill(day)
    await to.fill(day)
    await consult.click()
    if (day.endsWith('14')) await page.getByText('No hay sesiones que coincidan con estas fechas.').waitFor()
  }
  const finished = page.getByRole('link', { name: /Finalizada.*Ver sesión/ })
  const historyCuts = new Set<string | null>()
  page.on('request', request => {
    const url = new URL(request.url())
    if (url.pathname === historyPath) historyCuts.add(url.searchParams.get('asOf'))
  })
  const initial = page.waitForResponse(response => new URL(response.url()).pathname === historyPath)
  await finished.click()
  const cut = new URL((await initial).url()).searchParams.get('asOf')
  assert.ok(cut)
  await checkChart(page, rpm)
  await page.getByRole('button', { name: /^Mostrar mediciones/ }).click()
  await checkPages(page, rpm)
  if (singleSession) {
    await page.getByRole('combobox', { name: 'Variable' }).click()
    await page.getByRole('option', { name: coolant.name }).click()
    await consult.click()
    await checkPages(page, coolant)
    assert.deepEqual([...historyCuts], [cut])
    return { sessionId, cut, measurements: records.length }
  }

  // One signed-in user, warm page. Measure from the actual click through a paint opportunity
  // with the new series and its first table page present. Exclude fixture comparisons.
  const samplesMs: number[] = []
  for (const variable of [coolant, rpm, coolant, rpm, coolant]) {
    await page.getByRole('combobox', { name: 'Variable' }).click()
    await page.getByRole('option', { name: variable.name }).click()
    await page.getByText(/Cambios pendientes/).waitFor()
    const response = page.waitForResponse(response => {
      const url = new URL(response.url())
      return url.pathname === historyPath && url.searchParams.get('definitionId') === variable.id
    })
    await consult.evaluate(button => button.addEventListener('click', () => performance.mark('consult'), { once: true }))
    await consult.click()
    const result = await response
    assert.equal(result.status(), 200)
    assert.equal(new URL(result.url()).searchParams.get('asOf'), cut)
    await page.waitForFunction(({ last, unit }) => {
      const dots = document.querySelectorAll('.recharts-dot')
      const rows = document.querySelectorAll('tbody tr')
      return dots.length === 60 && dots[59].getAttribute('data-record-id') === last &&
        rows.length === 20 && rows[0].querySelector('td:nth-child(2) span')?.textContent?.endsWith(' ' + unit)
    }, { last: variable.rows[59].original.recordId, unit: variable.rows[0].original.payload.unit })
    samplesMs.push(await page.evaluate(() => new Promise<number>(resolve => {
      requestAnimationFrame(() => requestAnimationFrame(() => {
        resolve(Math.round(performance.measure('consultation', 'consult').duration))
      }))
    })))
    await checkChart(page, variable)
  }
  await checkPages(page, coolant)

  await page.getByRole('combobox', { name: 'Período' }).click()
  await page.getByRole('option', { name: 'Intervalo personalizado' }).click()
  await from.fill('2026-01-15T08:59')
  await consult.click()
  await page.getByText('El intervalo empieza antes de la sesión.').waitFor()
  await from.fill('2026-01-15T09:10')
  await to.fill('2026-01-15T10:01')
  await consult.click()
  await page.getByText('El intervalo supera el límite de la sesión.').waitFor()
  await to.fill('2026-01-15T09:30')
  await checkChart(page, coolant)
  await consult.click()
  await page.getByText(/fin exclusivo/).waitFor()
  const filtered = { ...coolant, rows: coolant.rows.slice(10, 30) }
  await checkChart(page, filtered)
  await capture(page, 'intervalo')
  assert.deepEqual(await page.locator('tbody time').evaluateAll(times => times.map(node => node.getAttribute('datetime'))),
    filtered.rows.map(row => row.original.occurredAt))
  assert.equal(await page.getByRole('navigation', { name: 'Paginación de registros' }).count(), 0)
  for (const width of [768, 360]) {
    await page.setViewportSize({ width, height: 820 })
    await checkChart(page, filtered)
    await page.waitForFunction(() => document.documentElement.scrollWidth <= innerWidth)
    await capture(page, 'historico')
    await points(page, coolant.name).nth(10).tap()
    await checkPanel(page, coolant.name, filtered.rows[10])
  }
  await page.getByRole('link', { name: 'Todas las sesiones' }).click()
  await finished.waitFor()
  assert.equal(await from.inputValue(), '2026-01-15')
  assert.equal(await to.inputValue(), '2026-01-15')

  const sorted = samplesMs.toSorted((a, b) => a - b)
  return { samplesMs, medianMs: sorted[2], maxMs: sorted[4], provisionalTargetMs: 2000 }
}

const browser = await chromium.launch()
try {
  const page = await browser.newPage({ viewport: { width: 1366, height: 820 }, hasTouch: true })
  console.log(JSON.stringify(await run(page)))
} catch (error) {
  // The Compose runner collects a short diagnostic from failing subprocesses.
  if (error instanceof Error) console.error('ERROR', error.message.split('\n').slice(0, 5).join(' '))
  throw error
} finally {
  await browser.close()
}
