<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef, useId } from 'vue'
import { request, RequestError } from './api'
import InquiryCard from './InquiryCard.vue'
import { clockLabel, clockSeconds, money, windowLabel, stamp, type Row, type Report, type EvidenceTarget, type InquirySelection } from './report'

type Sales = { paid: string; orders: number; units: string }
type Segment = { start: number; end: number; state: string; current: string; baseline: string; change: string }
type Product = { sku: string; label: string; category: string; current: Sales; baseline: Sales; change: string }
type Findings = {
  stale: boolean; paidChange: string; refundChange: string; pending: string; baselinePending: string
  products: Product[]; selected: string | null; segments: Segment[]; gap: string | null
}
type Entry = {
  key: string; order: string | null; at: string; amount: string | null; sku: string | null
  units: string | null; delivery: string; revision: number; original: string | null; pendingTotal: string | null
}
type Page = { events: Entry[]; more: boolean; stale: boolean }

const { row, company, report, target, restored, conflict = false } = defineProps<{
  row: Row; company: string; report: Report; target?:EvidenceTarget
  restored?:InquirySelection; conflict?:boolean
}>()
const title = useId()
const emit = defineEmits<{ close: []; expired: []; handle: []; locate:[target:EvidenceTarget]
  refresh:[selection?:InquirySelection]; conflict:[status:number] }>()
const dialog = ref<HTMLDialogElement>()
const result = shallowRef<Findings>()
const active = computed(() => result.value?.products.find(p => p.sku === result.value?.selected))
const peak = computed(() => result.value?.segments.reduce(
  (max,s) => Math.max(max,Number(s.current),Number(s.baseline)),1) ?? 1)
const entries = shallowRef<Page>()
type Range = Pick<Segment,'start'|'end'>
const segment = shallowRef<Range>()
const requestedSku = ref<string>()
const resetScope = ref(false)
const selection = computed(() => {
  if (!active.value || (!requestedSku.value && !segment.value)) return
  return {sku:active.value.sku,from:segment.value?.start,until:segment.value?.end}
})
const from = ref(report.start)
const until = ref(report.end)
const invalid = ref(false)
const labels = { line: '商品行', payment: '全店支付', refund: '全店退款', inventory: '库存时点' }
type Kind = keyof typeof labels
const kind = ref<Kind>('payment')
const prior = ref(false)
const page = ref(0)
const error = ref('')
const endpoint = `companies/${company}/stores/${row.store.id}/`
const pair = new URLSearchParams({ current: row.current!.version, baseline: row.baseline!.version })
let pending: AbortController | undefined

async function fetchData<T>(path: string, query: URLSearchParams) {
  pending?.abort()
  const controller = pending = new AbortController()
  error.value = ''
  try {
    const data = await request<T>(endpoint+path+'?'+query, { signal: controller.signal })
    if (!controller.signal.aborted) return data
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) {
      dialog.value?.close()
      emit('expired')
    } else {
      error.value = '暂时无法加载证据，请重新查询'
    }
  }
}

async function investigate(sku?: string, focus?: EvidenceTarget, resume?: InquirySelection) {
  const query = new URLSearchParams(pair)
  resetScope.value = false
  requestedSku.value = sku
  if (sku) query.set('sku',sku)
  result.value = undefined
  entries.value = undefined
  let data = await fetchData<Findings>('investigation',query)
  if (!data) return
  let range: Range | undefined
  if (resume && !data.stale) {
    // Check membership before requesting a SKU. An unavailable SKU also returns 404.
    if (data.products.some(p=>p.sku===resume.sku)) {
      if (data.selected!==resume.sku) {
        query.set('sku',resume.sku)
        data = await fetchData<Findings>('investigation',query)
        if (!data) return
      }
      requestedSku.value = resume.sku
      if (resume.from!==undefined && resume.until!==undefined) {
        const end = data.segments.at(-1)?.end
        if (end && resume.from>=0 && resume.from<resume.until && resume.until<=end) {
          range = {start:resume.from,end:resume.until}
        } else requestedSku.value = undefined
      }
    }
    resetScope.value = !requestedSku.value
  }
  result.value = data
  if (focus && focus.kind!=='store' && !data.stale) {
    const detail = focus.kind!=='line' || data.segments.length
    await load(detail ? focus.kind : 'payment',!!focus.prior,focus.range)
    await nextTick()
    const section = focus.kind==='line' && (!focus.range || !detail) ? '.product[aria-pressed=true]' : '.records'
    dialog.value?.querySelector(section)?.scrollIntoView({block:'center'})
  } else await load(data.segments.length ? 'line' : 'payment',false,range)
}

