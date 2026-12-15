<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { downloadCsv, request, RequestError, type Scope, type Store } from './api'
import { lostAccess, stamp, type Published } from './report'
import { status, type Details } from './daily'
import { amount, gaps, rate, target, type Calendar, type Period, type RegionRow, type Report } from './period'
import DailyReport from './DailyReport.vue'

const props = defineProps<{scope:Scope}>()
const emit = defineEmits<{expired:[];back:[];choose:[item:Published,store:string]}>()
const path = 'companies/'+props.scope.company+'/periods'
const shop = ref('')
const period = ref<Period>('DAY')
const date = ref('')
const choices = shallowRef(props.scope.stores)
const report = shallowRef<Report>()
const selected = shallowRef<Store>()
const calendar = shallowRef<Calendar>()
const detail = shallowRef<Details>()
const busy = ref(false)
const error = ref('')
const page = ref(0)
const pageSize = 20
const regionPage = ref(0)
const opened = shallowRef<RegionRow>()
const members = computed(()=>{
  const ids = new Set(opened.value?.stores)
  return report.value?.stores.map(item=>item.store).filter(store=>ids.has(store.id))
})
const controller = new AbortController()
const signal = controller.signal
let listPosition = 0
let calendarPosition = 0
let detailPosition = 0

function reset() {
  report.value = selected.value = calendar.value = detail.value = undefined
  page.value = regionPage.value = 0
  opened.value = undefined
  error.value = ''
}

async function run(operation:()=>Promise<void>, exporting=false) {
  busy.value = true
  error.value = ''
  try {
    await operation()
  } catch(e) {
    if (signal.aborted) return
    if (e instanceof RequestError) {
      if ([401,403].includes(e.status)) return emit('expired')
      if (e.status===404) {
        reset()
        try {
          const now = await request<Scope>('companies/'+props.scope.company+'/scope',{signal})
          if (now.role!==props.scope.role || lostAccess(choices.value,now.stores)) return emit('expired')
          error.value = '报表快照已失效，请重新查询。'
        } catch {
          if (!signal.aborted) emit('expired')
        }
        return
      }
      if (e.status===413) {
        error.value = exporting ? '导出范围超限，请选择更少门店。' : '查询超过 3,100 个门店日，请选择一家门店或更短的周期。'
        return
      }
      if (e.status===400) {
        error.value = '日期超出支持范围，请调整周期。'
        return
      }
    }
    error.value = exporting ? '导出失败，请重试。' : '未能读取报表，请重试。'
  } finally {
    busy.value = false
  }
}

function read<T>(url:string, show:(data:T)=>void) {
  return run(async ()=>{
    const data = await request<T>(url,{signal})
    if (!signal.aborted) show(data)
  })
}

function download() {
  const snapshot = report.value
  if (!snapshot || busy.value) return
  return run(()=>downloadCsv(path+'/'+snapshot.trace+'/export',
    `TillWeave-${snapshot.period}-${snapshot.start}-${snapshot.end}.csv`,
    ()=>!signal.aborted && report.value===snapshot),true)
}

function query() {
  reset()
  const params = new URLSearchParams({period:period.value})
  if (shop.value) params.set('store',shop.value)
  if (date.value) params.set('day',date.value)
  return read<Report>(path+'?'+params, data=>{
    if (lostAccess(choices.value,data.authorized)) return emit('expired')
    choices.value = data.authorized
    if (!date.value) date.value = data.today
    report.value = data
  })
}

function restore(position:number) {
  nextTick(()=>window.scrollTo(0,position))
}

function openCalendar(store:Store, index=0) {
  if (!selected.value) listPosition = window.scrollY
  read<Calendar>(path+'/'+report.value!.trace+'/stores/'+store.id+'?page='+index, data=>{
    selected.value = store
    calendar.value = data
    restore(0)
  })
}

