import { expect, test } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { join } from 'node:path'

async function focusInquiry(page,dialog) {
  const card = dialog.locator('.inquiry')
  await dialog.locator('button.product').nth(1).click()
  await expect(card).toContainText('OTHER · 全时段')
  await expect(card.locator('.answer')).toHaveCount(0)
  await dialog.getByLabel('局部起点').fill('18:30:00')
  await dialog.getByLabel('局部终点').fill('19:10:00')
  await dialog.getByRole('button',{name:'查看所选区间'}).click()
  await expect(card).toContainText('OTHER · 18:30–19:10')
  const opened = page.waitForResponse(r=>r.url().endsWith('/inquiries') && r.status()===201)
  await card.getByRole('button',{name:'解释这次变化'}).click()
  const {scope,id} = await (await opened).json()
  expect(scope.selection).toEqual({sku:'OTHER',from:1800,until:4200})
  await expect(card.locator('.answer')).toContainText('未配置模型')
  const facts = await page.evaluate(async id => {
    const url = '/api/companies/a0000000-0000-0000-0000-000000000001/inquiries/'+id+'/evidence/transactions'
    return (await (await fetch(url)).json()).facts
  },id)
  expect(facts.filter(f=>f.segment)).toMatchObject([{sku:'OTHER',segment:{
    start:1800,end:4200,state:'未知',current:'34',baseline:'40',change:'-6'
  }}])
  await card.getByRole('button',{name:'继续追问'}).click()
  await card.getByRole('button',{name:'缺货前就开始掉了吗？'}).click()
  await expect(card.locator('.answer')).toContainText('缺货前就开始掉了吗')
  await dialog.getByRole('button',{name:'恢复整店调查'}).click()
  await expect(card).toContainText('整店')
  await expect(card.locator('.answer')).toHaveCount(0)
}

for (const width of [1440, 1024, 768, 390, 360]) {
  test(`会话与门店范围 ${width}`, async ({ page }) => {
    await page.setViewportSize({ width, height: width === 1440 ? 900 : 844 })
    await page.goto('/')
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
    await page.screenshot({ path: `test-results/login-${width}.png` })
    await page.getByLabel('账号').fill('viewer')
    // One negative login is sufficient across the shared per-address login budget.
    if (width===1440) {
      await page.getByLabel('密码').fill('wrong')
      await page.getByRole('button', { name: '登录' }).click()
      await expect(page.getByRole('alert')).toContainText('账号或密码')
    }
    await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
    await page.getByRole('button', { name: '登录' }).click()
    await page.getByRole('button', { name: '甲企业' }).click()
    await expect(page.locator('.entry').getByText('B 店', { exact: true })).toBeVisible()
    await expect(page.getByText('可比门店 1/2')).toBeVisible()
    await expect(page.locator('.net')).toContainText('−¥700')
    await expect(page.locator('.gap')).toContainText('订单仅到 1/2')
    await expect(page.locator('.legend')).toContainText('上周 ¥1,960')
    if ([390,1440].includes(width)) {
      const toggle = page.getByRole('button',{name:/跟进清单 · 经营告警 1 · 数据缺口 1/})
      await toggle.click()
      const cases = page.locator('.follow')
      await cases.getByLabel('按负责人筛选').selectOption('*')
      await cases.getByLabel('人工进度').selectOption('OPEN')
      await cases.getByLabel('下降金额下限（元）').fill('700.00')
      await expect(cases.locator('button.case')).toContainText('−¥700')
      await cases.getByLabel('下降金额下限（元）').fill('700.01')
      await expect(cases.locator('button.case')).toHaveCount(0)
      await expect(cases.locator('div.case')).toContainText('订单仅到 1/2')
      expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
      await toggle.click()
    }
    const alarm = page.getByRole('button',{name:'净销售下降 · 有效'})
    await expect(alarm).toHaveCount(1)
    await alarm.click()
    const history = page.getByRole('dialog')
    await expect(history).toContainText('本期 ¥1,260 · 上周 ¥1,960')
    await expect(history).toContainText('下降至少 20%')
    await history.getByText('核对版本').click()
    await expect(history).toContainText('初始规则')
    expect(await history.evaluate(el => el.scrollWidth <= el.clientWidth)).toBeTruthy()
    await history.getByRole('button',{name:'返回总览'}).click()
    const ready = page.waitForEvent('download')
    await page.getByRole('button', { name:'导出 CSV' }).click()
    const file = await ready
    expect(file.suggestedFilename()).toBe('TillWeave-2026-12-08.csv')
    const csv = await readFile(await file.path(), 'utf8')
    expect(csv).toContain('订单仅到 1/2')
    expect(csv).toContain('1/2,1400.00,140.00,1260.00')
    expect(csv).toContain(',-700.00,')
    expect(csv).not.toContain('C 店')
    if (width===1440) await file.saveAs('test-results/overview.csv')
    await expect(page.getByText('C 店', { exact: true })).toHaveCount(0)
    await page.screenshot({ path: `test-results/stores-${width}.png`, fullPage: true })
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await page.getByRole('button', { name: 'A 店', exact:true }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.locator('.slice').nth(1)).toContainText('-8')
    const shortage = dialog.locator('button.slice').nth(1)
    await expect(shortage).toContainText('18:30–19:10')
    await expect(shortage).toContainText('-14')
    await dialog.getByRole('button', { name:'查看 18:30 至 19:10 的商品行' }).click()
    await expect(shortage).toHaveAttribute('aria-pressed','true')
    await expect(dialog.getByText('此范围没有关联记录')).toBeVisible()
    await dialog.getByRole('button', { name:'上周', exact:true }).click()
    await expect(dialog.locator('details')).toHaveCount(14)
    expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth)).toBeTruthy()
    await dialog.evaluate(el => el.scrollTop=0)
    await page.screenshot({ path: `test-results/investigation-${width}.png` })
    await dialog.getByRole('button', { name:'全店退款' }).click()
    await dialog.getByRole('button', { name:'本期', exact:true }).click()
    await expect(dialog.locator('details')).toHaveCount(3)
    await dialog.locator('summary').last().click()
    await expect(dialog.getByText(/原支付 2026.12.7/)).toBeVisible()
    if ([1440,360].includes(width)) {
      await dialog.getByRole('button',{name:'核对我的判断'}).click()
      await dialog.getByRole('button',{name:'全是缺货造成的吗？'}).click()
      await expect(dialog.locator('.answer')).toContainText('未配置模型')
      await dialog.getByRole('button',{name:/净销售变化.*-700/}).click()
      await expect(dialog.locator('.proof')).toContainText('已核验')
      expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth)).toBeTruthy()
      await dialog.getByRole('button',{name:'继续追问'}).click()
      await dialog.getByRole('button',{name:'把退款影响扣掉，还差多少？'}).click()
      await expect(dialog.locator('.answer')).toContainText('把退款影响扣掉')
      await expect(dialog.locator('.answer')).toContainText('模型请求 0 次')
      await focusInquiry(page,dialog)
    }
    await dialog.getByRole('button', { name:'返回总览' }).click()
    await expect(dialog).toHaveCount(0)
    await page.getByRole('slider').press('Home')
    await expect(page.locator('.legend')).toContainText('18:00')
    if (width < 1024) await page.getByRole('button', { name: '筛选' }).click()
    await page.getByRole('combobox').selectOption({ label: 'B 店' })
    await page.getByRole('button', { name: '查询' }).click()
    await expect(page.getByText('可比门店 0/1')).toBeVisible()
    await page.getByRole('button',{name:'指标中心'}).click()
    await page.getByLabel('查找指标').fill('客单价')
    await page.getByRole('dialog').locator('summary').click()
    await expect(page.getByRole('dialog')).toContainText('分母为零时不计算')
    await page.keyboard.press('Escape')
    await expect(page.getByText('可比门店 0/1')).toBeVisible()
    await expect(page.locator('.net')).toHaveCount(0)
    await page.getByRole('button',{name:'核对数据缺口'}).click()
    await expect(page.locator('.answer')).toContainText('已停止归因')
    await expect(page.locator('.answer')).toContainText('订单仅到 1/2')
    await expect(page.locator('.answer')).toContainText('模型请求 0 次')
    await page.getByRole('button', { name: '切换企业' }).click()
    await page.getByRole('button', { name: '乙企业' }).click()
    await expect(page.locator('.entry').getByText('A 店', { exact: true })).toBeVisible()
    await expect(page.locator('.entry')).toContainText('¥140')
    await expect(page.locator('.answer')).toHaveCount(0)
    await expect(page.getByRole('button', { name:'导出 CSV' })).toHaveCount(0)
    await expect(page.getByText('B 店', { exact: true })).toHaveCount(0)
    await page.getByRole('button', { name: '退出登录' }).click()
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
    await page.reload()
    await expect(page.getByRole('heading', { name: '登录' })).toBeVisible()
  })
}