async function load(type: Kind, baseline: boolean, range?: Range, index = 0) {
  const query = new URLSearchParams(pair)
  kind.value = type
  if (range!==segment.value) {
    from.value = range ? time(range.start) : report.start
    until.value = range ? time(range.end).replace('次日 ','') : report.end
    invalid.value = false
  }
  segment.value = range
  prior.value = baseline
  page.value = index
  entries.value = undefined
  query.set('kind',type)
  query.set('page',String(index))
  query.set('prior',String(baseline))
  if (type === 'line' || type === 'inventory') query.set('sku',result.value!.selected!)
  if (range) {
    query.set('from',String(range.start))
    query.set('until',String(range.end))
  }
  const data = await fetchData<Page>('events',query)
  if (data) entries.value = data
}

function time(seconds: number) {
  return clockLabel(clockSeconds(report.start) + seconds)
}

function selectRange() {
  const start = clockSeconds(report.start)
  const a = clockSeconds(from.value)
  const b = clockSeconds(until.value) || 86400
  if (a<start || a>=b || b>(clockSeconds(report.end)||86400)) {
    invalid.value = true
    return
  }
  load('line',false,{start:a-start,end:b-start})
}

onMounted(() => {
  dialog.value?.showModal()
  investigate(target?.sku,target,restored)
})
onUnmounted(() => pending?.abort())
</script>

