<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { request, RequestError } from './api'
import { datasets as names, money, stamp } from './report'

const props = defineProps<{ path:string; store:string; job:{ id:string } }>()
const emit = defineEmits<{ expired: [] }>()
type Dataset = {
  received:number; expected:number; rows:number; missing:string[]; late:boolean; checkedFen?:string
}
type Snapshot = {
  id:string; created:string; state:'waiting'|'succeeded'
  result:{ deadline?:string; datasets?:Partial<Record<keyof typeof names,Dataset>>; missing:string[] }
}
type Receipts = { checked:string; original:Snapshot; latest:Snapshot }
const open = ref(false)
const data = ref<Receipts>()
const error = ref(false)
const receipts = computed(() => {
  if (!data.value) return []
  const { original, latest } = data.value
  return latest.id===original.id ? [original] : [latest,original]
})

watch([open, () => props.job], async (_,_previous,cleanup) => {
  data.value = undefined
  error.value = false
  if (!open.value) return
  const controller = new AbortController()
  cleanup(() => controller.abort())
  try {
    const response = await request<Receipts>(props.path+'/'+props.job.id+'/receipts?store='+props.store,
      { signal:controller.signal })
    if (!controller.signal.aborted) data.value = response
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) return emit('expired')
    error.value = true
  }
})

function groups(datasets:NonNullable<Snapshot['result']['datasets']>) {
  return (Object.keys(names) as (keyof typeof names)[]).map(key => ({ key, name:names[key], item:datasets[key] }))
}

function timing(item:Dataset, receipt:Snapshot) {
  if (!item.missing.length) return item.late ? '迟到' : '按时'
  const latest = data.value!.latest.id===receipt.id
  const overdue = latest ? Date.parse(data.value!.checked)>Date.parse(receipt.result.deadline!) : item.late
  return overdue ? '已过截止仍缺片' : '待补'
}

function amount(fen:string) {
  const digits = fen.padStart(3,'0')
  return money(digits.slice(0,-2)+'.'+digits.slice(-2))
}
</script>

<template>
  <details @toggle="open=($event.target as HTMLDetailsElement).open">
    <summary>数据集回执与补传进度</summary>
    <p v-if="error" role="alert">暂时无法查询，请重新打开回执。</p>
    <div v-else-if="!data">正在核对分片…</div>
    <template v-else>
      <div class="receipt" v-for="receipt in receipts" :key="receipt.id">
        <b>{{ receipt.id===data.latest.id ? '最新状态' : '原回执' }} · {{ receipt.state==='waiting' ? '未入账' : '已入账' }}</b>
        <small>受理 {{ stamp(receipt.created) }}</small>
        <template v-if="receipt.result.datasets && receipt.result.deadline">
          <small>交付截止 {{ stamp(receipt.result.deadline) }}（北京）</small>
          <div class="dataset" v-for="{key,name,item} in groups(receipt.result.datasets)" :key="key">
            <strong>{{ name }}</strong>
            <div v-if="item">
              {{ item.received }}/{{ item.expected }} 片 · {{ timing(item,receipt) }}
              <div v-if="item.missing.length">缺少 {{ item.missing.join('、') }}</div>
              <div v-if="item.received">
                {{ item.rows || item.missing.length ? '已验 '+item.rows+' 行' : '已确认零笔' }}
                <span v-if="item.checkedFen"> · 核对额 {{ amount(item.checkedFen) }}（未入账）</span>
              </div>
            </div>
            <span v-else>{{ key==='inventory' ? '未接入' : '未交' }}</span>
          </div>
        </template>
        <div v-else>历史回执未记录逐项信息{{ receipt.result.missing.length ? ' · 缺少 '+receipt.result.missing.join('、') : '' }}</div>
      </div>
    </template>
  </details>
</template>

<style scoped>
summary { color:#403dcc; cursor:pointer }
.receipt { margin-top:10px; padding:12px; background:#f6f7ff; border-radius:10px }
small { display:block; color:#60677d }
.dataset { display:grid; grid-template-columns:54px 1fr; margin-top:8px; padding-top:8px; border-top:1px solid #dbdef0 }
</style>