test('店长仅导出授权门店并保护公式型名称', async ({ page }) => {
  await page.goto('/')
  await page.getByLabel('账号').fill('exporter')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.getByRole('button', { name: '甲企业' }).click()
  const ready = page.waitForEvent('download')
  await page.getByRole('button', { name:'导出 CSV' }).click()
  const file = await ready
  const csv = await readFile(await file.path(), 'utf8')
  expect(csv).toContain('"C","\t=1+2"')
  expect(csv).not.toContain('A 店')
  expect(csv).not.toContain('B 店')
  await file.saveAs('test-results/manager.csv')
})

for (const width of [1440,390]) {
  test(`独立重算权与任务状态 ${width}`, async ({ page }) => {
    await page.setViewportSize({width,height:844})
    await page.goto('/')
    await page.getByLabel('账号').fill('operator')
    await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
    await page.getByRole('button', { name:'登录' }).click()
    await page.getByRole('button', { name:'甲企业' }).click()
    await expect(page.locator('article')).toHaveCount(2)
    await expect(page.locator('article').first()).toContainText('B 店')
    await expect(page.getByText('A 店')).toHaveCount(0)
    const queue = page.waitForResponse(r => r.url().includes('/recomputations/') && r.request().method()==='POST')
    await page.getByRole('button', { name:'重算', exact:true }).first().click()
    expect((await queue).status()).toBe(202)
    await expect(page.getByRole('button',{ name:'刷新' })).toBeEnabled()
    await expect(page.getByRole('status')).toContainText('重算完成',{timeout:12000})
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(width)
    await page.screenshot({ path:`test-results/recompute-${width}.png` })
  })
}

test('规则管理员可安排新版本并保留当前门槛', async ({ page }) => {
  await page.setViewportSize({width:390,height:844})
  await page.goto('/')
  await page.getByLabel('账号').fill('planner')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button',{name:'登录'}).click()
  await page.getByRole('button',{name:'甲企业'}).click()
  await expect(page.getByText('当前',{exact:true})).toBeVisible()
  await expect(page.getByText('窗口重算')).toHaveCount(0)
  await page.getByLabel('下降幅度下限').fill('15.58')
  await page.getByRole('button',{name:'保存生效安排'}).click()
  await expect(page.getByRole('status')).toContainText('已安排新规则')
  await page.getByRole('button',{name:'刷新规则'}).click()
  await expect(page.getByText(/下降 ≥ 15.58%/)).toContainText('待生效')
  await expect(page.getByText(/下降 ≥ 20%/)).toContainText('当前')
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
})

