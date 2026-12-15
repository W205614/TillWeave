<script setup lang="ts">
import { computed, onUnmounted, ref, shallowRef } from 'vue'
import { request, RequestError } from './api'
import Review from './Review.vue'
import Trend from './Trend.vue'
import { type EvidenceTarget, type InquirySelection, clockLabel, clockSeconds, windowLabel, stamp, type Report, type Row } from './report'

type Segment = {start:number; end:number; state:string; change:string; current:string; baseline:string}
type Fact = {label:string; value:string; observation:string|null; sku:string|null; segment:Segment|null}
type Card = {
  id:string; facts:Record<string,Fact>; nextCheck:string|null
  trace:{status:string; question:string|null; refs:string[]; requests:number}
}
const { company, report, row, selection, conflict } = defineProps<{
  company:string; report:Report; row?:Row; selection?:InquirySelection; conflict:boolean
}>()
const emit = defineEmits<{expired:[]; refresh:[]; conflict:[status:number]; locate:[target:EvidenceTarget]}>()
const endpoint = `companies/${company}/inquiries`
const questions:Record<string,string> = {
  explain:'解释这次变化', shortage:'全是缺货造成的吗？', before:'缺货前就开始掉了吗？',
  without_refund:'把退款影响扣掉，还差多少？', refund:'退款和原支付在同一天吗？',
  doubt:'肯定是退款造成的，对吗？', recovery:'采取措施后有变化吗？', coverage:'两期都完整吗？'
}
const incomplete:Record<string,string> = {
  single_store_required:'请先选择一家门店核对该问题。',
  not_configured:'未配置模型，以下仅展示已核实指标。', cancelled:'已取消调查。', timeout:'调查超时，未完成分析。',
  gap:'两期暂不可比，已停止归因。', provider:'模型服务异常，未完成分析。',
  invalid_output:'回答未通过证据校验，已隐藏未核实内容。', unavailable:'调查服务暂不可用。'
}
const checks:Record<string,string> = {
  stock_log:'对照库存变动和补货记录，核实可售时间。',
  refund_records:'按退款成功时间核对原交易和退款记录。', orders:'对比两期支付笔数与客单价。',
  observe:'待下一个完整营业时段发布后再核对变化。', none:'按下方证据核对两期明细。'
}
const card = shallowRef<Card>()
const selected = ref('')
const choices = ref(false)
const busy = ref(false)
const error = ref('')
const pending = ref('')
const cancelling = ref(false)
const notice = ref('')
const controller = new AbortController()
const { signal } = controller
const locations = row ? [row] : report.rows
function interval(start:number,end:number) {
  const offset = clockSeconds(report.start)
  return clockLabel(offset+start)+'–'+clockLabel(offset+end)
}
const scopeTitle = !row ? '当前筛选' : row.store.name+' · '+(!selection ? '整店' :
  selection.sku+' · '+(selection.from===undefined ? '全时段' : interval(selection.from,selection.until!)))
