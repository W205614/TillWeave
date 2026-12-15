import { execFileSync } from 'node:child_process'
import { expect, test } from '@playwright/test'

async function enterSource(page, source='focus') {
  await page.goto('/')
  await page.getByLabel('账号').fill('viewer')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button',{name:'登录'}).click()
  await page.getByRole('button',{name:'甲企业'}).click()
  await expect(page.locator('.summary')).toBeVisible()
  await page.getByRole('button',{name:'选择已发布时段'}).click()
  const windows = page.getByRole('dialog')
  await windows.getByRole('button',{name:'查全部日期'}).click()
  await windows.getByRole('button',{name:new RegExp(source+'.*2026-12-08.*18:00–20:00')}).click()
  await expect(page.locator('.summary')).toContainText('北京时间 · '+source)
  return windows
}

test('补齐后两店同名商品与跨日退款的调查证据', async ({page}) => {
  test.setTimeout(60000)
  const windows = await enterSource(page)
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

    const link = page.getByRole('button',{name:new RegExp(store.code+' 店.*招牌饭')})
    await expect(link).toContainText(rice[1].value)
    await link.click()
    const proof = page.locator('.proof')
    await expect(proof).toContainText(store.current.version)
    await expect(proof).toContainText(store.baseline.version)
    await expect(proof).not.toContainText(scope.locations[1-i].current.version)
    const open = proof.getByRole('button',{name:'查看对应明细'})
    await open.evaluate(node=>node.scrollIntoView({block:'center'}))
    const y = await page.evaluate(()=>window.scrollY)
    await open.click()
    const details = page.getByRole('dialog')
    await expect(details).toContainText(store.code+' 店 · 门店分析')
    await expect(details.locator('.product[aria-pressed=true]')).toContainText('RICE')
    await details.getByRole('button',{name:'返回调查'}).click()
    await expect(proof).toBeVisible()
    expect(await page.evaluate(()=>window.scrollY)).toBe(y)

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

  await page.getByRole('button',{name:/合计.*净销售变化/}).click()
  await expect(page.locator('.proof .trend')).toBeVisible()

  for (const shop of ['A','B']) {
    await page.getByRole('button',{name:shop+' 店',exact:true}).click()
    const store = page.getByRole('dialog').first()
    await store.getByRole('button',{name:'核对我的判断'}).click()
    const response = page.waitForResponse(r => r.url().endsWith('/answer') && r.status()===200)
    await store.getByRole('button',{name:'退款和原支付在同一天吗？'}).click()
    const {trace} = await (await response).json()
    expect(trace.status).toBe('complete')
    expect(trace.tools[0]).toEqual({tool:'transactions',position:0})
    await expect(store.locator('.answer')).not.toContainText('缺货影响')
    if (shop==='A') {
      await expect(store.locator('.answer')).toContainText('2026-12-08 退款，原支付 2026-12-07')
      await expect(store.locator('.answer')).toContainText('按退款成功时间核对原交易和退款记录')
      const prior = store.getByRole('button',{name:/上周全店退款成功日/})
      await expect(prior).toContainText('2026-12-01 退款，原支付 2026-12-01')
      await prior.click()
      await store.getByRole('button',{name:'查看对应明细'}).click()
      const drawer = page.getByRole('dialog').last()
      await expect(drawer.getByRole('button',{name:'上周',exact:true})).toHaveAttribute('aria-pressed','true')
      await drawer.getByRole('button',{name:'返回调查'}).click()
    } else {
      await expect(store.locator('.answer')).toContainText('两期均无成功退款，无需比对原支付日')
      await expect(store.locator('.answer')).not.toContainText('下一步')
      await expect(store.getByRole('button',{name:/本期全店成功退款/})).toContainText('0 笔')
      await store.getByRole('button',{name:'继续追问'}).click()
      await store.getByRole('button',{name:'缺货前就开始掉了吗？'}).click()
      await expect(store.locator('.answer')).toContainText('回答未通过证据校验')
    }
    await store.getByRole('button',{name:'返回总览'}).click()
  }

  await page.getByRole('button',{name:'选择已发布时段'}).click()
  await windows.getByRole('button',{name:/demo.*2026-12-08.*18:00–20:00/}).click()
  await expect(page.locator('.summary')).toContainText('北京时间 · demo')
  await page.getByRole('button',{name:'A 店',exact:true}).click()
  const original = page.locator('dialog').first()
  await original.getByRole('button',{name:'查看 18:30 至 18:40 的商品行'}).click()
  await original.getByRole('button',{name:'解释这次变化'}).click()
  await original.getByRole('button',{name:/RICE.*18:30–18:40/}).click()
  const open = original.locator('.proof').getByRole('button',{name:'查看对应明细'})
  await open.click()
  const detail = page.locator('dialog').last()
  await expect(detail.locator('.records')).toContainText('18:30–18:40')
  await expect(detail.locator('.records')).toContainText('此范围没有关联记录')
  await detail.getByRole('button',{name:'上周',exact:true}).click()
  await expect(detail.locator('.records details')).toHaveCount(10)
  await detail.getByRole('button',{name:'返回调查'}).click()
  await original.getByRole('button',{name:/退款成功日.*2026-12-07/}).click()
  await open.click()
  await expect(detail.getByRole('button',{name:'全店退款'})).toHaveAttribute('aria-pressed','true')
  await detail.getByRole('button',{name:'返回调查'}).click()
  await original.getByRole('button',{name:'继续追问'}).click()
  await original.getByRole('button',{name:'采取措施后有变化吗？'}).click()
  await original.getByRole('button',{name:/措施生效时点/}).click()
  await expect(original.locator('.proof .review')).toContainText('原证据')
})