async function enter(page, user) {
  await page.goto('/')
  await page.getByLabel('账号').fill(user)
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button',{ name:'登录' }).click()
  await page.getByRole('button',{ name:'甲企业' }).click()
}

async function selectDinner(page) {
  await page.getByRole('button',{name:'选择已发布时段'}).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button',{name:'查全部日期'}).click()
  await dialog.getByRole('button',{name:/demo.*2026-12-08.*18:00–20:00/}).click()
  await expect(page.locator('.summary')).toContainText('北京时间 · demo')
}

async function correction(page) {
  await enter(page,'captain')
  await expect(page.locator('.summary')).toBeVisible()
  await page.getByLabel('来源').fill('correction')
  const next = page.waitForResponse(r => r.url().includes('overview?') && r.url().includes('source=correction'))
  await page.getByRole('button',{name:'查询',exact:true}).click()
  return (await (await next).json()).rows[0].alert
}

test('总部指派、店长并发核实和手机记录措施', async ({page,browser}) => {
  await enter(page,'dispatcher')
  await expect(page.getByRole('region',{name:'站内通知'})).toHaveCount(0)
  await selectDinner(page)
  await page.getByRole('button',{name:/净销售下降 · 有效/}).click()
  await page.getByRole('button',{name:'分派负责人'}).click()
  await page.getByRole('combobox',{name:'负责人',exact:true}).selectOption({label:'captain'})
  await page.getByLabel('处理期限').selectOption('SET')
  const deadline = page.getByLabel('截止时间（北京时间，须晚于当前时间）')
  await deadline.fill('2001-02-26T21:00')
  await page.getByRole('button',{name:'提交分派负责人'}).click()
  await expect(page.getByRole('alert')).toContainText('截止时间须晚于服务器当前时间')
  await deadline.fill('2099-02-26T21:00')
  await page.getByRole('button',{name:'提交分派负责人'}).click()
  await expect(page.getByText('负责人 captain',{exact:true})).toBeVisible()
  const mobile = await browser.newContext({viewport:{width:390,height:844}})
  const phone = await mobile.newPage()
  await enter(phone,'captain')
  const inbox = phone.getByRole('region',{name:'站内通知'})
  await expect(inbox).toContainText('1 未读')
  await inbox.getByRole('button',{name:/站内通知/}).click()
  await inbox.getByRole('button',{name:'标为已读'}).click()
  await expect(inbox).toContainText('0 未读')
  await inbox.getByRole('button',{name:'刷新通知'}).click()
  await expect(inbox.locator('.notice')).toHaveCount(1)
  await expect(inbox.getByText('已读',{exact:true})).toBeVisible()
  await inbox.getByRole('button',{name:/分派给我/}).click()
  await expect(phone.getByRole('dialog')).toContainText('负责人 captain')
  await expect(phone.getByRole('dialog')).toContainText('21:00:00')
  await phone.getByRole('button',{name:'返回总览'}).click()
  const tasks = phone.locator('.board')
  await tasks.getByRole('button',{name:'过去未结'}).click()
  await tasks.getByLabel('负责人账号').fill('captain')
  await tasks.getByRole('button',{name:'刷新任务'}).click()
  await expect(tasks.locator('.task')).toContainText('−¥700')
  await expect(tasks.locator('.task')).toContainText('21:00:00')
  await tasks.locator('.task').click()
  await expect(phone.getByRole('dialog')).toContainText('负责人 captain')
  await phone.getByRole('button',{name:'返回总览'}).click()
  await expect(tasks.getByLabel('负责人账号')).toHaveValue('captain')
  const stale = await mobile.newPage()
  await stale.goto('/')
  await stale.getByRole('button',{ name:'甲企业' }).click()
  for (const tab of [phone,stale]) {
    await selectDinner(tab)
    if (tab===phone) {
      await tab.getByRole('button',{name:'A 店',exact:true}).click()
      await tab.getByRole('button',{name:'查看并处理本次告警'}).click()
    } else await tab.getByRole('button',{name:/净销售下降 · 有效/}).click()
    await tab.getByRole('button',{name:'确认异常'}).click()
  }
  await stale.getByLabel('核实备注').fill('已向当班同事核对')
  await phone.getByRole('button',{name:'提交确认异常'}).click()
  await expect(phone.getByText('人工进度 · 已确认')).toBeVisible()
  await stale.getByRole('button',{name:'提交确认异常'}).click()
  await expect(stale.getByRole('alert')).toContainText('当前人工版本 #2')
  await expect(stale.getByRole('alert')).toContainText('已向当班同事核对')
  await expect(stale.getByRole('alert')).toContainText('负责人 captain')
  await expect(stale.getByRole('button',{name:'复制原输入'})).toBeVisible()
  await expect(stale.getByRole('button',{name:'提交确认异常'})).toHaveCount(0)
  await stale.close()
  await phone.getByRole('button',{name:'记录措施'}).click()
  await phone.getByLabel('处理措施').fill('晚高峰前核对招牌饭备货')
  await phone.getByLabel('生效时间（北京时间）').fill('2026-12-08T21:00')
  const dialog = phone.getByRole('dialog')
  expect(await dialog.evaluate(el => el.scrollWidth<=el.clientWidth)).toBeTruthy()
  await expect(phone.getByRole('button',{name:'提交记录措施'})).toBeInViewport({ratio:1})
  await phone.screenshot({path:'test-results/action-390.png'})
  await phone.getByRole('button',{name:'提交记录措施'}).click()
  await expect(phone.getByText('人工进度 · 已处理')).toBeVisible()
  await expect(phone.locator('.review')).toContainText('次日观察 · 等待发布')
  await expect(inbox.locator('.notice')).toHaveCount(0)
  await mobile.close()
  await page.reload()
  await page.getByRole('button',{ name:'甲企业' }).click()
  await selectDinner(page)
  await page.getByRole('button',{name:/净销售下降 · 有效 · 已处理/}).click()
  await expect(page.getByText('晚高峰前核对招牌饭备货')).toBeVisible()
  await page.getByRole('button',{name:'返回总览'}).click()
  await page.getByRole('button',{name:/跟进清单/}).click()
  await page.getByLabel('按负责人筛选').selectOption('captain')
  await page.locator('button.case').click()
  await expect(page.getByText('#2 确认异常 · captain')).toBeVisible()
})

