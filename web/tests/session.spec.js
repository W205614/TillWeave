import { expect, test } from '@playwright/test'

for (const width of [1440, 1024, 768, 390, 360]) {
  test(`会话与门店范围 ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: width === 1440 ? 900 : 844 })
    await page.goto('/')
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
    await page.screenshot({ path: `test-results/login-${width}.png` })
    await page.getByLabel('账号').fill('viewer')
    await page.getByLabel('密码').fill('wrong')
    await page.getByRole('button', { name: '登录' }).click()
    await expect(page.getByRole('alert')).toContainText('账号或密码')
    await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
    await page.getByRole('button', { name: '登录' }).click()
    await page.getByRole('button', { name: '甲企业' }).click()
    await expect(page.getByText('B 店', { exact: true })).toBeVisible()
    await expect(page.getByText('C 店', { exact: true })).toHaveCount(0)
    await page.screenshot({ path: `test-results/stores-${width}.png` })
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await page.getByRole('button', { name: '切换企业' }).click()
    await page.getByRole('button', { name: '乙企业' }).click()
    await expect(page.getByText('A 店', { exact: true })).toBeVisible()
    await expect(page.getByText('B 店', { exact: true })).toHaveCount(0)
    await page.getByRole('button', { name: '退出登录' }).click()
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
    await page.reload()
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
  })
}