const gap = locations.some(r => r.difference === null)
const complete = computed(() => card.value?.trace.status === 'complete')
const facts = computed(() => card.value?.facts ?? {})
const shortage = computed(() => {
  const segments = Object.entries(facts.value).flatMap(([key,f]) =>
    key.startsWith('transactions.0.segment_') && f.segment ?
      [{...f.segment,range:interval(f.segment.start,f.segment.end)}] : [])
  const index = segments.findIndex(s => s.state==='缺货')
  if (index<1) return
  const before = segments.slice(0,index).find(s => s.state==='有货' && Number(s.change)<0)
  if (!before) return
  return {before, during:segments[index]}
})
const noRefundDates = computed(() => card.value?.trace.question==='refund' && card.value.nextCheck==='none')
const comparison = computed(() => {
  if (noRefundDates.value) return '两期均无成功退款，无需比对原支付日。'
  if (card.value?.trace.question === 'refund') {
    return '退款按成功日计入净销售。请分别核对两期退款日期和原支付日期。'
  }
  if (card.value?.trace.question === 'without_refund') {
    return '扣除退款影响后，支付变化为 '+facts.value['compare.0.paid'].value+' 元。'
  }
  const paid = Number(facts.value['compare.0.paid']?.value)
  const refund = Number(facts.value['compare.0.refund']?.value)
  if (card.value?.trace.question === 'recovery') return '措施前后仅作观察，不能据此认定措施收益。'
  if (paid === 0 && refund === 0) return '两期支付和退款金额均未变化。'
  if (Math.abs(refund) > Math.abs(paid)) return '退款变化较大。退款按成功时点计入，可能对应其他日期的支付。'
  return '商品贡献已包含在支付差额内，不能再加到净销售变化中。'
})
const links = computed(() => {
  const chosen = card.value?.trace.refs ?? []
  return Object.keys(facts.value).filter(k => chosen.includes(k) ||
    ['compare.0.net','compare.0.paid','compare.0.refund','coverage.0.eligible','coverage.0.focus','breakdown.0.selected'].includes(k) ||
    /^coverage\.0\.gap_|^transactions\.0\.(segment_|stock_gap|refund_day_|prior_refund_day_|no_refunds|prior_no_refunds)|^review\.0\./.test(k))
})

function location(key:string) {
  if (row) return row
  const [tool,position,field] = key.split('.')
  if (Number(position)>0) return locations[Number(position)-1]
  if (tool==='breakdown' && field.startsWith('store_')) return locations[Number(field.slice(6))-1]
  if (tool==='coverage' && field.startsWith('gap_')) {
    return locations.filter(item=>item.difference===null)[Number(field.slice(4))-1]
  }
}

function destination(key:string):EvidenceTarget|undefined {
  const row = location(key)
  if (!row || row.difference===null) return
  const [tool,,field] = key.split('.')
  const {sku,segment} = facts.value[key]
  if (tool==='review' || tool==='coverage') return
  if (sku) return {row,kind:field==='stock_gap' ? 'inventory' : 'line',sku,range:segment ?? undefined}
  if (field.startsWith('prior_')) return {row,kind:'refund',prior:true}
  if (field.startsWith('refund') || field==='returns' || field==='no_refunds') return {row,kind:'refund'}
  return {row,kind:tool==='compare' || field==='pending' ? 'payment' : 'store'}
}

const proofRows = computed(() => {
  const match = selected.value && location(selected.value)
  return match ? [match] : locations
})
const target = computed(() => selected.value ? destination(selected.value) : undefined)
const review = computed(() => selected.value.startsWith('review.') && !selected.value.endsWith('no_measure')
  ? location(selected.value)?.alert : undefined)

function display(key:string) {
  const {segment,value} = facts.value[key]
  if (!segment) return value
  return interval(segment.start,segment.end)+' · '+segment.state+'，上周 '+segment.baseline+
    ' → 本期 '+segment.current+'，变化 '+segment.change
}