test('更正前店长确认单独样例', async ({page}) => {
  const alert = await correction(page)
  expect(alert.revision).toBe(1)
  await page.getByRole('button',{name:/净销售下降 · 有效/}).click()
  await page.getByRole('button',{name:'确认异常'}).click()
  await page.getByLabel('核实备注（选填）').fill('待核对源端日结')
  await page.getByRole('button',{name:'提交确认异常'}).click()
  await expect(page.getByText('人工进度 · 已确认')).toBeVisible()
})

test('补齐后源端更正撤销告警且保留店长记录', async ({page}) => {
  const alert = await correction(page)
  await page.getByRole('button',{name:/净销售下降 · 已撤销 · 已确认/}).click()
  await expect(page.getByText('待核对源端日结')).toBeVisible()
  await expect(page.getByText('证据 #1 · 有效')).toBeVisible()
  await expect(page.getByText('证据 #2 · 已撤销')).toBeVisible()
  await expect(page.getByRole('button',{name:'记录措施'})).toHaveCount(0)
  const status = await page.evaluate(async id => {
    const {token} = await (await fetch('/api/csrf')).json()
    const {accountId} = await (await fetch('/api/session')).json()
    const body = {request:crypto.randomUUID(),evidence:1,version:1,operation:'RESOLVE',
      owner:accountId,note:'过期措施',effectiveAt:'2026-12-08T21:00:00+08:00'}
    return (await fetch('/api/companies/a0000000-0000-0000-0000-000000000001/declines/'+id+'/handling',{
      method:'POST',headers:{'X-CSRF-TOKEN':token,'Content-Type':'application/json'},body:JSON.stringify(body)
    })).status
  },alert.id)
  expect(status).toBe(409)
})

async function ordinaryStock(page,submit,last) {
  for (const [batch,when] of [['observation','18:30:00'],['opening','18:00:00']]) {
    const manifest = {store:'B',source:'demo',batch,revision:1,start:'2026-12-08T18:00:00+08:00',
      end:'2026-12-08T20:00:00+08:00',deadline:'2026-12-08T20:15:00+08:00',
      files:[{file:'inventory-1.csv',rows:1,amount_fen:null}]}
    await submit([
      {name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(manifest))},
      {name:'inventory-1.csv',mimeType:'text/csv',
        buffer:Buffer.from(`sku,changed_at,available\nOTHER,2026-12-08T${when}+08:00,0\n`)}
    ])
    await expect(last).toContainText(batch+' · 修订',{timeout:12000})
    await expect(last).toContainText('发布完成')
    const updated = page.waitForResponse(r=>r.url().includes('/overview?'))
    await page.locator('.controls').getByRole('button',{name:'查询'}).click()
    await updated
    await page.getByRole('button',{name:'B 店',exact:true}).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.locator('.stock')).toHaveText(['未知'])
    await expect(dialog.locator('.gap')).toContainText('无法判断连续缺货')
    await dialog.getByRole('button',{name:'库存时点'}).click()
    await expect(dialog.locator('.records summary').first()).toContainText(when)
    await expect(dialog.locator('.records summary').first()).toContainText('0 份')
    await dialog.getByRole('button',{name:'返回总览'}).click()
  }
}

test('审计员按事件编号查证且不读取业务备注', async ({page}) => {
  await page.setViewportSize({width:390,height:844})
  await enter(page,'auditor')
  await page.getByRole('combobox',{name:'操作类型'}).selectOption('DECLINE_RESOLVE')
  await page.getByRole('button',{name:'查询记录'}).click()
  await expect(page.locator('article')).toHaveCount(1)
  await page.getByText('查看编号').click()
  const eventId = (await page.getByText(/^审计 /).innerText()).split(' ')[1]
  await page.getByLabel('追踪编号').fill(eventId)
  await page.getByRole('button',{name:'查询记录'}).click()
  await expect(page.locator('article')).toContainText('记录措施')
  await expect(page.getByText('晚高峰前核对招牌饭备货')).toHaveCount(0)
  expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
})

async function pendingBatch(ops,manifest) {
  const board = ops.getByRole('region',{name:'待补数'})
  await expect(board).toContainText('B-2026-12-08')
  await expect(board).toContainText('payment-2.csv')
  await expect(board).toContainText('line-2.csv')
  await expect(board).not.toContainText('数据集回执')
  await board.getByLabel('营业日期').fill('2026-12-08')
  await board.getByLabel('来源').fill('other')
  await board.getByRole('button',{name:'筛选待补数'}).click()
  await expect(board).toContainText('没有待补批次')
  await board.getByLabel('来源').fill('demo')
  await board.getByRole('button',{name:'筛选待补数'}).click()
  const pick = board.getByRole('button',{name:'去补传'})
  await pick.click()
  const wrong = JSON.parse(await readFile(manifest,'utf8'))
  wrong.revision++
  const input = ops.getByLabel('选择清单和分片')
  await input.setInputFiles([{name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(wrong))}])
  await expect(ops.getByRole('alert')).toContainText('修订与待补清单不符')
  await expect(ops.getByRole('button',{name:'提交导入'})).toBeDisabled()
  await input.setInputFiles(manifest)
  await expect(ops.getByRole('alert')).toContainText('至少选择一份待补分片')
  await ops.getByRole('button',{name:'取消补传并返回'}).click()
  await expect(pick).toBeFocused()
  await expect(board.getByLabel('来源')).toHaveValue('demo')
  return board
}

