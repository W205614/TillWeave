import { expect, test } from '@playwright/test'

async function enter(page, username) {
  await page.goto('/')
  await page.getByLabel('账号').fill(username)
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button',{name:'登录'}).click()
  await page.getByRole('button',{name:'甲企业'}).click()
}

async function publish(ops, day, revision, sku) {
  const batch = 'refresh-'+day
  const start = '2026-12-'+day+'T18:10:15+08:00'
  const end = '2026-12-'+day+'T19:45:15+08:00'
  const manifest = {store:'B',source:'refresh',batch,revision,start,end,deadline:end,files:[
    {file:'payment-1.csv',rows:1,amount_fen:2000},
    {file:'line-1.csv',rows:1,amount_fen:2000},
    {file:'refund-1.csv',rows:0,amount_fen:0}
  ]}
  const csv = (name,content) => ({name,mimeType:'text/csv',buffer:Buffer.from(content)})
  await ops.getByLabel('选择清单和分片').setInputFiles([
    {name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(manifest))},
    csv('payment-1.csv',`order_id,payment_id,paid_at,amount_fen\n${batch},${batch},${start},2000`),
    csv('line-1.csv',`order_id,line_id,sku,quantity,amount_fen\n${batch},1,${sku},1,2000`),
    csv('refund-1.csv','order_id,refund_id,refunded_at,amount_fen')
  ])
  await ops.getByRole('button',{name:'提交导入'}).click()
  const last = ops.locator('article').first()
  await expect(last).toContainText(batch+' · 修订 '+revision,{timeout:12000})
  await expect(last).toContainText('发布完成',{timeout:12000})
}

test('补齐后补传冲突保留调查范围，不自动重发，商品消失后回到整店',async ({page,browser})=>{
  test.setTimeout(90000)
  const ops = await browser.newPage()
  await enter(ops,'uploader')
  await publish(ops,'01',1,'OTHER')
  await publish(ops,'08',1,'RICE')
  await page.setViewportSize({width:390,height:844})
  await enter(page,'viewer')
  await expect(page.locator('.summary')).toBeVisible()
  const form = page.locator('.controls')
  await page.getByRole('button',{name:'筛选',exact:true}).click()
  await form.getByLabel('来源').fill('refresh')
  await form.getByLabel('营业日').fill('2026-12-08')
  await form.getByLabel('门店').selectOption({label:'B 店'})
  await form.getByLabel('开始').fill('18:10:15')
  await form.getByLabel('结束').fill('19:45:15')
  await form.getByRole('button',{name:'查询'}).click()
  await expect(page.locator('.summary')).toContainText('北京时间 · refresh')
  // Unsaved filters must not change the scope recovered from the applied report.
  await page.getByRole('button',{name:'筛选',exact:true}).click()
  await form.getByLabel('来源').fill('demo')
  await form.getByLabel('门店').selectOption({label:'A 店'})
  await page.getByRole('button',{name:'B 店',exact:true}).click()
  const dialog = page.getByRole('dialog')
  const card = dialog.locator('.inquiry')
  await dialog.locator('.product').filter({hasText:'RICE'}).click()
  await expect(card).toContainText('RICE · 全时段')
  await dialog.getByLabel('局部起点').fill('18:10:15')
  await dialog.getByLabel('局部终点').fill('18:35:30')
  await dialog.getByRole('button',{name:'查看所选区间'}).click()
  const selection = 'RICE · 18:10:15–18:35:30'
  await expect(card).toContainText(selection)
  const posts = []
  page.on('request',r=>{
    if (r.method()==='POST' && r.url().includes('/inquiries')) posts.push(r.postDataJSON())
  })
  const ask = card.getByRole('button',{name:'解释这次变化'})
  const refresh = card.getByRole('button',{name:'刷新调查范围'})
  await ask.click()
  await expect(card.locator('.citation').first()).toBeVisible()
  await publish(ops,'08',2,'RICE')
  await card.locator('.citation').first().click()
  await expect(card.getByRole('alert')).toContainText('可能计费')
  await expect(card.locator('.answer')).toHaveCount(0)
  await expect(ask).toHaveCount(0)
  await expect(refresh).toBeInViewport()
  expect(await dialog.evaluate(el=>el.scrollWidth<=el.clientWidth)).toBeTruthy()
  await page.screenshot({path:'test-results/inquiry-conflict-390.png'})
  await refresh.click()
  await expect(card).toContainText(selection)
  await expect(ask).toBeVisible()
  await expect(dialog).toContainText('2026-12-08 对比 2026-12-01 · 18:10:15–19:45:15 · 北京时间 · refresh')
  await expect(page.locator('.entry')).toHaveCount(1)
  expect(posts).toHaveLength(2)
  await page.screenshot({path:'test-results/inquiry-refreshed-390.png'})
  await ask.click()
  await expect(card.locator('.citation').first()).toBeVisible()
  expect(posts[2].trace).not.toBe(posts[0].trace)
  expect(posts[2].selection).toEqual({sku:'RICE',from:0,until:1515})
  expect(posts[2].store).toBe(posts[0].store)
  expect(posts[2].previous).toBeUndefined()
  await publish(ops,'08',3,'OTHER')
  await ask.click()
  const report = page.waitForResponse(r=>r.url().includes('/overview?'))
  await refresh.click()
  await expect(card).toContainText('B 店 · 整店')
  await expect(dialog).toContainText('已恢复整店调查')
  await expect(dialog.locator('.product')).toHaveCount(1)
  expect(posts).toHaveLength(5)
  await ops.close()

  // Evict the session's five saved snapshots while the user still has access.
  const query = (await report).url()
  for (let i=0;i<5;i++) expect((await page.request.get(query)).status()).toBe(200)
  const scope = page.waitForResponse(r=>r.url().endsWith('/scope'))
  await ask.click()
  expect((await scope).status()).toBe(200)
  await refresh.click()
  await expect(ask).toBeVisible()
  expect(posts).toHaveLength(6)

  const other = await page.context().newPage()
  await other.goto('/')
  await other.getByRole('button',{name:'乙企业'}).click()
  await expect(other.locator('.entry')).toContainText('¥140')
  await ask.click()
  await expect(page.getByRole('alert')).toContainText('权限或会话已变化')
  await expect(page.locator('.summary,.inquiry,.entry,dialog')).toHaveCount(0)
})
