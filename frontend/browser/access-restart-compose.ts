import assert from 'node:assert/strict'
import { mkdir } from 'node:fs/promises'
import { join } from 'node:path'

import { chromium, type Page } from 'playwright'

const [, , base, folder] = process.argv
const password = process.env.PFC_DEMO_TECHNICIAN_PASSWORD
delete process.env.PFC_DEMO_TECHNICIAN_PASSWORD
assert.ok(password && folder && /^http:\/\/127\.0\.0\.1:\d+$/.test(base))

// Closing a persistent context shuts down Chromium. Each launch reuses only
// the profile on disk, without exporting cookies or injecting browser state.
async function visit(profile: string, check: (page: Page) => Promise<void>) {
  const context = await chromium.launchPersistentContext(profile, { channel: 'chromium' })
  try {
    const page = context.pages()[0]
    page.setDefaultTimeout(15_000)
    await page.bringToFront()
    await check(page)
  } finally {
    await context.close()
  }
}

async function reopen(profile: string, remembered: boolean) {
  await visit(profile, async page => {
    const responses: number[] = []
    page.on('response', response => {
      const path = new URL(response.url()).pathname
      if (path === '/api/v1/auth/session/restore') responses.push(response.status())
    })
    await page.goto(base)
    if (remembered) {
      await page.getByRole('link', { name: /Ver máquina.*000123/ }).click()
      await page.getByRole('region', { name: 'Sesión de trabajo' }).getByText('Finalizada', { exact: true }).waitFor()
      assert.deepEqual(responses, [200])
      await page.getByRole('button', { name: 'Cerrar sesión' }).click()
      await page.getByText('La sesión se cerró.').waitFor()
    } else {
      await page.getByLabel('Usuario', { exact: true }).waitFor()
      assert.deepEqual(responses, [401])
      assert.equal(await page.getByRole('link', { name: /Ver máquina/ }).count(), 0)
    }
  })
}

for (const remember of [false, true]) {
  const profile = join(folder, remember ? 'remembered' : 'session-only')
  await mkdir(profile, { mode: 0o700 })
  await visit(profile, async page => {
    await page.goto(base)
    const checkbox = page.getByRole('checkbox', { name: /Recordarme/ })
    assert.equal(await checkbox.isChecked(), false)
    if (remember) await checkbox.check()
    await page.getByLabel('Usuario', { exact: true }).fill('tecnico-ejemplo')
    await page.getByLabel('Contraseña', { exact: true }).fill(password).catch(() => {
      throw new Error('Unable to fill password')
    })
    await page.getByRole('button', { name: 'Ingresar' }).click()
    await page.getByRole('link', { name: /Ver máquina.*000123/ }).waitFor()
  })
  await reopen(profile, remember)
  if (remember) await reopen(profile, false)
}
