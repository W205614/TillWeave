<script setup lang="ts">
import { onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { request, RequestError, type Scope, type Store } from './api'
import { lostAccess, stamp, windowLabel, type Alert, type Report } from './report'

const kinds = { assigned:'分派给我', overdue:'任务逾期', day:'次日可复盘', week:'下周同日可复盘' }
export type Notice = Pick<Report,'day'|'baselineDay'|'source'|'start'|'end'> & {
  store:Store; alert:Alert; kind:keyof typeof kinds; version:number; readAt:string|null; deadline:string|null
}
type Page = {authorized:Store[]; unread:number; items:Notice[]; more:boolean}
const { scope } = defineProps<{ scope:Scope }>()
const emit = defineEmits<{expired:[]; visit:[item:Notice]}>()
const endpoint = 'companies/'+scope.company+'/notices'
const page = ref(0)
const data = shallowRef<Page>()
const open = ref(false)
const busy = ref(false)
const error = ref('')
let pending:AbortController|undefined
function fail(e:unknown,signal:AbortSignal) {
  if (signal.aborted) return
  data.value = undefined
  if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
  else error.value = e instanceof RequestError && e.status===404
    ? '提醒已失效，请刷新通知。' : '无法核对通知，请刷新重试。'
}

async function load(index=0) {
  pending?.abort()
  const {signal} = pending = new AbortController()
  busy.value = true
  error.value = ''
  try {
    const result = await request<Page>(endpoint+'?page='+index,{signal})
    if (signal.aborted) return
    if (lostAccess(data.value?.authorized ?? scope.stores,result.authorized)) return emit('expired')
    data.value = result
    page.value = index
  } catch (e) { fail(e,signal) }
  finally { if (!signal.aborted) busy.value = false }
}
async function visit(item:Notice, detail:boolean) {
  const {signal} = pending = new AbortController()
  busy.value = true
  try {
    const {token} = await request<{token:string}>('csrf',{signal})
    const path = `${endpoint}/${item.alert.id}/${item.version}/${item.kind}/read?requestId=${crypto.randomUUID()}`
    const current = await request<Notice>(path,{signal,method:'POST',headers:{'X-CSRF-TOKEN':token}})
    if (signal.aborted || !data.value) return
    const {items,unread} = data.value
    data.value = {...data.value,items:items.map(n=>n===item ? current : n),unread:item.readAt ? unread : unread-1}
    if (detail) emit('visit',current)
  } catch (e) { fail(e,signal) }
  finally { if (!signal.aborted) busy.value = false }
}
defineExpose({refresh:()=>load(page.value)})
onMounted(() => load())
onUnmounted(() => pending?.abort())
</script>

<template>
  <section aria-label="站内通知" class="notices">
    <button class="switch" :aria-expanded="open" :disabled="busy" @click="open=!open; if (open) load()">
      站内通知 <b v-if="data">{{ data.unread }} 未读</b>
    </button>
    <p v-if="error" role="alert">{{ error }} <button class="switch" @click="load()">刷新通知</button></p>
    <div v-if="open && !error" class="panel" :aria-busy="busy">
      <button class="switch" :disabled="busy" @click="load()">刷新通知</button>
      <small>打开或刷新时核对当前状态 · 北京时间</small>
      <template v-if="data">
        <p v-if="!data.items.length">当前页没有有效通知</p>
        <div v-for="n in data.items" :key="n.alert.id+n.kind+n.version" class="notice">
          <button class="link" :disabled="busy" @click="visit(n,true)">
            <b>{{ kinds[n.kind] }} · {{ n.store.name }}</b>
            <small>{{ n.day }} · {{ windowLabel(n) }} · {{ n.source }}</small>
            <small v-if="n.deadline && n.alert.status!=='RESOLVED'">截止 {{ stamp(n.deadline) }}</small>
          </button>
          <small v-if="n.readAt">已读</small>
          <button v-else class="switch" :disabled="busy" @click="visit(n,false)">标为已读</button>
        </div>
        <nav v-if="data.more || page" aria-label="通知分页">
          <button class="switch" :disabled="busy || !page" @click="load(page-1)">上一页</button>
          第 {{ page+1 }} 页
          <button class="switch" :disabled="busy || !data.more" @click="load(page+1)">下一页</button>
        </nav>
      </template>
    </div>
  </section>
</template>
<style scoped>
.notices {display:inline-block;max-width:100%}
.notices:has(.panel) {display:block}
.panel {margin:10px 0}
.notice {display:flex;align-items:center;gap:12px;border-top:1px solid #dde0eb}
.link {text-align:left;flex:1;min-width:0;background:white;color:#3837aa;padding:12px 0;overflow-wrap:anywhere}
.link:hover {text-decoration:underline}
.link small {display:block;margin-top:4px;color:#49506a}
</style>
