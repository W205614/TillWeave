<script setup lang="ts">
import { onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { downloadCsv, request, RequestError, type Scope } from './api'
import DailyTargets from './DailyTargets.vue'
import TaskBoard from './TaskBoard.vue'
import FollowUp from './FollowUp.vue'
import DeclineHistory from './DeclineHistory.vue'
import {
  conclusions, progress, lostAccess, money, windowLabel, stamp, status,
  type EvidenceTarget, type InquirySelection, type Published, type Report, type Row, type WindowDirectory
} from './report'
import InquiryCard from './InquiryCard.vue'
import Investigation from './Investigation.vue'
import MetricGuide from './MetricGuide.vue'
import Trend from './Trend.vue'
import DailyReport from './DailyReport.vue'
import PeriodReports from './PeriodReports.vue'
import WindowPicker from './WindowPicker.vue'

const { scope } = defineProps<{ scope: Scope }>()
const emit = defineEmits<{ expired: [] }>()
const board = ref<InstanceType<typeof TaskBoard>>()
const report = shallowRef<Report>()
const selected = shallowRef<Row>()
const restored = shallowRef<InquirySelection>()
const conflict = ref(false)
const evidence = shallowRef<EvidenceTarget>()
const decline = shallowRef<Row>()
const choices = shallowRef(scope.stores)
const loading = ref(false)
const error = ref('')
const day = ref('')
const source = ref('')
const picker = ref(false)
const daily = ref(false)
const period = ref(false)
const periodWindow = ref(false)
const periodView = ref<InstanceType<typeof PeriodReports>>()
const notice = ref('')
const store = ref('')
let appliedStore = ''
const start = ref('')
const end = ref('')
const filters = ref(false)
const guide = ref(false)
const exporting = ref(false)
let pending: AbortController | undefined

function updateStatus(id:string,status:string,owner:string|null,version:number) {
  const alert = report.value?.rows.find(row=>row.alert?.id===id)?.alert
  if (alert && report.value) {
    Object.assign(alert, {status,owner,version})
    report.value = {...report.value,rows:report.value.rows.slice()}
  }
}

async function download() {
  const selectedReport = report.value
  if (!selectedReport || exporting.value) return
  exporting.value = true
  error.value = ''
  try {
    await downloadCsv(`companies/${scope.company}/exports/${selectedReport.trace}`,
      `TillWeave-${selectedReport.day}.csv`,()=>report.value===selectedReport)
  } catch (e) {
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else if (e instanceof RequestError && e.status===404) {
      if (report.value===selectedReport) error.value = '导出范围或快照已失效，请重新查询'
    }
    else error.value = '导出失败，请重试'
  } finally {
    exporting.value = false
  }
}

function useWindow(item: Pick<Published,'day'|'start'|'end'|'source'>) {
  day.value = item.day
  start.value = item.start
  end.value = item.end
  source.value = item.source
}

function choose(item: Published, location: string) {
  picker.value = daily.value = false
  store.value = location
  useWindow(item)
  refresh()
}

async function inquiryConflict(status: number) {
  conflict.value = true
  // A 404 can mean either an evicted snapshot or a store no longer in scope.
  if (status!==404) return
  const signal = pending!.signal
  try {
    const now = await request<Scope>(`companies/${scope.company}/scope`,{signal})
    if (!signal.aborted && (now.role!==scope.role || lostAccess(choices.value,now.stores))) emit('expired')
  } catch {
    if (!signal.aborted) emit('expired')
  }
}

async function refreshInquiry(selection?: InquirySelection) {
  const id = selected.value?.store.id
  selected.value = undefined
  store.value = appliedStore
  useWindow(report.value!)
  const data = await refresh()
  if (!data || !id) return
  const row = data.rows.find(r=>r.store.id===id)
  if (!row || row.difference===null) {
    notice.value = '原门店两期暂不可比，请核对数据状态后再调查。'
    return
  }
  restored.value = selection
  selected.value = row
}

async function refresh(mode: 'latest' | 'today' | 'manual' = 'manual') {
  pending?.abort()
  conflict.value = false
  restored.value = undefined
  report.value = undefined
  loading.value = true
  error.value = ''
  notice.value = ''
  const base = `companies/${scope.company}/overview`
  const controller = pending = new AbortController()
  const { signal } = controller
  try {
    const query = new URLSearchParams()
    if (store.value) query.set('store',store.value)
    if (mode !== 'manual') {
      const list = await request<WindowDirectory>(`${base}/windows?${query}`, { signal })
      if (signal.aborted) return
      if (lostAccess(choices.value,list.authorized)) return emit('expired')
      choices.value = list.authorized
      if (!choices.value.length) {
        notice.value = '当前没有可访问的门店。'
        return
      }
      const latest = list.windows[0]
      if (!latest || latest.day !== list.today) {
        notice.value = `今天（${list.today}）所选门店暂无已发布时段。`
        if (!latest || mode === 'today') {
          day.value = list.today
          filters.value = true
          notice.value += latest ? '可按来源和时段查询缺口。' : '暂无历史发布记录，可手动输入查询条件。'
          return
        }
        notice.value += '下方显示最近的历史时段。'
      }
      useWindow(latest)
    }
    query.set('source',source.value)
    query.set('start',start.value)
    query.set('end',end.value)
    if (day.value) query.set('day',day.value)
    const data = await request<Report>(`${base}?${query}`, { signal })
    if (signal.aborted) return
    if (lostAccess(choices.value,data.authorized)) return emit('expired')
    day.value = data.day
    appliedStore = store.value
    choices.value = data.authorized
    report.value = data
    filters.value = false
    return data
  } catch (e) {
    if (signal.aborted) return
    if (e instanceof RequestError) {
      if ([401,403,404].includes(e.status)) return emit('expired')
      if (e.status === 400) {
        filters.value = true
        error.value = '请检查日期、时段和来源，结束须晚于开始，或填 00:00 表示次日零点'
        return
      }
    }
    error.value = '总览暂时无法加载，请重新查询'
  } finally {
    if (!signal.aborted) loading.value = false
  }
}
onMounted(() => refresh('latest'))
onUnmounted(() => {
  pending?.abort()
  report.value = undefined
})
</script>

<template>
  <DailyReport v-if="daily" :scope="scope" :store="store" @back="daily=false; refresh()"
    @expired="emit('expired')" @choose="choose"/>
  <PeriodReports v-if="period" v-show="!periodWindow" ref="periodView" :scope="scope"
    @expired="emit('expired')" @back="period=false;refresh('latest')"
    @choose="(item,id)=>{periodWindow=true;choose(item,id)}"/>
  <div v-if="!daily && (!period || periodWindow)" class="overview">
    <header>
      <h2>经营总览</h2>
      <button class="switch export" v-if="report?.canExport" @click="download" :disabled="exporting">导出 CSV</button>
      <button class="filter-toggle" :aria-expanded="filters" @click="filters = !filters">筛选</button>
    </header>
    <DailyTargets v-if="scope.canPublishTargets" :scope="scope" @expired="emit('expired')"/>
    <TaskBoard ref="board" :scope="scope" @expired="emit('expired')" @updated="updateStatus"/>
    <div class="shortcuts">
      <button v-if="periodWindow" class="switch" :disabled="loading" @click="periodWindow=false;periodView?.resume()">返回周期报表</button>
      <button v-else class="switch" :disabled="loading" @click="period=true">周期报表</button>
      <button class="switch" :disabled="loading" @click="daily=true">门店日报</button>
      <button class="switch" :disabled="loading" @click="picker=true">选择已发布时段</button>
      <button class="switch" :disabled="loading" @click="refresh('today')">查看今天</button>
      <button class="switch" :disabled="loading" @click="refresh('latest')">最近时段</button>
    </div>
    <WindowPicker v-if="picker" :company="scope.company" :stores="choices" :store="store" :day="day"
                  @choose="choose" @close="picker=false" @expired="emit('expired')"/>
    <form class="controls" :class="{ expanded: filters }" :inert="loading" @submit.prevent="refresh()">
      <label>营业日<input type="date" v-model="day"></label>
      <label>门店<select v-model="store">
        <option value="">全部授权门店</option>
        <option v-for="s in choices" :key="s.id" :value="s.id">{{ s.name }}</option>
      </select></label>
      <label>开始<input type="time" step="1" v-model="start" required></label>
      <label>结束{{ end === '00:00' || end === '00:00:00' ? '（次日）' : '' }}<input type="time" step="1" v-model="end" required></label>
      <label>来源<input v-model="source" required pattern="[A-Za-z0-9_\-]{1,80}" maxlength="80"></label>
      <button type="submit">{{ loading ? '查询中…' : '查询' }}</button>
    </form>
    <p v-if="loading" aria-live="polite">正在获取经营数据…</p>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="notice && !loading" class="as-of" role="status">{{ notice }}</p>
    <template v-if="report">
      <p v-if="report.overLimit" class="gap">门店数超过导出上限，请缩小范围</p>
      <div class="summary">
        <strong>可比门店 {{ report.comparable }}/{{ report.rows.length }}</strong>
        <span>已授权 {{ report.authorized.length }} 家 · {{ report.day }} 对比 {{ report.baselineDay }}</span>
        <span>{{ windowLabel(report) }} · 北京时间 · {{ report.source }}</span>
        <button class="metric-link" @click="guide=true">指标中心</button>
      </div>
      <p v-if="report.phase !== 'ended'" class="panel empty">
        {{ report.phase === 'scheduled' ? '时段尚未开始' : '时段进行中' }}，不推算整段销售。可查询两期都已完整交付的已结束时段。
      </p>
      <FollowUp v-else :rows="report.rows" @open="decline=$event"/>
      <MetricGuide v-if="guide" :company="scope.company" :definition="report.definition"
                   @close="guide=false" @expired="emit('expired')"/>
      <template v-if="report.current && report.baseline">
        <div class="metrics">
          <article class="panel net">
            <div>净销售额</div>
            <strong>{{ money(report.current.net) }}</strong>
            <div :class="{ loss: Number(report.difference) < 0 }">
              {{ money(report.difference) }}
              {{ report.percent === null ? '基准非正，暂无变化率' : '（' + report.percent + '%）' }}
            </div>
          </article>
          <article class="panel">
            <div>支付成交额</div>
            <strong>{{ money(report.current.paid) }}</strong>
            <small>上周 {{ money(report.baseline.paid) }}</small>
          </article>
          <article class="panel">
            <div>成功退款额</div>
            <strong :class="{ loss: Number(report.current.refund) > Number(report.baseline.refund) }">
              {{ money(report.current.refund) }}
            </strong>
            <small>上周 {{ money(report.baseline.refund) }}</small>
          </article>
          <article class="panel">
            <div>支付订单数</div>
            <strong>{{ report.current.orders }} <small>笔</small></strong>
            <small>客单价 {{ money(report.current.ticket) }}</small>
          </article>
        </div>
        <Trend :key="report.trace" :report="report"/>
      </template>
      <article v-else-if="report.phase === 'ended'" class="panel empty">暂无可比门店，暂不能计算变化。请核对下方两期的数据状态。</article>
      <article class="panel locations">
        <header><h2>门店对比</h2><small>按差额绝对值排序</small></header>
        <div class="grid titles">
          <span>门店</span><span>本期净销售</span><span>上周净销售</span><span>差额</span><span>数据状态与告警</span>
        </div>
        <div v-for="row in report.rows" :key="row.store.id" class="grid entry">
          <strong>
            <button class="inspect" v-if="row.difference !== null" @click="selected = row">{{ row.store.name }}</button>
            <template v-else>{{ row.store.name }}</template>
          </strong>
          <span data-label="本期">{{ money(row.current?.amounts?.net) }}</span>
          <span data-label="上周">{{ money(row.baseline?.amounts?.net) }}</span>
          <b :class="{loss: Number(row.difference)<0}" data-label="差额">{{ money(row.difference) }}</b>
          <div>
            <span v-if="report.phase !== 'ended'" class="gap">{{ report.phase === 'scheduled' ? '未开始' : '进行中' }} · 上周{{ status(row.baseline) }}</span>
            <span v-else-if="row.difference !== null" class="ok">两期完整</span>
            <span v-else class="gap">本期{{ status(row.current) }} · 上周{{ status(row.baseline) }}，暂不能比较</span>
            <details v-if="row.current || row.baseline">
              <summary>数据集覆盖</summary>
              <div v-if="row.current">本期 · {{ row.current.coverage }}</div>
              <div v-if="row.baseline">上周 · {{ row.baseline.coverage }}</div>
            </details>
            <button v-if="row.alert" class="decline" @click="decline=row">
              净销售下降 · {{ conclusions[row.alert.conclusion] }} · {{ progress[row.alert.status] }}
            </button>
          </div>
        </div>
        <p v-if="!report.rows.length">当前没有可访问的门店</p>
      </article>
      <InquiryCard v-if="report.phase === 'ended' && (report.rows.length>1 || report.rows[0]?.difference===null)"
                   :key="report.trace" :company="scope.company" :report="report"
                   :conflict="conflict" @conflict="inquiryConflict"
                   @locate="evidence=$event" @refresh="refreshInquiry()" @expired="emit('expired')"/>
      <DeclineHistory v-if="decline?.alert" :alert="decline.alert" :row="decline" :report="report"
                      :company="scope.company" @close="decline=undefined" @expired="emit('expired')"
                      @updated="(s,o,v)=>{updateStatus(decline!.alert!.id,s,o,v);board?.refresh()}" @refresh="decline=undefined; refresh()"/>
      <Investigation v-if="selected" :row="selected" :report="report" :company="scope.company"
                     :restored="restored" :conflict="conflict" @conflict="inquiryConflict"
                     @handle="decline=selected; selected=restored=undefined" @locate="evidence=$event" @refresh="refreshInquiry"
                     @close="selected=restored=undefined" @expired="emit('expired')"/>
      <Investigation v-if="evidence" :row="evidence.row" :report="report" :company="scope.company"
                     :target="evidence" @close="evidence=undefined" @expired="emit('expired')"/>
      <details>
        <summary>口径 v{{ report.definition }} · {{ stamp(report.refreshed) }} 刷新</summary>
        两期仅合计相同的可比门店。净销售额为支付成交额减成功退款额，均按成功时间记入。客单价为支付成交额除以去重支付订单数。
        <div v-for="row in report.rows" :key="row.store.id">
          {{ row.store.name }} · 本期 {{ row.current && stamp(row.current.published) }} {{ row.current?.version ?? '未发布' }}
          · 上周 {{ row.baseline && stamp(row.baseline.published) }} {{ row.baseline?.version ?? '未发布' }}
        </div>
        查询编号 {{ report.trace }}
      </details>
    </template>
  </div>
</template>

<style>
.overview { margin-top:20px; font-size:15px; font-variant-numeric:tabular-nums }
.workspace .overview h2 { margin:0; font-size:24px }
.shortcuts { display:flex; gap:8px; flex-wrap:wrap; margin-top:14px }
.shortcuts button { font-size:14px; padding:10px 12px }
.as-of { color:#934705; margin:14px 0; font-size:14px }
.controls { display:flex; width:100%; gap:12px; flex-wrap:wrap; align-items:end; margin-top:16px }
.controls label { margin:0; color:#545b72; font-size:14px; flex:auto; min-width:0 }
.controls input,.controls select { font:inherit; font-weight:400; font-size:15px; height:44px; padding:0 10px; color:#191d31;
  display:block; background:white; margin-top:4px; border-radius:8px; border:1px solid #ced2e1; width:100% }
.controls input:not([type]) { max-width:140px }
.controls button,.filter-toggle { margin:0; padding:10px 24px; width:auto; height:44px; background:#514ee3; color:white }
.filter-toggle { display:none }
.export { margin-left:auto }
.summary { display:flex; align-items:center; flex-wrap:wrap; margin:16px 0; gap:6px 18px; color:#525a73; font-size:14px }
.summary strong { color:#403dcc; border-radius:6px; background:#e8e7ff; padding:6px 10px }
.metric-link { color:#403dcc; padding:10px 0; background:transparent; text-decoration:underline }
.panel { background:white; border:1px solid #e4e7f1; padding:20px; border-radius:12px; margin-bottom:16px }
.metrics { display:grid; grid-template-columns:repeat(4,minmax(0,1fr)); gap:16px }
.metrics strong { display:block; font-size:clamp(26px,2.35vw,40px); letter-spacing:-.8px; line-height:1.22; margin:8px 0 }
.metrics .net { border-color:#c6c6ff; background:linear-gradient(115deg,#fff,#f1f1ff) }
.metrics .net strong { color:#403dcc }
.loss { color:#b13832 }
.overview small,details,.titles { color:#5d657b; font-size:14px; font-weight:400 }
.workspace .panel h2 { font-size:18px }
.grid { display:grid; grid-template-columns:1fr 1fr 1fr 1fr 2fr; gap:12px; align-items:center; padding:13px 8px }
.titles { background:#f5f6fa; margin-top:14px }
.entry + .entry { border-top:1px solid #edf0f6 }
.inspect { color:#403dcc; background:#f1f0ff; padding:10px 14px; min-height:44px; text-decoration:underline }
.decline { color:#403dcc; background:none; min-height:44px; padding:8px; text-decoration:underline }
.ok { color:#13705a; background:#e3f7f1; border-radius:6px; padding:4px 8px; font-size:14px }
.gap,.empty { color:#934705; font-size:14px }
summary { cursor:pointer; padding:6px 0 }
@media(max-width:1120px) {
  .metrics { grid-template-columns:repeat(2,minmax(0,1fr)); gap:12px; margin-bottom:12px }
  .metrics .panel { margin:0 }
}
@media(max-width:1023px) {
  .filter-toggle { display:block }
  .controls { display:none }
  .controls.expanded { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)) }
  .controls input:not([type]) { max-width:none }
}
@media(max-width:767px) {
  .overview { margin-top:12px; font-size:14px }
  .shortcuts button { padding:10px 8px; font-size:13px }
  .workspace .overview h2 { font-size:20px }
  .workspace .panel h2 { font-size:16px }
  .panel { padding:14px; margin-bottom:12px }
  .summary { margin:10px 0 14px; font-size:13px }
  .metrics { gap:8px }
  .metrics strong { font-size:24px }
  .metrics .panel { padding:12px }
  .net div:last-child,.overview small { font-size:12px }
  .titles { display:none }
  .entry { grid-template-columns:repeat(3,1fr); padding:16px 0; gap:8px }
  .entry strong,.entry div { grid-column:1/-1 }
  .entry [data-label]::before { content:attr(data-label); display:block; color:#5d657b; font-weight:400; font-size:12px }
}
</style>