async function verifyReceipts(ops,page) {
  const original = ops.locator('article').nth(1)
  const base = '/api/companies/a0000000-0000-0000-0000-000000000001/uploads'
  const store = await ops.getByLabel('导入门店').inputValue()
  const {jobs} = await ops.evaluate(async url=>(await fetch(url)).json(),base+'?store='+store)
  expect(JSON.stringify(jobs)).not.toContain('checkedFen')
  const link = base+'/'+jobs[1].id+'/receipts?store='+store
  expect(await page.evaluate(async link=>(await fetch(link)).status,link)).toBe(403)
  await original.getByText('数据集回执与补传进度').click()
  const receipts = original.locator('.receipt')
  await expect(receipts).toHaveCount(2)
  await expect(receipts.first()).toContainText('最新状态 · 已入账')
  await expect(receipts.first()).toContainText('已确认零笔')
  await expect(receipts.first()).not.toContainText('核对额')
  await expect(receipts.last()).toContainText('原回执 · 未入账')
  await expect(receipts.last()).toContainText('交付截止')
  await expect(receipts.last()).toContainText('缺少 payment-2.csv')
  await expect(receipts.last()).toContainText('核对额 ¥900（未入账）')
  await expect(ops.locator('article').nth(2)).toContainText('支付校验失败，本次未入账')
  await expect(ops.locator('article').nth(2)).toContainText('payment-1.csv')
}

async function lateWindows(page, submit, last) {
  for (const [batch,day,from,to,amount] of [
    ['prior','02','23:49:30','03T00:00:00',500],
    ['early','09','23:40:00','09T23:49:30',300],
    ['final','09','23:49:30','10T00:00:00',700]
  ]) {
    const start = `2026-12-${day}T${from}+08:00`
    const end = `2026-12-${to}+08:00`
    const manifest = {store:'B',source:'night',batch,revision:1,start,end,deadline:end,files:[
      {file:'payment-1.csv',rows:1,amount_fen:amount},
      {file:'line-1.csv',rows:1,amount_fen:amount},
      {file:'refund-1.csv',rows:0,amount_fen:0}
    ]}
    const csv = (name,content) => ({ name,mimeType:'text/csv',buffer:Buffer.from(content) })
    const files = [
      {name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(manifest))},
      csv('payment-1.csv',`order_id,payment_id,paid_at,amount_fen\n${batch},${batch},${start},${amount}`),
      csv('line-1.csv',`order_id,line_id,sku,quantity,amount_fen\n${batch},1,RICE,1,${amount}`),
      csv('refund-1.csv','order_id,refund_id,refunded_at,amount_fen')
    ]
    if (batch==='early') {
      await submit(files.slice(0,-1))
      await expect(last).toContainText('缺少 refund-1.csv',{timeout:12000})
      const gap = await page.evaluate(async () => {
        const base = '/api/companies/a0000000-0000-0000-0000-000000000001/overview'
        const report = await (await fetch(base+'?source=night&day=2026-12-09&start=23:40&end=23:49:30')).json()
        return report.rows.find(row=>row.store.code==='B').current
      })
      expect(gap.amounts).toBeNull()
      expect(gap.coverage).toContain('退款仅到 0/1')
      expect(gap.coverage).toContain('库存未接入')
      await submit([files[0],files.at(-1)])
    } else await submit(files)
    await expect(last).toContainText(batch+' · 修订',{timeout:12000})
    await expect(last).toContainText('发布完成')
  }
  await expect(last).toContainText('门店 B · 来源 night · 2026-12-09 23:49:30–次日 00:00:00')
  const form = page.locator('.controls')
  await form.getByLabel('来源').fill('night')
  await form.getByLabel('门店').selectOption({label:'B 店'})
  await form.getByLabel('营业日').fill('2026-12-09')
  await form.getByLabel('开始').fill('23:40')
  await form.getByLabel('结束').fill('23:49:30')
  await form.getByRole('button',{name:'查询'}).click()
  await expect(page.locator('.entry [data-label="本期"]')).toHaveText('¥3')
  await page.locator('.entry summary').click()
  await expect(page.locator('.entry details')).toContainText('退款已确认零笔')
  await expect(page.locator('.entry details')).toContainText('库存未接入')
  // Leave the day blank to resolve the most recent matching window across midnight.
  await form.getByLabel('营业日').fill('')
  await form.getByLabel('开始').fill('23:49:30')
  await form.getByLabel('结束').fill('00:00')
  await form.getByRole('button',{name:'查询'}).click()
  await expect(page.locator('.summary')).toContainText('2026-12-09 对比 2026-12-02')
  await expect(page.locator('.summary')).toContainText('23:49:30–次日 00:00')
  const trend = page.locator('.legend')
  await expect(trend).toContainText('次日 00:00')
  await expect(trend).toContainText('本期 ¥7')
  await expect(trend).toContainText('上周 ¥5')
  await page.getByRole('slider').press('ArrowLeft')
  await expect(trend).toContainText('23:59:30')
  const download = page.waitForEvent('download')
  await page.getByRole('button',{name:'导出 CSV'}).click()
  expect(await readFile(await (await download).path(),'utf8')).toContain('23:49:30,次日 00:00:00,Asia/Shanghai')
  await page.screenshot({path:'test-results/night.png',fullPage:true})
  await page.setViewportSize({width:390,height:844})
  await page.getByRole('button',{name:'B 店',exact:true}).click()
  const dialog = page.getByRole('dialog')
  await dialog.getByRole('button',{name:'查看 23:49:30 至 次日 00:00 的商品行'}).click()
  await expect(dialog.locator('summary')).toContainText('23:49:30')
  await dialog.getByRole('button',{name:'解释这次变化'}).click()
  await dialog.getByRole('button',{name:/净销售变化.*2.00/}).click()
  await expect(dialog.locator('.proof')).toContainText('23:49:30–次日 00:00')
  expect(await dialog.evaluate(el => el.scrollWidth <= el.clientWidth)).toBeTruthy()
  await page.screenshot({path:'test-results/night-390.png'})
}