function openDay(day:string, resume=false) {
  if (!resume) calendarPosition = window.scrollY
  const resource = path+'/'+report.value!.trace+'/stores/'+selected.value!.id
  detail.value = undefined
  read<Details>(resource+'/days/'+day, data=>{
    detail.value = data
    restore(resume ? detailPosition : 0)
  })
}

function inspect(item:Published, store:string) {
  detailPosition = window.scrollY
  emit('choose',item,store)
}
defineExpose({ resume:()=>openDay(detail.value!.day,true) })
onMounted(query)
onUnmounted(()=>controller.abort())
</script>

<template>
  <div class="period-report">
    <DailyReport v-if="detail" :scope="scope" :snapshot="detail" @choose="inspect" @expired="emit('expired')"
      @back="detail=undefined;restore(calendarPosition)" />
    <template v-else-if="report && selected && calendar">
      <header>
        <h2>{{ selected.code }} · {{ selected.name }}</h2>
        <button class="switch" :disabled="busy" @click="selected=calendar=undefined;error='';restore(listPosition)">返回汇总</button>
      </header>
      <p>{{ report.start }} 至 {{ report.end }} · 北京时间 · 日历按当日区域展示</p>
      <ul class="period-days" :inert="busy">
        <li v-for="row in calendar.days" :key="row.day">
          <div><strong>{{ row.day }}</strong><small>{{ row.region?.name ?? '区域待核' }}</small></div>
          <div>{{ row.day>report.today && row.status==='ONGOING' ? '计划营业' : status[row.status] }}
            <small v-if="row.conflict" class="reason">已发目标与停业日历冲突</small></div>
          <div><span v-if="row.day<=report.today">净销售 {{ amount(row.net) }}</span>
            <small>目标 {{ amount(row.target) }}<span v-if="row.targetRevision"> · 版本 {{ row.targetRevision }}</span></small>
          </div>
          <button v-if="row.day<=report.today" class="switch" :aria-label="'查看 '+row.day" @click="openDay(row.day)">查看日报</button>
        </li>
      </ul>
      <nav v-if="calendar.pages>1">
        <button class="switch" :disabled="busy || !calendar.page" @click="openCalendar(selected,calendar.page-1)">上一页</button>
        {{ calendar.page+1 }} / {{ calendar.pages }}
        <button class="switch" :disabled="busy || calendar.page+1===calendar.pages" @click="openCalendar(selected,calendar.page+1)">下一页</button>
      </nav>
    </template>
    <template v-else>
      <header>
        <h2>周期报表</h2>
        <button class="switch" @click="emit('back')">返回总览</button>
      </header>
      <form :inert="busy" @input="reset" @submit.prevent="query">
        <label>报表周期
          <select v-model="period" :disabled="busy"><option value="DAY">日报</option><option value="WEEK">周报</option><option value="MONTH">月报</option></select>
        </label>
        <label>周期日期（北京时间）<input v-model="date" type="date" :disabled="busy" min="0002-01-01" max="9999-12-31" required></label>
        <label>报表门店
          <select v-model="shop" :disabled="busy">
            <option value="">所有授权门店</option>
            <option v-for="s in choices" :key="s.id" :value="s.id">{{ s.code }} · {{ s.name }}</option>
          </select>
        </label>
        <button :disabled="busy">查询报表</button>
      </form>
      <p v-if="scope.role==='MANAGER' && report">
        <button class="switch" :disabled="busy" @click="date='';period='DAY';query()">本店今日</button>
        <button class="switch" :disabled="busy" @click="date='';period='WEEK';query()">本周进度</button>
      </p>
      <p v-if="report && !report.stores.length">当前没有授权门店。</p>
      <template v-else-if="report">
        <div class="period-total">
          <strong>{{ report.start }} 至 {{ report.end }} · 授权范围</strong>
          <template v-if="report.total.progress">
            <p>实际截止 {{ report.cutoff }} · 按门店日统计</p>
            <p class="coverage">
              <span>应覆盖 {{ report.total.progress.expected }}</span>
              <span>实际完整 {{ report.total.progress.complete }}</span>
              <span>已有目标 {{ report.total.progress.targeted }}</span>
              <span v-if="report.total.progress.unresolved">待核 {{ report.total.progress.unresolved }}</span>
            </p>
            <div class="numbers">
              <div>净销售 <b>{{ amount(report.total.progress.actual) }}</b></div>
              <div>{{ report.total.progress.knownTarget!==null ? '已知目标小计' : '同期目标' }} <b>{{ amount(report.total.progress.knownTarget ?? report.total.progress.target) }}</b></div>
              <div>差额 <b>{{ amount(report.total.progress.difference) }}</b></div>
              <div>达成率 <b>{{ rate(report.total.progress) }}</b></div>
            </div>
            <p v-if="!report.total.progress.expected && !report.total.progress.unresolved">累计范围内无应营业门店日。</p>
            <p v-if="gaps(report.total.progress.gaps)" class="reason">{{ gaps(report.total.progress.gaps) }}</p>
          </template>
          <p v-else>尚无已结束日，仅展示计划。</p>
          <template v-if="!report.cutoff || report.cutoff<report.end">
            <p>全期计划 · {{ target(report.total.plan) }} · 已有目标 {{ report.total.plan.targeted }} / 应覆盖 {{ report.total.plan.expected }} 门店日</p>
            <p v-if="gaps(report.total.plan.gaps)" class="reason">计划缺口 · {{ gaps(report.total.plan.gaps) }}</p>
            <p v-if="gaps(report.total.futureGaps)" class="reason">未来日 · {{ gaps(report.total.futureGaps) }}</p>
          </template>
          <small>{{ stamp(report.generated) }} · 查询编号 {{ report.trace }}</small>
          <button v-if="report.canExport" class="switch" :disabled="busy" @click="download">导出周期 CSV</button>
        </div>
        <section v-if="report.regions.length" class="regions" aria-label="区域对比">
          <h3>区域对比</h3>
          <p>仅对本次查询中授权、实际和目标均完整的区域排名。按未舍入的达成率排序，同率并列。</p>
          <ul :inert="busy">
            <li v-for="row in report.regions.slice(regionPage*pageSize,(regionPage+1)*pageSize)" :key="row.region?.id ?? ''">
              <strong>
                {{ row.region ? row.region.code+' · '+row.region.name : '区域归属待核' }}
                <small>{{ row.rank===null ? '不参评' : '第 '+row.rank+' 名' }}{{ row.region && row.limited ? ' · 仅授权范围' : '' }}</small>
              </strong>
              <div v-if="row.summary.progress">
                净销售 {{ amount(row.summary.progress.actual) }} · {{ target(row.summary.progress) }}
                <small>差额 {{ amount(row.summary.progress.difference) }} · 达成率 {{ rate(row.summary.progress) }}</small>
                <small>应覆盖 {{ row.summary.progress.expected }} · 完整 {{ row.summary.progress.complete }} · 有目标 {{ row.summary.progress.targeted }} 门店日</small>
                <small class="reason">{{ gaps(row.summary.progress.gaps) }}</small>
              </div>
              <div v-if="!report.cutoff || report.cutoff<report.end">
                全期{{ target(row.summary.plan) }}
                <small class="reason">{{ gaps(row.summary.plan.gaps) }}</small>
              </div>
              <button class="switch" :aria-expanded="opened===row" @click="opened=opened===row?undefined:row">查看门店</button>
              <div v-if="opened===row" class="region-shops">
                <small>打开全周期门店日历，逐日核对所属区域。</small>
                <button v-for="store in members" :key="store.id" class="switch" @click="openCalendar(store)">{{ store.code }} · {{ store.name }}</button>
              </div>
            </li>
          </ul>
          <nav v-if="report.regions.length>pageSize">
            <button class="switch" :disabled="busy || !regionPage" @click="regionPage--">上页区域</button>
            {{ regionPage+1 }} / {{ Math.ceil(report.regions.length/pageSize) }}
            <button class="switch" :disabled="busy || (regionPage+1)*pageSize>=report.regions.length" @click="regionPage++">下页区域</button>
          </nav>
          <h3>门店明细</h3>
        </section>
        <ul :inert="busy">
          <li v-for="item in report.stores.slice(page*pageSize,(page+1)*pageSize)" :key="item.store.id">
            <strong>{{ item.store.code }} · {{ item.store.name }}</strong>
            <div v-if="item.summary.progress">
              净销售 {{ amount(item.summary.progress.actual) }} · {{ target(item.summary.progress) }}
              <small>差额 {{ amount(item.summary.progress.difference) }} · 达成率 {{ rate(item.summary.progress) }}</small>
              <small class="reason">{{ gaps(item.summary.progress.gaps) }}</small>
            </div>
            <div v-if="!report.cutoff || report.cutoff<report.end">
              全期{{ target(item.summary.plan) }}<small class="reason">{{ gaps(item.summary.plan.gaps) }}</small>
            </div>
            <button class="switch" @click="openCalendar(item.store)">门店日历</button>
          </li>
        </ul>
        <nav v-if="report.stores.length>pageSize">
          <button class="switch" :disabled="busy || !page" @click="page--">上一页</button>
          {{ page+1 }} / {{ Math.ceil(report.stores.length/pageSize) }}
          <button class="switch" :disabled="busy || (page+1)*pageSize>=report.stores.length" @click="page++">下一页</button>
        </nav>
      </template>
    </template>
    <p v-if="busy" aria-live="polite">正在读取报表…</p>
    <p v-if="error" role="alert">{{ error }}</p>
  </div>