async function submit<T>(path:string, body:object) {
  const {token} = await request<{token:string}>('csrf',{signal})
  return request<T>(path,{method:'POST',signal,headers:{'Content-Type':'application/json','X-CSRF-TOKEN':token},
    body:JSON.stringify(body)})
}
function failed(e:unknown) {
  if (signal.aborted) return
  card.value = undefined
  if (e instanceof RequestError) {
    if ([401,403].includes(e.status)) return emit('expired')
    if ([404,409].includes(e.status)) return emit('conflict',e.status)
  }
  error.value = '调查暂不可用，请重试。'
}
async function ask(question:string) {
  if (busy.value) return
  busy.value = true
  error.value = selected.value = notice.value = ''
  choices.value = false
  try {
    const {id} = await submit<{id:string}>(endpoint,{trace:report.trace,store:row?.store.id,selection,previous:card.value?.id})
    pending.value = id
    card.value = await submit<Card>(`${endpoint}/${id}/answer`,{question,store:row?.store.id})
  } catch (e) {
    failed(e)
    if (pending.value && !(e instanceof RequestError) && !signal.aborted) {
      error.value = '暂时无法确认本轮结果，已发出的请求仍可能计费。'
    }
  } finally {
    pending.value = ''
    busy.value = false
  }
}
async function cancel() {
  const id = pending.value
  cancelling.value = true
  try {
    await submit(endpoint+'/'+id+'/answer/cancel',{})
    if (pending.value===id) notice.value = '取消已受理，等待在途请求结束，已发送的请求仍可能计费。'
  } catch (e) {
    if (signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) return emit('expired')
    if (pending.value!==id) return
    notice.value = e instanceof RequestError && e.status===409
      ? '调查已结束，无法取消。' : '暂时无法确认取消结果，可以再次取消。'
  } finally {
    cancelling.value = false
  }
}
async function verify(key:string) {
  if (!card.value || busy.value) return
  if (selected.value === key) {
    selected.value = ''
    return
  }
  const id = card.value.id
  const [tool,position] = key.split('.')
  selected.value = ''
  busy.value = true
  try {
    const path = endpoint+'/'+id
    const checked = await request<Card>(path+'/answer',{signal})
    const evidence = await request<{facts:(Fact & {key:string})[]}>(path+'/evidence/'+tool+'?position='+position,{signal})
    const fact = evidence.facts.find(f => f.key === key.split('.')[2])
    const original = card.value.facts[key]
    const verified = checked.facts[key]
    if (!fact || !verified || [original,verified].some(f=>f.observation!==fact.observation ||
        f.sku!==fact.sku || f.label!==fact.label || f.value!==fact.value)) {
      throw new RequestError(409)
    }
    card.value = checked
    selected.value = key
  } catch (e) {
    failed(e)
  } finally {
    busy.value = false
  }
}
onUnmounted(() => controller.abort())
</script>