async function lunchWindow(page, submit, last) {
  const start = '2026-12-09T11:15:25+08:00'
  const end = '2026-12-09T13:45:05+08:00'
  const manifest = {store:'B',source:'lunch_pos',batch:'midday',revision:1,start,end,deadline:end,files:[
    {file:'payment-1.csv',rows:1,amount_fen:1350},
    {file:'refund-1.csv',rows:0,amount_fen:0}
  ]}
  await submit([
    {name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(JSON.stringify(manifest))},
    {name:'payment-1.csv',mimeType:'text/csv',buffer:Buffer.from(
      `order_id,payment_id,paid_at,amount_fen\nM,P,${start},1350`)},
    {name:'refund-1.csv',mimeType:'text/csv',buffer:Buffer.from('order_id,refund_id,refunded_at,amount_fen')}
  ])
  await expect(last).toContainText('midday · 修订',{timeout:12000})
  await expect(last).toContainText('发布完成')
  await page.getByRole('button',{name:'返回总览'}).click()
  await page.getByRole('button',{name:'选择已发布时段'}).click()
  const picker = page.getByRole('dialog')
  await expect(picker.locator('.option')).toHaveCount(3)
  await expect(picker).toContainText('次日 00:00')
  await picker.getByLabel('来源关键字').fill('lunch')
  await picker.getByRole('button',{name:'查找时段'}).click()
  await expect(picker.locator('.option')).toHaveCount(1)
  expect(await picker.evaluate(el=>el.scrollWidth<=el.clientWidth)).toBeTruthy()
  await page.screenshot({path:'test-results/sources-390.png'})
  await picker.getByRole('button',{name:/lunch_pos.*11:15:25–13:45:05/}).click()
  await expect(page.locator('.summary')).toContainText('11:15:25–13:45:05 · 北京时间 · lunch_pos')
  await expect(page.locator('.entry')).toContainText('¥13.50')
  await expect(page.locator('.entry')).toContainText('上周未发布')
  await expect(page.locator('.net')).toHaveCount(0)
  await page.getByRole('button',{name:'查看今天'}).click()
  await expect(page.locator('.as-of')).toContainText('暂无已发布时段')
  await expect(page.locator('.entry')).toHaveCount(0)
  await page.getByLabel('营业日').fill('2026-12-08')
  await page.getByRole('button',{name:'查询',exact:true}).click()
  await expect(page.locator('.entry')).toContainText('本期未发布')
  await page.getByRole('button',{name:'最近时段'}).click()
  await expect(page.locator('.summary')).toContainText('次日 00:00')
  await expect(page.locator('.as-of')).toContainText('历史时段')
  const other = await page.context().newPage()
  await other.goto('/')
  await other.getByRole('button',{name:'乙企业'}).click()
  await expect(other.locator('.entry')).toContainText('¥140')
  await other.close()
  await page.getByRole('button',{name:'选择已发布时段'}).click()
  await expect(page.getByRole('alert')).toContainText('权限或会话已变化')
  await expect(page.locator('.entry')).toHaveCount(0)
  await expect(page.getByText('lunch_pos')).toHaveCount(0)
}