<template>
  <dialog ref="dialog" :aria-labelledby="title" @close="emit('close')">
    <header class="top">
      <h2 :id="title">{{ row.store.name }} · 门店分析</h2>
      <button @click="dialog?.close()">{{ target ? '返回调查' : '返回总览' }}</button>
    </header>
    <div class="content">
      <small>{{ report.day }} 对比 {{ report.baselineDay }} · {{ windowLabel(report) }} · 北京时间 · {{ report.source }}</small>
      <p v-if="error" role="alert">{{ error }} <button @click="result ? load(kind,prior,segment,page) : investigate(requestedSku)">重试</button></p>
      <p v-else-if="!result" aria-live="polite">正在读取两期证据…</p>
      <template v-if="result">
        <p class="gap" v-if="result.stale || entries?.stale">已有新输入，以下为原版本证据。
          <button v-if="!target && !conflict" @click="emit('refresh',selection)">刷新调查范围</button>
        </p>
        <button v-else-if="!target && !conflict && row.alert?.conclusion==='active'" @click="emit('handle')">查看并处理本次告警</button>
        <p v-if="resetScope && !selection" class="gap" role="status">原商品或区间已不可用，已恢复整店调查。</p>
        <div class="impact">
          <div>净销售变化<strong>{{ money(row.difference) }}</strong></div>
          <div>支付变化<strong>{{ money(result.paidChange) }}</strong></div>
          <div>退款变化<strong>{{ money(result.refundChange) }}</strong></div>
        </div>
        <InquiryCard v-if="!target && (conflict || (!result.stale && !entries?.stale))" :company="company" :report="report" :row="row"
                     :key="JSON.stringify(selection)" :selection="selection"
                     :conflict="conflict" @conflict="emit('conflict',$event)"
                     @locate="emit('locate',$event)" @refresh="emit('refresh',selection)"
                     @expired="emit('expired')"/>
        <article class="panel">
          <h3>商品实付贡献</h3>
          <button v-if="selection && !target" @click="investigate()">恢复整店调查</button>
          <small>仅拆分支付，退款未分配到商品。待核金额本期 {{ money(result.pending) }}，上周 {{ money(result.baselinePending) }}。</small>
          <button class="product" v-for="item in result.products" :key="item.sku"
                  :aria-pressed="item.sku === result.selected" @click="investigate(item.sku)">
            <span>{{ item.label || item.sku }} <small>{{ item.category }} · {{ item.sku }}</small></span>
            <span>本期 {{ money(item.current.paid) }} · {{ item.current.orders }} 单</span>
            <span>上周 {{ money(item.baseline.paid) }} · {{ item.baseline.orders }} 单</span>
            <b :class="{loss:Number(item.change)<0}">{{ money(item.change) }}</b>
          </button>
        </article>
        <article class="panel">
          <h3>{{ active?.label || active?.sku }} 分时销量与本期库存</h3>
          <p v-if="result.gap" class="gap">{{ result.gap }}</p>
          <template v-if="result.segments.length">
            <form class="buttons" @submit.prevent="selectRange">
              <label>局部起点 <input type="time" v-model="from" step="1" required></label>
              <label>局部终点 <input type="time" v-model="until" step="1" required></label>
              <button>查看所选区间</button>
            </form>
            <p v-if="invalid" class="gap" role="alert">请选择 {{ windowLabel(report) }} 内的有效时段。</p>
            <small>区间销量（份） · 同期差额不能直接归因于缺货。</small>
            <div class="keys"><span>本期</span><span>上周</span></div>
            <div class="band">
              <button v-for="s in result.segments" :key="s.start" :style="{flexGrow:s.end-s.start}"
                      :aria-label="`查看 ${time(s.start)} 至 ${time(s.end)} 的商品行`"
                      :aria-pressed="s.start===segment?.start && s.end===segment.end" @click="load('line',false,s)">
                <span class="bars">
                  <i :style="{height:Number(s.current)*100/peak+'%'}"></i>
                  <i :style="{height:Number(s.baseline)*100/peak+'%'}"></i>
                </span>
                <span class="stock" :class="{out:s.state==='缺货',unknown:['未知','下架'].includes(s.state)}">{{ s.state }}</span>
              </button>
            </div>
            <div class="slice titles"><span>时段</span><span>库存</span><span>本期</span><span>上周</span><span>差额</span></div>
            <button class="slice" v-for="s in result.segments" :key="s.start" @click="load('line',false,s)"
                    :aria-pressed="s.start===segment?.start && s.end===segment.end">
              <span>{{ time(s.start) }}–{{ time(s.end) }}</span>
              <span>{{ s.state }}</span><span>{{ s.current }}</span><span>{{ s.baseline }}</span>
              <b :class="{loss:Number(s.change)<0}">{{ s.change }}</b>
            </button>
          </template>
        </article>
        <article class="panel records">
          <h3>交易与库存明细</h3>
          <div class="buttons">
            <template v-for="(label,key) in labels" :key="key">
              <button v-if="(key !== 'line' || result.segments.length) && (key !== 'inventory' || active)"
                      :aria-pressed="key === kind" @click="load(key,prior)">{{ label }}</button>
            </template>
          </div>
          <div class="buttons">
            <button :aria-pressed="!prior" @click="load(kind,false,segment)">本期</button>
            <button :aria-pressed="prior" @click="load(kind,true,segment)">上周</button>
            <strong v-if="segment">{{ time(segment.start) }}–{{ time(segment.end) }}</strong>
            <button v-if="segment" @click="load(kind,prior)">全时段</button>
          </div>
          <small v-if="kind==='inventory'">仅列出记录时点的可用库存，单次为零无法证明持续缺货。</small>
          <div aria-live="polite">
            <template v-if="entries">
              <p v-if="!entries.events.length">此范围没有关联记录</p>
              <details v-for="event in entries.events" :key="event.key">
                <summary>
                  <span>{{ stamp(event.at) }}</span> · {{ event.order || event.sku }}
                  <b v-if="event.amount">{{ money(event.amount) }}</b>
                  <span v-if="event.units"> · {{ event.units }} 份</span>
                </summary>
                <div v-if="kind==='refund'">原支付 {{ event.original ? stamp(event.original) : '无唯一时刻，待核' }}</div>
                <div v-if="event.pendingTotal" class="gap">商品分摊待核 · 订单总额 {{ money(event.pendingTotal) }}</div>
                事件 {{ event.key }} · 修订 {{ event.revision }} · 批次 {{ event.delivery }}
              </details>
              <div class="buttons" v-if="entries.more || page">
                <button :disabled="!page" @click="load(kind,prior,segment,page-1)">上一页</button>
                第 {{ page+1 }} 页
                <button :disabled="!entries.more" @click="load(kind,prior,segment,page+1)">下一页</button>
              </div>
            </template>
            <span v-else-if="!error">读取明细中…</span>
          </div>
        </article>
      </template>
    </div>
  </dialog>
