import { expect, test } from '@playwright/test'

test('补齐后两店同名商品与跨日退款的调查证据', async ({page}) => {
  await page.goto('/')
  await page.getByLabel('账号').fill('viewer')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button',{name:'登录'}).click()
  await page.getByRole('button',{name:'甲企业'}).click()
  await expect(page.locator('.summary')).toBeVisible()
  await page.getByRole('button',{name:'选择已发布时段'}).click()
  const windows = page.getByRole('dialog')
  await windows.getByRole('button',{name:'查全部日期'}).click()
  await windows.getByRole('button',{name:/focus.*2026-12-08.*18:00–20:00/}).click()
  await expect(page.locator('.summary')).toContainText('北京时间 · focus')
  await expect(page.getByText('可比门店 2/2')).toBeVisible()

  const ready = page.waitForResponse(r => r.url().endsWith('/answer') && r.status()===200)
  await page.getByRole('button',{name:'解释这次变化'}).click()
  const {facts,id,trace} = await (await ready).json()
  expect(trace.status).toBe('complete')
  expect(trace.requests).toBe(4)
  const url = '/api/companies/a0000000-0000-0000-0000-000000000001/inquiries/'+id
  const {scope} = await page.evaluate(async path => (await fetch(path)).json(),url)
  for (const [i,store] of scope.locations.entries()) {
    const position = i+1
    const prefix = 'breakdown.'+position+'.'
    const rice = Object.entries(facts).find(([k,f])=>k.startsWith(prefix) && f.label.includes('招牌饭'))
    expect(rice[1].value).toBe(store.code==='A' ? '-200.00' : '200.00')
    expect(trace.refs).toContain(rice[0])
    expect(store.current.amounts.refund).toBe(store.baseline.amounts.refund)
    const report = await page.evaluate(async path => (await fetch(path)).json(),
      url+'/evidence/transactions?position='+position)
    expect(report.facts.some(f=>f.key==='stock_gap')).toBeTruthy()
    if (store.code==='A') {
      expect(report.facts[0].value).toContain('2026-12-08 退款，原支付 2026-12-07')
    } else {
      expect(report.facts[0].value).toBe('0 笔')
    }
  }
})