test('真实补传期间旧总览导出保持原版本', async ({ page, browser }, info) => {
  test.setTimeout(90000)
  const files = info.outputPath('fixture')
  execFileSync('python',['-m','demo.generate',files,'--stage','complete'],{ cwd:'..' })
  const root = join(files,'first','B-2026-12-08')
  const manifest = join(root,'manifest.json')
  const payment = join(root,'payment-1.csv')
  const other = ['line-1.csv','refund-1.csv','inventory-1.csv'].map(f => join(root,f))
  await page.goto('/')
  await page.getByLabel('账号').fill('viewer')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button', { name:'登录' }).click()
  await page.getByRole('button', { name:'甲企业' }).click()
  await expect(page.getByText('可比门店 1/2')).toBeVisible()
  const inquiry = await page.evaluate(async () => {
    const base = '/api/companies/a0000000-0000-0000-0000-000000000001/'
    const {trace,rows} = await (await fetch(base+'overview')).json()
    const {token} = await (await fetch('/api/csrf')).json()
    return (await fetch(base+'inquiries',{method:'POST',
      headers:{'Content-Type':'application/json','X-CSRF-TOKEN':token},
      body:JSON.stringify({trace,store:rows.find(r=>r.store.code==='B').store.id})})).json()
  })
  expect(inquiry.state).toBe('gap')
  const ops = await browser.newPage({ viewport:{width:390,height:844} })
  await ops.goto('/')
  await ops.getByLabel('账号').fill('uploader')
  await ops.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await ops.getByRole('button', { name:'登录' }).click()
  await ops.getByRole('button', { name:'甲企业' }).click()
  await expect(ops.getByText('窗口重算')).toHaveCount(0)
  const board = await pendingBatch(ops,manifest)
  await ops.getByText('下载空白模板与填写说明').click()
  const template = ops.waitForEvent('download')
  await ops.getByText('manifest.json',{exact:true}).click()
  expect(JSON.parse(await readFile(await (await template).path(),'utf8')).store).toBe('B')
  await ops.getByText('下载空白模板与填写说明').click()
  async function submit(payload, inspect) {
    await ops.getByLabel('选择清单和分片').setInputFiles(payload)
    if (inspect) await inspect(ops.getByRole('region',{name:'提交前核对'}))
    const sent = ops.waitForResponse(r => r.url().includes('/uploads/') && r.request().method()==='POST')
    await ops.getByRole('button',{name:'提交导入'}).click()
    const response = await sent
    expect(response.status()).toBe(202)
    // A supplement shares its batch and revision with the previous, still incomplete receipt.
    await expect(ops.locator('article').first()).toContainText((await response.json()).id)
  }
  const last = ops.locator('article').first()
  const future = (await readFile(manifest,'utf8')).replaceAll('2026-12-08','2099-12-08')
  await submit([{name:'manifest.json',mimeType:'application/json',buffer:Buffer.from(future)}])
  await expect(last).toContainText('结束后重新导出并提交',{timeout:12000})
  await submit([
    {name:'manifest.json',mimeType:'application/json',buffer:await readFile(manifest)},
    {name:'payment-1.csv',mimeType:'text/csv',buffer:Buffer.from((await readFile(payment,'utf8')).replace('2000','oops'))}
  ])
  await expect(last).toContainText('第 2 行',{timeout:12000})
  await submit([manifest,payment,...other],async preview => {
    await expect(preview).toContainText('B · demo')
    await expect(preview).toContainText('2026-12-08 18:00:00–20:00:00')
    await expect(preview).toContainText('45 行 · 90,000 分')
    await expect(preview).toContainText('未选择')
    await ops.screenshot({path:'test-results/preview-390.png',fullPage:true})
  })
  await expect(last).toContainText('当次缺片',{timeout:12000})
  await expect(last).toContainText('payment-2.csv')
  await expect(ops.getByRole('region',{name:'提交前核对'})).toHaveCount(0)
  await expect(last).not.toContainText('90,000')
  await ops.context().grantPermissions(['clipboard-read','clipboard-write'])
  await last.getByRole('button',{name:'复制查询条件'}).click()
  await expect.poll(() => ops.evaluate(() => navigator.clipboard.readText())).toBe(
    '门店 B · 来源 demo · 2026-12-08 18:00:00–20:00:00（北京时间）')
  await ops.context().clearPermissions()
  await board.getByText('数据集回执与补传进度').click()
  await expect(board).toContainText('最新状态 · 未入账')
  await board.getByRole('button',{name:'去补传'}).click()
  await expect(ops.getByLabel('导入门店')).toBeDisabled()
  await submit([manifest,join(root,'payment-2.csv'),join(root,'line-2.csv')])
  await expect(last).toContainText('发布完成',{timeout:12000})
  await submit([manifest,join(root,'line-2.csv'),join(root,'payment-2.csv')])
  await expect(ops.getByRole('status')).toContainText('内容重复')
  await expect(ops.locator('article')).toHaveCount(4)
  await expect(board).toContainText('没有待补批次')
  await expect(board.getByLabel('来源')).toHaveValue('demo')
  await verifyReceipts(ops,page)
  expect(await ops.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await ops.screenshot({path:'test-results/uploads-390.png',fullPage:true})
  const stale = await page.evaluate(async id =>
    (await fetch('/api/companies/a0000000-0000-0000-0000-000000000001/inquiries/'+id)).json(),inquiry.id)
  expect(stale.state).toBe('expired')
  const before = page.waitForEvent('download')
  await page.getByRole('button',{name:'导出 CSV'}).click()
  expect(await readFile(await (await before).path(),'utf8')).toContain('1/2,1400.00,140.00,1260.00')
  await page.getByRole('button',{name:'查询'}).click()
  await expect(page.getByText('可比门店 2/2')).toBeVisible()
  await expect(page.locator('.legend')).toContainText('本期 ¥3,060')
  await expect(page.locator('.legend')).toContainText('上周 ¥3,760')
  await ordinaryStock(page,submit,last)
  await lateWindows(page,submit,last)
  await lunchWindow(page,submit,last)
  await ops.close()
})

for (const stage of ['次日','下周']) {
  test('推进复盘'+stage, async ({page}) => {
    await page.setViewportSize({width:390,height:844})
    await enter(page,'captain')
    const board = page.locator('.board')
    await board.getByRole('button',{name:'可复盘'}).click()
    const item = board.locator('.task').filter({hasText:'A 店 · demo'})
    await expect(item).toContainText('D+1 观察')
    await expect(item).toContainText('2026-12-08')
    await page.screenshot({path:'test-results/workbench-'+stage+'.png',fullPage:true})
    await item.click()
    const review = page.locator('.review')
    await expect(review).toContainText('原证据 #1')
    await expect(review).toContainText('¥1,600 · 较当日最新净销售 ¥340')
    await expect(review).toContainText('生效后首个完整时段 · 2026/12/9')
    expect(await review.evaluate(e => e.scrollWidth<=e.clientWidth)).toBeTruthy()
    if (stage==='次日') {
      await expect(review).toContainText('下周同日 · 等待发布')
      await expect(review).not.toContainText('¥1,900')
      await page.getByRole('button',{name:'返回总览'}).click()
      await expect(item).toBeVisible()
      await expect(board.getByRole('button',{name:'可复盘'})).toHaveAttribute('aria-pressed','true')
      return
    }
    const finished = Date.now() >= Date.parse('2026-12-15T20:00:00+08:00')
    if (finished) {
      await expect(review).toContainText('¥1,900 · 较当日最新净销售 ¥640')
    } else {
      await expect(review).toContainText('下周同日 · 等待发布')
      await expect(review).not.toContainText('¥1,900')
    }
    await page.getByRole('button',{name:'更正措施'}).click()
    await page.getByLabel('处理措施').fill('实际补货延后')
    await page.getByLabel('生效时间（北京时间）').fill('2026-12-09T18:30')
    await page.getByRole('button',{name:'提交更正措施'}).click()
    await expect(review).toContainText('窗口始于措施生效前，不计入观察')
    await expect(review).not.toContainText('¥1,600')
    await expect(review).toContainText(finished ? '生效后首个完整时段 · 2026/12/15' : '生效后首个完整时段 · 等待完整数据')
    await expect(page.getByText('晚高峰前核对招牌饭备货')).toBeVisible()
  })
}

test('补齐后两期同时纳入 B 店', async ({ page }) => {
  await page.goto('/')
  await page.getByLabel('账号').fill('viewer')
  await page.getByLabel('密码').fill(process.env.TW_BROWSER_PASS)
  await page.getByRole('button', { name: '登录' }).click()
  await page.getByRole('button', { name: '甲企业' }).click()
  await selectDinner(page)
  await expect(page.getByText('可比门店 2/2')).toBeVisible()
  await expect(page.locator('.legend')).toContainText('本期 ¥3,060')
  await expect(page.locator('.legend')).toContainText('上周 ¥3,760')
  await expect(page.locator('.net')).toContainText('−¥700')
  await expect(page.locator('.entry').last().locator('b')).toHaveText('¥0')
  await page.getByRole('button',{name:'A 店',exact:true}).click()
  const intervals = page.getByRole('dialog').locator('button.slice')
  await expect(intervals).toHaveCount(5)
  await expect(intervals.nth(1)).toContainText('18:30–18:40')
  await expect(intervals.nth(2)).toContainText('18:40–19:00')
  await expect(intervals.nth(2)).toContainText('下架')
  await expect(intervals.nth(3)).toContainText('19:00–19:10')
  await expect(intervals.nth(3)).toContainText('缺货')
})

test('通知接手逾期任务并完成措施', async ({page}) => {
  await enter(page,'dispatcher')
  const board = page.locator('.board')
  await board.getByRole('button',{name:/跨日工作台/}).click()
  const task = board.locator('.task').filter({hasText:'A 店 · lunch'})
  await expect(task).toContainText('待转派')
  await task.click()
  await page.getByRole('button',{name:'转派或调整期限'}).click()
  await page.getByRole('combobox',{name:'负责人',exact:true}).selectOption({label:'dispatcher'})
  await page.getByLabel('转派或调整理由').fill('原负责人离岗')
  await page.getByRole('button',{name:'提交分派负责人'}).click()
  await expect(page.getByText('负责人 dispatcher',{exact:true})).toBeVisible()
  await page.getByRole('button',{name:'返回总览'}).click()
  const inbox = board.getByRole('region',{name:'站内通知'})
  await inbox.getByRole('button',{name:/站内通知/}).click()
  for (let i=0;i<2;i++) await inbox.getByRole('button',{name:'刷新通知'}).click()
  await expect(inbox).toContainText('2 未读')
  const overdue = inbox.locator('.notice').filter({hasText:'任务逾期'})
  await expect(overdue).toHaveCount(1)
  await overdue.getByRole('button',{name:'标为已读'}).click()
  await expect(inbox).toContainText('1 未读')
  await overdue.getByRole('button',{name:/任务逾期/}).click()
  await expect(page.getByRole('dialog')).toContainText('人工进度 · 待核实')
  await page.getByRole('button',{name:'确认异常'}).click()
  await page.getByRole('button',{name:'提交确认异常'}).click()
  await page.getByRole('button',{name:'记录措施'}).click()
  await page.getByLabel('处理措施').fill('补齐午市备货')
  await page.getByLabel('生效时间（北京时间）').fill('2026-12-08T16:00')
  await page.getByRole('button',{name:'提交记录措施'}).click()
  await expect(page.locator('.review')).toContainText('次日观察 · 等待发布')
  await page.getByRole('button',{name:'返回总览'}).click()
  await expect(inbox.locator('.notice')).toHaveCount(0)
  await expect(inbox).toContainText('0 未读')
})

for (const stage of ['次日','下周']) {
  test('推进复盘'+stage+' · 通知定位观察', async ({page}) => {
    await page.setViewportSize({width:390,height:844})
    await enter(page,'dispatcher')
    const inbox = page.getByRole('region',{name:'站内通知'})
    await expect(inbox).toContainText('1 未读')
    await inbox.getByRole('button',{name:/站内通知/}).click()
    await inbox.getByRole('button',{name:'刷新通知'}).click()
    await expect(inbox.locator('.notice')).toHaveCount(stage==='次日' ? 1 : 2)
    const kind = stage==='次日' ? '次日观察' : '下周同日'
    await inbox.getByRole('button',{name:stage==='次日' ? /次日可复盘/ : /下周同日可复盘/}).click()
    const target = page.locator('.review .target')
    await expect(target).toContainText(kind+' · 完整')
    await expect(target).toContainText(stage==='次日' ? '¥1,600' : '¥1,900')
    await expect(target).toBeInViewport()
    if (stage==='次日') {
      await page.getByRole('button',{name:'返回总览'}).click()
      await expect(inbox).toContainText('0 未读')
      return
    }
    await page.getByRole('button',{name:'更正措施'}).click()
    await page.getByLabel('处理措施').fill('午市备货延后')
    await page.getByLabel('生效时间（北京时间）').fill('2026-12-09T16:00')
    await page.getByRole('button',{name:'提交更正措施'}).click()
    await expect(page.locator('.review')).toContainText('窗口始于措施生效前，不计入观察')
    await page.getByRole('button',{name:'返回总览'}).click()
    await expect(inbox).toContainText('1 未读')
    await expect(inbox.locator('.notice')).toHaveCount(1)
    await expect(inbox.locator('.notice')).toContainText('下周同日可复盘')
  })
}