<template>
  <article class="inquiry" :aria-label="scopeTitle+'调查'">
    <div v-if="conflict" role="alert">
      <strong>{{ scopeTitle }} · 调查范围或证据已失效</strong>
      <p>已发出的请求仍可能计费。请等本批数据发布完成后刷新，核对新数据再提问。刷新不会自动发起调查。</p>
      <button class="first" @click="emit('refresh')">刷新调查范围</button>
    </div>
    <div v-else class="ask">
      <strong>{{ scopeTitle }} · 只读调查</strong>
      <button class="first" :disabled="busy" @click="ask(gap?'coverage':'explain')">
        {{ gap ? '核对数据缺口' : '解释这次变化' }}
      </button>
      <button v-if="row && !gap" :aria-expanded="choices" :disabled="busy" @click="choices=!choices">
        {{ card ? '继续追问' : '核对我的判断' }}
      </button>
      <button v-if="pending" :disabled="cancelling" @click="cancel">取消调查</button>
    </div>
    <small v-if="selection">商品实付按全时段，销量按所选区间。净销售、支付和退款均为整店全时段，不能与商品数据相加。</small>
    <div v-if="choices && !conflict" class="options">
      <button v-for="key in ['shortage','before','without_refund','refund','doubt','recovery']"
              :key="key" @click="ask(key)">{{ questions[key] }}</button>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="busy" aria-live="polite">{{ pending ? notice || '正在调查，最长等待 30 秒…' : '正在核对范围和版本…' }}</p>
    <div v-if="card && !pending && !conflict" class="answer" aria-live="polite">
      <strong>{{ card.trace.question ? questions[card.trace.question] : '本轮未执行' }}</strong>
      <p v-if="!complete" class="notice">{{ incomplete[card.trace.status] ?? '本轮未完成分析。' }}</p>
      <template v-else>
        <template v-if="card.trace.question!=='refund' && card.trace.question!=='recovery'">
          <p v-if="shortage">
            <b>缺货前销量已下降。</b>{{ shortage.before.range }} 有货时已比上周少卖
            {{ shortage.before.change.slice(1) }} 份，{{ shortage.during.range }} 缺货期间销量变化
            {{ shortage.during.change }} 份。缺货无法解释全部差异。
          </p>
          <p v-else-if="facts['transactions.0.stock_gap']">{{ facts['transactions.0.stock_gap'].value }}，无法据此确认缺货影响。</p>
          <p v-else-if="facts['transactions.0.segment_1']">仅凭库存和销量不能确定原因，请对照各时段的变化。</p>
        </template>
        <p>{{ comparison }}</p>
        <p v-if="card.nextCheck && !noRefundDates">下一步 · {{ checks[card.nextCheck] }}</p>
      </template>
      <small>点击事实重新核对权限和版本 · {{ report.day }} 对比 {{ report.baselineDay }}</small>
      <div v-for="key in links" :key="key">
        <button class="citation" :disabled="busy" :aria-expanded="selected===key" @click="verify(key)">
          <span>{{ location(key)?.store.name ?? '合计' }} · {{ facts[key].label }}</span>
          <b>{{ display(key) }}</b>
        </button>
        <div v-if="selected === key" class="proof">
          已核验 · {{ report.source }} · 口径 v{{ report.definition }} · 北京时间
          {{ windowLabel(report) }}
          <div v-for="item in proofRows" :key="item.store.id">
            <b>{{ item.store.name }}</b>
            <div>本期 {{ report.day }} · {{ item.current ? stamp(item.current.published)+' · '+item.current.version : '未发布' }}</div>
            <div>上周 {{ report.baselineDay }} · {{ item.baseline ? stamp(item.baseline.published)+' · '+item.baseline.version : '未发布' }}</div>
          </div>
          <div v-if="facts[key].observation">观察版本 {{ facts[key].observation }}</div>
          <Review v-if="review" :company="company" :alert="review.id" :version="review.version"
                  :revision="review.revision" @expired="emit('expired')" @refresh="emit('refresh')"/>
          <Trend v-else-if="!location(key) && ['compare.0.net','compare.0.totals'].includes(key)" :report="report"/>
          <button v-else-if="target" @click="emit('locate',target)">查看对应明细</button>
        </div>
      </div>
      <small>调查编号 {{ card.id }} · 模型请求 {{ card.trace.requests }} 次</small>
    </div>
  </article>
</template>

<style scoped>
.inquiry { background:white; border:1px solid #d6d6fa; border-radius:12px; padding:14px 18px; margin-bottom:16px;
  overflow-wrap:anywhere; font-size:14px }
.ask,.options { display:flex; flex-wrap:wrap; align-items:center; gap:8px }
.ask strong { margin-right:auto; font-size:16px }
button { color:#413ebc; background:#efeffd; padding:10px 14px; min-height:44px }
.first { background:#514ee3; color:white }
.options { margin-top:12px }
.options button { text-align:left; color:#3734a7; background:#f4f5ff; font-weight:400 }
.answer { border-top:1px solid #e4e7f1; margin-top:14px; padding-top:12px }
p { margin:10px 0; color:#333952 }
.notice { color:#934705 }
.citation { display:flex; justify-content:space-between; gap:12px; width:100%; text-align:left; border-radius:0;
  border-bottom:1px solid #edf0f6; padding:12px 0; font-weight:400; background:white }
.citation span { text-decoration:underline; min-width:30% }
.citation b { text-align:right; color:#191d31 }
.proof { padding:12px; background:#f4f5ff; font-size:13px; line-height:1.8 }
small { display:block; margin-top:10px }
@media(max-width:600px) {
  .inquiry { padding:12px }
  .ask strong { width:100% }
  .ask button { flex:1; padding:8px }
  .citation { flex-direction:column; gap:4px }
  .citation b { text-align:left }
}
</style>
