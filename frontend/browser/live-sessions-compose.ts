import assert from 'node:assert/strict'
import { writeFile } from 'node:fs/promises'
import { join } from 'node:path'

import { chromium } from 'playwright'
import { capture } from './capture.ts'

const [, , base, folder] = process.argv
const password = process.env.PFC_DEMO_TECHNICIAN_PASSWORD
delete process.env.PFC_DEMO_TECHNICIAN_PASSWORD
assert.ok(password && folder && /^http:\/\/127\.0\.0\.1:\d+$/.test(base))

const browser = await chromium.launch()
try {
  const context = await browser.newContext({ viewport: { width: 1366, height: 820 } })
  context.setDefaultTimeout(90_000)
  const page = await context.newPage()
  await page.goto(base)
  await page.getByLabel('Usuario', { exact: true }).fill('tecnico-ejemplo')
  await page.getByLabel('Contraseña', { exact: true }).fill(password).catch(() => {
    throw new Error('Unable to fill password')
  })
  await page.getByRole('button', { name: 'Ingresar' }).click()
  await page.getByRole('link', { name: /Ver máquina.*000123/ }).click()
  await page.getByText('Sin mediciones en esta sesión.').waitFor()

  const pinned = await context.newPage()
  await pinned.goto(page.url())
  await pinned.getByRole('combobox', { name: 'Elegir sesión' }).click()
  await pinned.getByRole('option', { name: /Finalizada/ }).click()
  await pinned.getByText('Resumen histórico').waitFor()
  const points = pinned.locator('.recharts-dot')
  await points.nth(119).waitFor()
  const plotted = () => points.evaluateAll(nodes => nodes.map(node => node.getAttribute('data-record-id')))
  const original = await plotted()

  const history = await context.newPage()
  await history.goto(page.url())
  await history.getByRole('link', { name: 'Ver historial' }).click()
  await history.getByRole('link', { name: /Finalizada.*Ver sesión/ }).click()
  const variable = history.getByRole('combobox', { name: 'Variable' })
  await variable.click()
  await history.getByRole('option', { name: 'Temperatura del refrigerante' }).click()
  await history.getByRole('combobox', { name: 'Período' }).click()
  await history.getByRole('option', { name: 'Intervalo personalizado' }).click()
  const from = history.getByLabel('Desde', { exact: true })
  const to = history.getByLabel(/^Hasta/)
  await from.fill('2026-01-15T09:10')
  await to.fill('2026-01-15T09:30')
  await history.getByRole('button', { name: 'Consultar', exact: true }).click()
  await history.getByText(/fin exclusivo/).waitFor()
  const filtered = history.getByRole('figure', { name: /Temperatura del refrigerante/ }).locator('.recharts-dot')
  await filtered.nth(19).waitFor()
  const selection = () => filtered.evaluateAll(nodes => nodes.map(node => node.getAttribute('data-record-id')))
  const selected = await selection()
  assert.equal(selected.length, 20)
  let historyRequests = 0
  history.on('request', request => {
    if (new URL(request.url()).pathname.endsWith('/measurements/history')) historyRequests++
  })
  await page.bringToFront()

  const summary = page.getByRole('region', { name: 'Últimas lecturas' })
  const readings = summary.locator('p time')
  const timestamps = () => readings.evaluateAll(nodes => nodes.map(node => Date.parse(node.getAttribute('datetime')!)))
  const signal = (name: string) => writeFile(join(folder, name), '')
  let reloads = 0
  page.on('load', () => { reloads++ })
  await signal('ready')
  await pinned.getByText('Comenzó una nueva sesión de trabajo.').waitFor()
  await pinned.getByRole('button', { name: 'Ver sesión actual' }).waitFor()
  assert.deepEqual(await plotted(), original)
  await pinned.close()

  async function waitForStatus(label: string) {
    await summary.getByText(label, { exact: true }).nth(1).waitFor()
    assert.equal(await summary.getByText('Válida', { exact: true }).count(), 2)
    assert.equal(await summary.getByText(/^Medición hace/).count(), 2)
    const instants = await timestamps()
    assert.equal(instants.length, 2)
    return instants
  }

  const first = await waitForStatus('Vigente')
  await page.locator('.recharts-dot').nth(3).waitFor()
  await signal('fresh')
  const stalled = await waitForStatus('Desactualizada')
  assert.ok(stalled.every((stamp, i) => stamp >= first[i]))
  // Age must continue to advance for the very same samples while the sender is offline.
  const ages = summary.getByText(/^Medición hace/)
  const seconds = (label: string) => {
    const age = label.split('·')[0]
    return Number(age.match(/(\d+) min/)?.[1] ?? 0) * 60 + Number(age.match(/(\d+) s/)?.[1] ?? 0)
  }
  const prior = await ages.allTextContents()
  for (const text of new Set(prior)) await summary.getByText(text, { exact: true }).first().waitFor({ state: 'hidden' })
  assert.deepEqual(await timestamps(), stalled)
  const later = await ages.allTextContents()
  assert.equal(later.length, 2)
  assert.ok(later.every((text, i) => seconds(text) > seconds(prior[i])))
  await capture(page, 'sin-enlace', false)
  await signal('stale')
  const recovered = await waitForStatus('Vigente')
  assert.ok(recovered.every((stamp, i) => stamp > stalled[i]))
  assert.match(await variable.innerText(), /Temperatura del refrigerante/)
  assert.equal(await from.inputValue(), '2026-01-15T09:10')
  assert.equal(await to.inputValue(), '2026-01-15T09:30')
  assert.deepEqual(await selection(), selected)
  assert.equal(historyRequests, 0)
  await history.close()
  await signal('recovered')
  await page.getByText('Sin mediciones en esta sesión.').waitFor()
  await page.getByRole('combobox', { name: 'Elegir sesión' }).click()
  await page.getByRole('option', { name: /Finalizada/ }).first().click()
  await summary.getByText('Resumen histórico').waitFor()
  assert.equal(await summary.getByText(/^Medición hace|^Vigente$|^Desactualizada$/).count(), 0)
  assert.equal(await readings.count(), 2)
  await signal('finished')
  await page.getByText('Acceso denegado', { exact: true }).waitFor()
  assert.equal(await summary.count(), 0)
  assert.equal(await page.locator('.recharts-dot').count(), 0)
  assert.equal(reloads, 0)
} finally {
  await browser.close()
}
