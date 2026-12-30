import assert from 'node:assert/strict'
import { mkdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'

import type { Page } from 'playwright'

// Only the connected, disposable P1 scenarios opt in. Keep images out of the
// repository until their contents and visual presentation have been reviewed.
export async function capture(page: Page, name: string, fullPage = true) {
  const directory = process.env.PFC_P1_CAPTURE_DIR
  if (!directory) return
  const inputs = page.locator('input[type=password], #identifier')
  assert.equal(await inputs.count(), name === 'ingreso' ? 2 : 0)
  for (const input of await inputs.all()) assert.equal(await input.inputValue() === '', true)
  assert.equal(await page.getByText('tecnico-ejemplo', { exact: false }).count(), 0)
  await page.evaluate(async () => {
    await document.fonts.ready
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))
  })
  const image = await page.screenshot({ fullPage, animations: 'disabled', caret: 'hide' })
  await mkdir(directory, { recursive: true })
  await writeFile(join(directory, name + '-' + page.viewportSize()!.width + '.png'), image, { flag: 'wx' })
}
