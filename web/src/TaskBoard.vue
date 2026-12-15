<script setup lang="ts">
import { onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { request, RequestError, type Scope, type Store } from './api'
import { lostAccess, money, progress, stamp, windowLabel, type Alert, type Report } from './report'
import DeclineHistory from './DeclineHistory.vue'
import Notices, {type Notice} from './Notices.vue'

type Task = Pick<Report,'day'|'baselineDay'|'source'|'start'|'end'> & {
  store:Store; alert:Alert; difference:string; today:boolean
  deadline:string|null; overdue:boolean; needsAssignment:boolean
  firstComplete:string|null; nextDay:boolean; nextWeek:boolean
}
const { scope } = defineProps<{ scope:Scope }>()
const emit = defineEmits<{expired:[]; updated:[id:string,status:string,owner:string|null,version:number]}>()
const tabs = {open:'全部未结',today:'今日未结',past:'过去未结',review:'可复盘'}
const expanded = ref(scope.role==='MANAGER')
const bucket = ref<keyof typeof tabs>('open')
const day = ref('')
const store = ref('')
const owner = ref('')
const status = ref('')
type Page = {authorized:Store[];items:Task[];more:boolean}
const result = shallowRef<Page>()
const selected = shallowRef<Task|Notice>()
const notices = ref<InstanceType<typeof Notices>>()
const page = ref(0)
const busy = ref(false)
const error = ref('')
let pending:AbortController|undefined

async function load(index=0) {
  if (!expanded.value) return
  pending?.abort()
  const controller = pending = new AbortController()
  const params = new URLSearchParams({bucket:bucket.value,page:String(index),owner:owner.value})
  if (day.value) params.set('day',day.value)
  if (store.value) params.set('store',store.value)
  if (status.value && bucket.value!=='review') params.set('status',status.value)
  error.value = ''
  busy.value = true
  try {
    const data = await request<Page>(
      'companies/'+scope.company+'/declines/tasks?'+params,{signal:controller.signal})
    if (controller.signal.aborted) return
    if (lostAccess(result.value?.authorized ?? scope.stores,data.authorized)) return emit('expired')
    result.value = data
    page.value = index
  } catch (e) {
    if (controller.signal.aborted) return
    result.value = undefined
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = '工作台暂时不可用，请刷新重试'
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}

function sync(state:string,login:string|null,version:number) {
  emit('updated',selected.value!.alert.id,state,login,version)
  refresh()
}

function refresh() {
  notices.value?.refresh()
  load(page.value)
}
defineExpose({refresh})
onMounted(() => load())
onUnmounted(() => pending?.abort())
</script>

<template>
  <div class="board">
    <button class="switch" :aria-expanded="expanded" @click="expanded=!expanded; load(page)">
      跨日工作台 {{ expanded ? '−' : '+' }}
    </button>
    <Notices v-if="scope.canHandle" ref="notices" :scope="scope" @expired="emit('expired')"
      @visit="selected=$event"/>
    <div class="panel" v-if="expanded" :aria-busy="busy">
      <small>{{ scope.role==='MANAGER' ? '本人负责及本店可接手的未分派告警' : '授权范围内的有效告警' }} · 北京时间</small>
      <nav aria-label="任务分类">
        <button v-for="(label,key) in tabs" :key="key" :aria-pressed="bucket===key"
          @click="bucket=key; load()">{{ label }}</button>
      </nav>
      <form @submit.prevent="load()">
        <label>告警日期<input v-model="day" type="date"></label>
        <label>任务门店<select v-model="store">
          <option value="">全部授权</option>
          <option v-for="s in result?.authorized ?? scope.stores" :value="s.id" :key="s.id">{{ s.name }} · {{ s.code }}</option>
        </select></label>
        <label>负责人账号<input v-model.trim="owner" maxlength="64" placeholder="全部，* 查未分派"></label>
        <label v-if="bucket!=='review'">处理状态<select v-model="status">
          <option value="">全部未结</option><option value="OPEN">待核实</option><option value="CONFIRMED">已确认</option>
        </select></label>
        <button>刷新任务</button>
      </form>
      <div v-if="error" role="alert">{{ error }}</div>
      <small v-else-if="busy">正在更新任务…</small>
      <template v-else-if="result">
        <p v-if="!result.items.length">当前条件下没有任务</p>
        <button v-for="task in result.items" class="task" :key="task.alert.id" @click="selected=task">
          <span><b>{{ task.store.name }} · {{ task.source }}</b>
            <small>{{ task.today?'今日 ':'' }}{{ task.day }} · {{ windowLabel(task) }}</small></span>
          <span>{{ task.alert.owner ?? '未分派' }} · {{ progress[task.alert.status] }}
            <small v-if="task.needsAssignment">负责人已失权 · 待转派</small>
            <small v-if="task.deadline && !task.firstComplete">{{ task.overdue?'已逾期 · ':'' }}截止 {{ stamp(task.deadline) }}</small>
            <small v-if="task.firstComplete">{{ task.nextDay?'D+1 观察 ':'' }}{{ task.nextWeek?'D+7 对照 ':'' }}首个完整时段 {{ task.firstComplete }}</small>
          </span>
          <b class="loss">{{ money(task.difference) }} ›</b>
        </button>
        <nav v-if="page || result.more" aria-label="任务分页">
          <button :disabled="!page" @click="load(page-1)">上一页</button>第 {{ page+1 }} 页
          <button :disabled="!result.more" @click="load(page+1)">下一页</button>
        </nav>
      </template>
    </div>
    <DeclineHistory v-if="selected" :company="scope.company" :row="selected" :report="selected"
      :alert="selected.alert" :focus="'kind' in selected ? selected.kind : undefined"
      @close="selected=undefined" @updated="sync" @expired="emit('expired')"
      @refresh="selected=undefined; refresh()"/>
  </div>
</template>

<style scoped>
.board {margin:14px 0}
.panel {margin:10px 0}
nav {display:flex;align-items:center;flex-wrap:wrap;gap:8px;margin:12px 0}
nav button {padding:10px;color:#42449b;background:#f2f3fa}
nav button[aria-pressed=true] {background:#42449b;color:white}
form {display:grid;width:100%;grid-template-columns:repeat(auto-fit,minmax(min(150px,100%),1fr));gap:10px;align-items:end;margin-bottom:12px}
label,form button {margin:0;min-width:0}
input,select,form button {display:block;width:100%;height:44px;font:inherit;padding:8px;border-radius:8px}
input,select {border:1px solid #c9cddd;background:white;margin-top:6px}
.task {display:grid;grid-template-columns:1fr 1fr auto;align-items:center;text-align:left;gap:10px;width:100%;background:white;color:#34368a;border-top:1px solid #e2e5f0;border-radius:0;padding:14px 0;overflow-wrap:anywhere}
.task:hover {background:#f5f6fb}
.task small {display:block}
@media(max-width:760px) { .task {grid-template-columns:1fr auto} .task span:first-child {grid-column:1/-1} }
</style>