</template>

<style scoped>
.period-report { font-variant-numeric:tabular-nums }
.workspace .period-report h2 { margin:22px 0;font-size:23px }
form { display:flex;flex-wrap:wrap;align-items:end;gap:14px;width:100%;margin-bottom:18px }
label { flex:1;min-width:180px;margin:0 }
input,select { margin-top:6px;width:100%;padding:12px;background:white;color:#191d31;font:inherit;line-height:1.5;height:48px;border-radius:9px;border:1px solid #c9cddd }
form button { width:auto;margin:0;padding:12px 20px }
.period-total { background:white;border-radius:10px;padding:20px;border:1px solid #e2e5f0 }
p { margin:10px 0;font-size:14px }
p button { margin-right:8px }
.coverage { display:flex;flex-wrap:wrap;gap:4px 14px }
.numbers { display:grid;grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr));gap:12px;color:#60677d;font-size:14px;margin:18px 0 }
b { display:block;font-size:26px;color:#191d31 }
.numbers div:first-child b { color:#403dcc }
.reason { color:#934705 }
li { max-width:none;margin:0;border-radius:0;border-width:0 0 1px 0;flex-wrap:wrap;justify-content:space-between;gap:10px;padding:16px }
li:first-child { border-radius:10px 10px 0 0 }
li:last-child { border-radius:0 0 10px 10px }
li div { flex:1;min-width:160px }
.regions { margin:0;padding:0 }
h3 { font-size:18px;margin:24px 0 8px }
.regions strong,.region-shops button { overflow-wrap:anywhere }
.region-shops { flex-basis:100% }
.region-shops button { margin:8px 12px 0 0;max-width:100% }
li strong { min-width:160px }
small { display:block;margin-top:3px;color:#60677d }
small:empty { display:none }
nav { display:flex;align-items:center;justify-content:center;gap:12px }
@media(max-width:600px) {
  form button { width:100% }
  .period-total,li { padding:14px }
  li { font-size:14px }
  .numbers { grid-template-columns:1fr 1fr }
  b { font-size:20px }
  .period-report > ul:not(.period-days) > li > strong { width:100% }
  li div { min-width:44% }
}
</style>
