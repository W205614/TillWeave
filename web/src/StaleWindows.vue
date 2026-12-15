<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError } from './api'
import { stamp } from './report'

const props = defineProps<{ company:string; store?:string }>()
const emit = defineEmits<{ expired:[] }>()
interface Pending { store:string; source:string; start:string; end:string; definition:number }
const rows = ref<Pending[]>([])
const busy = ref(false)
const failed = ref(false)
const page = ref(0)
let active = true
async function load(index=0) {
  busy.value = true
  failed.value = false
  rows.value = []
  try {
    const params = new URLSearchParams({page:String(index)})
    if (props.store) params.set('store',props.store)
    const result = await request<Pending[]>('companies/'+props.company+'/organization/stale-windows?'+params)
    if (!active) return
    rows.value = result
    page.value = index
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else failed.value = true
  } finally {
    busy.value = false
  }
}
onMounted(()=>load())
onUnmounted(()=>{active=false})
</script>

<template>
  <header>
    <h3>待重算窗口</h3>
    <button class="switch" :disabled="busy" @click="load()">刷新范围</button>
  </header>
  <p v-if="busy">正在核对…</p>
  <p role="alert" v-else-if="failed">无法读取待重算范围，请刷新。</p>
  <p v-else-if="!rows.length">当前未查到待重算窗口</p>
  <template v-else>
    <p v-if="!store">列出本企业全部待重算窗口，包含其他输入变更引起的过期记录。</p>
    <p>以下窗口的输入已更新，请有重算权的数据管理员在“窗口重算”处理。</p>
    <ul>
      <li v-for="(row,i) in rows.slice(0,20)" :key="i">
        <strong>{{ row.store }} · {{ row.source }} · 口径 {{ row.definition }}</strong>
        <span>{{ stamp(row.start) }} – {{ stamp(row.end) }}</span>
      </li>
    </ul>
  </template>
  <header v-if="page || rows.length>20">
    <button class="switch" :disabled="busy || !page" @click="load(page-1)">上一页</button>
    第 {{ page+1 }} 页
    <button class="switch" :disabled="busy || rows.length<=20" @click="load(page+1)">下一页</button>
  </header>
</template>
<style scoped>
li { flex-wrap:wrap;gap:6px 16px }
</style>
