<script setup lang="ts">
import { ref, onMounted, onUnmounted, computed } from 'vue'
import Handling from './Handling.vue'
import { request, RequestError } from './api'
import { conclusions, money, windowLabel, stamp, type Alert, type Report, type Row } from './report'

interface Evidence {
  revision:number; conclusion:string; recorded:string; effectiveOn:string
  dropBps:number; minOrders:number; current:string; baseline:string
  net:string|null; priorNet:string|null; priorOrders:number|null; definition:number
  latestRevision:number; latestConclusion:string
}
const { company, row, report, alert, focus } = defineProps<{company:string; row:Pick<Row,'store'>; report:Pick<Report,'day'|'baselineDay'|'start'|'end'|'source'>; alert:Alert; focus?:string}>()
const emit = defineEmits<{ close:[]; expired:[]; refresh:[]; updated:[status:string,owner:string|null,version:number] }>()
const dialog = ref<HTMLDialogElement>()
const controller = new AbortController()
const history = ref<Evidence[]>([])
const busy = ref(false)
const error = ref('')
const changed = computed(() => {
  const newest = history.value[0]
  return newest && (newest.latestRevision !== alert.revision || newest.latestConclusion !== alert.conclusion)
})

async function load() {
  busy.value = true
  error.value = ''
  const last = history.value.at(-1)
  try {
    const entries = await request<Evidence[]>(`companies/${company}/declines/${alert.id}/evidence`+
      (last ? '?before='+last.revision : ''), {signal:controller.signal})
    if (last && entries[0]) {
      history.value[0]!.latestRevision = entries[0].latestRevision
      history.value[0]!.latestConclusion = entries[0].latestConclusion
    }
    history.value.push(...entries)
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = '证据加载失败，请重试'
  } finally { busy.value = false }
}
onMounted(() => { dialog.value?.showModal(); load() })
onUnmounted(() => controller.abort())
</script>

<template>
  <dialog ref="dialog" aria-labelledby="decline" @close="emit('close')">
    <header>
      <h2 id="decline">{{ row.store.name }} · 净销售下降</h2>
      <button class="switch" @click="dialog?.close()">返回总览</button>
    </header>
    <div>{{ report.day }} · {{ windowLabel(report) }} 北京时间</div>
    <small>对照 {{ report.baselineDay }} 同时段 · {{ report.source }}</small>
    <p v-if="changed" role="alert">证据或数据状态已变化，请刷新总览。
      <button class="switch" @click="emit('refresh')">刷新总览</button>
    </p>
    <template v-else>
      <h3>系统结论 · {{ conclusions[alert.conclusion] }}</h3>
      <p v-if="alert.conclusion==='pending'">数据仍需补齐或重算，下方为历史发布记录。</p>
      <article v-for="e in history" :key="e.revision">
        <header><strong>证据 #{{ e.revision }} · {{ conclusions[e.conclusion] }}</strong><small>{{ stamp(e.recorded) }}</small></header>
        <div>本期 {{ money(e.net) }} · 上周 {{ money(e.priorNet) }}（{{ e.priorOrders ?? '—' }} 单）</div>
        <div>下降至少 {{ e.dropBps/100 }}% · 基准至少 {{ e.minOrders }} 单且净额为正</div>
        <details>
          <summary>核对版本</summary>
          <div>口径 v{{ e.definition }} · {{ e.effectiveOn==='0001-01-01' ? '初始规则' : e.effectiveOn+' 起生效' }}</div>
          <div>本期 {{ e.current }}</div><div>上周 {{ e.baseline }}</div>
        </details>
      </article>
      <Handling v-if="history.length" :alert="alert" :company="company" :store="row.store.name"
                :day="report.day" :start="report.start" :focus="focus" @expired="emit('expired')"
                @refresh="emit('refresh')" @updated="(s,o,v)=>emit('updated',s,o,v)"/>
      <p v-if="error" role="alert">{{ error }}</p>
      <button v-if="error || (history.at(-1)?.revision ?? 1)>1" class="switch" :disabled="busy" @click="load">
        {{ error ? '重试' : '较早证据' }}
      </button>
      <p v-if="busy">正在加载证据…</p>
    </template>
  </dialog>
</template>

<style scoped>
dialog { border:0; border-radius:14px; width:min(640px,95vw); padding:0 22px 22px; color:#191d31;
  max-height:92dvh; overscroll-behavior:contain; overflow-wrap:anywhere }
dialog::backdrop { background:#171b316e }
dialog > header { position:sticky; top:0; background:white; padding:20px 0 14px }
button { flex-shrink:0 }
article {border-top:1px solid #e0e3ed;padding:16px 0;font-size:15px;line-height:1.9}
article header {flex-wrap:wrap;gap:4px}
details,small {color:#60677d}
summary {color:#403dcc;cursor:pointer;padding:8px 0}
h3 {font-size:16px}
</style>