</template>

<style scoped>
dialog { padding:0; border:0; border-radius:14px; width:min(940px,94vw); max-width:100vw; max-height:92dvh;
  background:#f5f6fb; color:#191d31; overscroll-behavior:contain; overflow-wrap:anywhere }
dialog::backdrop { background:rgb(16 22 48 / 48%) }
.top { position:sticky; top:0; background:white; padding:14px 22px; border-bottom:1px solid #e3e6ef }
.workspace .top h2 { font-size:20px }
.content { padding:18px }
h3 { margin:0 0 10px; font-size:17px }
p { margin:12px 0 }
button { color:#413ebc; background:#edeefe; padding:10px 14px; min-height:44px }
button:disabled { cursor:default }
button[aria-pressed=true] { background:#514ee3; color:white }
.impact,.band,.buttons { display:flex; gap:10px; margin:14px 0; align-items:center }
.buttons { flex-wrap:wrap }
.buttons input { font:inherit; padding:6px; border:1px solid #ccd1dc; border-radius:6px }
.impact div { flex:1; padding:10px; font-size:14px; min-width:0 }
.impact strong { display:block; font-size:26px }
.product,.slice { display:grid; gap:6px; width:100%; padding:12px; font-weight:400; text-align:left;
  color:inherit; background:white; border-radius:6px; align-items:center }
.product { grid-template-columns:1.3fr 1fr 1fr .7fr; margin-top:8px }
.product small { display:block }
.slice { grid-template-columns:2fr 1fr 1fr 1fr 1fr }
.slice.titles { background:#f5f6fb }
.product[aria-pressed=true],.slice[aria-pressed=true] { color:#3734a7; background:#eeedff; box-shadow:inset 3px 0 #5754e9 }
.keys { display:flex; gap:14px; font-size:13px; margin-top:12px }
.keys span::before { content:''; display:inline-block; margin-right:6px; width:10px; height:10px; border-radius:2px; background:#5754e9 }
.band { gap:1px; border-radius:6px }
.band button { min-width:0; padding:0; flex-basis:0; background:#f7f8fb; border-radius:3px }
.band button[aria-pressed=true] { background:#edecff; outline:2px solid #5754e9 }
.bars { display:flex; justify-content:center; gap:3px; height:90px; align-items:flex-end; padding-top:8px }
.bars i { display:block; width:min(24%,28px); background:#5754e9; border-radius:4px 4px 0 0 }
.keys span:last-child::before,.bars i:last-child { background:#93a6bf }
.stock { display:block; background:#def5ed; color:#13694c; text-align:center; padding:6px 0;
  white-space:nowrap; overflow:hidden; font-size:14px }
.band .out { background:#ffead0; color:#914400 }
.band .unknown { background:#e8e9f2; color:#424960 }
details { border-top:1px solid #e4e6ef; padding:6px 0 }
summary b { margin-left:8px; color:#191d31 }
@media(max-width:767px) {
  dialog { width:100%; height:100dvh; max-height:100dvh; border-radius:0 }
  .top,.content { padding:12px }
  .workspace .top h2 { font-size:17px }
  .impact { gap:6px }
  .impact div { font-size:13px; padding:4px }
  .impact strong { font-size:20px }
  .product { grid-template-columns:1fr 1fr; font-size:13px; padding:8px }
  .product b { grid-column:2; grid-row:1; text-align:right }
  .slice { font-size:13px; padding:6px; gap:3px; grid-template-columns:2.3fr 1fr 1fr 1fr 1fr }
  .buttons { gap:6px }
  button { font-size:13px; padding:8px }
  .slice.titles { display:grid }
}
</style>