test('补齐后整店支付不变且退款增加，优先核实退款并保留模型原建议', async ({page}) => {
  await enterSource(page,'refund')
  await page.getByRole('button',{name:'A 店',exact:true}).click()
  const store = page.getByRole('dialog').first()
  await store.getByRole('button',{name:'核对我的判断'}).click()
  const response = page.waitForResponse(r => r.url().endsWith('/answer') && r.status()===200)
  await store.getByRole('button',{name:'全是缺货造成的吗？'}).click()
  const {trace,nextCheck} = await (await response).json()
  expect(trace.check).toBe('stock_log')
  expect(nextCheck).toBe('refund_records')
  await expect(store.locator('.answer')).toContainText('按退款成功时间核对原交易和退款记录')
  await expect(store.locator('.answer')).toContainText('无法据此确认缺货影响')
  await expect(store.locator('.answer')).not.toContainText('对照库存变动')
})

test('补齐后调查执行前和请求在途的取消互斥', async ({page}) => {
  await enterSource(page)

  async function cancel() {
    const response = page.waitForResponse(r=>r.url().endsWith('/answer/cancel'))
    await page.getByRole('button',{name:'取消调查'}).click()
    expect((await response).status()).toBe(204)
    await expect(page.getByText(/取消已受理/)).toBeVisible()
  }

  // Hold the actual submission until the cancellation transaction commits.
  const gate = Promise.withResolvers()
  await page.route('**/inquiries/*/answer',async route=>{
    await gate.promise
    await route.continue()
  },{times:1})
  const sent = page.waitForRequest(r=>r.url().endsWith('/answer'))
  const ask = page.getByRole('button',{name:'解释这次变化'})
  await ask.click()
  await sent
  await cancel()
  gate.resolve()
  const answer = page.locator('.answer')
  await expect(answer).toContainText('已取消调查')
  await expect(answer).toContainText('模型请求 0 次')

  // Hold the first provider response. No subsequent step should start.
  const control = (...args) => execFileSync('docker',['exec',process.env.TW_TEST_AGENT,...args],{encoding:'utf8'})
  control('touch','/tmp/hold')
  await ask.click()
  await expect.poll(()=>control('sh','-c','if test -f /tmp/started; then echo ready; fi')).toContain('ready')
  await cancel()
  control('touch','/tmp/resume')
  await expect(answer).toContainText('已取消调查')
  await expect(answer).toContainText('模型请求 1 次')
})
