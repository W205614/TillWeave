<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError, type Store } from './api'

const props = defineProps<{ company:string; kind:'regions'|'stores' }>()
const emit = defineEmits<{ expired:[] }>()
const chosen = defineModel<Store[]>({required:true})
const label = props.kind==='regions' ? '区域' : '门店'
const term = ref('')
const page = ref(0)
const entries = ref<Store[]>([])
const error = ref('')
const busy = ref(false)
let active = true

async function load(index = 0) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  entries.value = []
  try {
    const params = new URLSearchParams({page:String(index),q:term.value})
    const rows = await request<Store[]>('companies/'+props.company+'/organization/'+props.kind+'?'+params)
    if (!active) return
    entries.value = rows
    page.value = index
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = '读取失败，请重新查找。'
  } finally {
    busy.value = false
  }
}
function toggle(entry:Store) {
  const i = chosen.value.findIndex(row => row.id===entry.id)
  if (i<0) chosen.value.push(entry)
  else chosen.value.splice(i,1)
}
onMounted(() => load())
onUnmounted(() => { active = false })
</script>

<template>
  <fieldset>
    <legend>{{ label }}范围 · 已选 {{ chosen.length }}</legend>
    <div class="select">
      <input type="search" v-model.trim="term" :aria-label="'查找'+label" :placeholder="label+'编码或名称'"
        maxlength="100" :disabled="busy" @keydown.enter.prevent="load()">
      <button type="button" class="switch" :disabled="busy" @click="load()">查找</button>
    </div>
    <p role="alert" v-if="error">{{ error }}</p>
    <p v-else-if="busy">读取中…</p>
    <p v-else-if="!entries.length">未找到{{ label }}</p>
    <div class="options">
      <label v-for="row in entries.slice(0,20)" :key="row.id">
        <input type="checkbox" :checked="chosen.some(s=>s.id===row.id)" @change="toggle(row)">
        {{ row.code }} · {{ row.name }}
      </label>
    </div>
    <div class="select" v-if="page || entries.length>20">
      <button type="button" class="switch" :disabled="!page || busy" @click="load(page-1)">上一页</button>
      第 {{ page+1 }} 页
      <button type="button" class="switch" :disabled="entries.length<=20 || busy" @click="load(page+1)">下一页</button>
    </div>
  </fieldset>
</template>
<style scoped>
fieldset { min-width:0;border:1px solid #e2e5f0;border-radius:8px;margin:16px 0 }
.select { display:flex;align-items:center;gap:10px }
.select input { min-width:0;margin:0;padding:8px }
.select button { width:auto;margin:0;padding:9px 12px }
.options { display:grid;grid-template-columns:repeat(auto-fit,minmax(min(180px,100%),1fr));max-height:220px;overflow:auto }
label { margin:8px 0;padding:5px }
input[type=checkbox] { display:inline-block;width:auto;margin:0 }
</style>
