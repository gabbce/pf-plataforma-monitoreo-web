import assert from 'node:assert/strict'
import { writeFile } from 'node:fs/promises'
import { join } from 'node:path'

import { chromium } from 'playwright'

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
  await signal('stale')
  const recovered = await waitForStatus('Vigente')
  assert.ok(recovered.every((stamp, i) => stamp > stalled[i]))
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
