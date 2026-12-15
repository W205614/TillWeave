<script setup lang="ts">
import StoreCalendar from './StoreCalendar.vue'
import PrimarySources from './PrimarySources.vue'
import Readiness from './Readiness.vue'
import Catalog from './Catalog.vue'
import Members from './Members.vue'
import { onMounted, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError, type Store } from './api'

interface Entry extends Store { region: string | null; statisticsStart: string | null }
const props = defineProps<{company:string}>()
const emit = defineEmits<{ expired:[] }>()
const path = 'companies/'+props.company+'/organization/'
const calendar = ref<Store>()
const sources = ref<Store>()
const products = ref(false)
const readiness = ref(false)
const members = ref(false)
const kind = ref<'regions'|'stores'>('regions')
const query = ref('')
const page = ref(0)
const entries = ref<Entry[]>([])
const busy = ref(false)
const error = ref('')
const message = ref('')
const edit = ref<'region'|'store'|'start'>()
const parent = ref<Entry>()
const code = ref('')
const name = ref('')
const date = ref('')
const confirmation = ref('')
let requestId = ''
let active = true

function begin(action?: typeof edit.value, entry?: Entry) {
  edit.value = action
  parent.value = entry
  code.value = name.value = date.value = confirmation.value = ''
  error.value = message.value = ''
}

function preview() {
  error.value = ''
  requestId = crypto.randomUUID()
  const target = parent.value ? parent.value.code+' · '+parent.value.name : ''
  confirmation.value = edit.value==='start'
    ? target+' 将从 '+date.value+' 起纳入周期统计。登记后不能修改。'
    : (edit.value==='region' ? '新增区域 ' : '在 '+target+' 新增门店 ')+code.value+' · '+name.value
}

async function load(tab = kind.value, index = 0, search = query.value, save = false) {
  if (busy.value) return
  busy.value = true
  error.value = message.value = ''
  try {
    if (save) {
      const start = edit.value==='start'
      const route = start ? 'stores/'+parent.value!.id+'/statistics-start'
        : edit.value==='store' ? 'regions/'+parent.value!.id+'/stores' : 'regions'
      tab = edit.value==='region' ? 'regions' : 'stores'
      search = start ? parent.value!.code : code.value
      try {
        await postJson(path+route,start ? {requestId,date:date.value} : {requestId,code:code.value,name:name.value})
        if (!active) return
        begin()
        message.value = start ? '统计起始日已登记 · 版本 1' : '已创建 '+search+' · 版本 1'
      } catch (e) {
        if (!(e instanceof RequestError) || e.status!==409) throw e
        begin()
        error.value = '编码已存在或登记已变化，请核对最新记录。'
      }
    } else begin()
    kind.value = tab
    query.value = search
    page.value = index
    entries.value = []
    const params = new URLSearchParams({page:String(index),q:search})
    const result = await request<Entry[]>(path+tab+'?'+params)
    if (active) entries.value = result
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = edit.value ? '未能确认保存结果，请核对输入或重试。' : '未能读取列表，请重新查询。'
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
onUnmounted(() => { active = false })
</script>

<template>
  <Members v-if="members" :company="company" @expired="emit('expired')" @back="members=false; load()"/>
  <StoreCalendar v-else-if="calendar" :company="company" :store="calendar" @expired="emit('expired')"
    @back="calendar=undefined; load(kind,page)"/>
  <PrimarySources v-else-if="sources" :company="company" :store="sources" @expired="emit('expired')"
    @back="sources=undefined; load(kind,page)"/>
  <Readiness v-else-if="readiness" :company="company" @expired="emit('expired')" @back="readiness=false; load(kind,page)"/>
  <Catalog v-else-if="products" :company="company" @expired="emit('expired')" @back="products=false; load(kind,page)"/>
  <div v-else class="org">
    <header>
      <h2>组织管理</h2>
      <button class="switch" :disabled="busy" @click="begin('region')">新增区域</button>
    </header>
    <p role="alert" v-if="error">{{ error }}</p>
    <p role="status" v-if="message">{{ message }}</p>
    <form class="edit" v-if="edit" @submit.prevent="confirmation ? load(kind,0,query,true) : preview()">
      <template v-if="!confirmation">
        <strong v-if="parent">{{ parent.code }} · {{ parent.name }}</strong>
        <label v-if="edit==='start'">统计起始日（北京时间）
          <input v-model="date" type="date" min="0001-01-01" max="9999-12-31" required>
        </label>
        <template v-else>
          <label>{{ edit==='region'?'区域':'门店' }}编码
            <input v-model.trim="code" required pattern="[A-Za-z0-9_\-]{1,80}" maxlength="80" placeholder="字母、数字、下划线或连字符">
          </label>
          <label>名称<input v-model.trim="name" required maxlength="100"></label>
        </template>
      </template>
      <strong v-else>{{ confirmation }}</strong>
      <div class="actions">
        <button type="submit" :disabled="busy">{{ confirmation ? '确认保存' : '核对变更' }}</button>
        <button type="button" class="switch" :disabled="busy" @click="confirmation ? confirmation='' : begin()">
          {{ confirmation ? '返回修改' : '取消' }}
        </button>
      </div>
    </form>
    <template v-else>
      <nav aria-label="组织目录">
        <button class="switch" :disabled="busy" @click="members=true">成员权限</button>
        <button class="switch" :disabled="busy" @click="products=true">商品管理</button>
        <button class="switch" :disabled="busy" @click="readiness=true">接入检查</button>
        <button class="switch" :aria-pressed="kind==='regions'" :disabled="busy" @click="load('regions',0,'')">区域</button>
        <button class="switch" :aria-pressed="kind==='stores'" :disabled="busy" @click="load('stores',0,'')">门店</button>
      </nav>
      <form class="search" @submit.prevent="load()">
        <input type="search" v-model.trim="query" aria-label="编码或名称" placeholder="查找编码或名称" maxlength="100" :disabled="busy">
        <button :disabled="busy">查询</button>
      </form>
      <p v-if="busy">正在查询…</p>
      <p v-else-if="!entries.length && !error">{{ kind==='regions'?'未找到区域，可先新增区域。':'未找到门店，请从所属区域新增门店。' }}</p>
      <ul>
        <li v-for="entry in entries.slice(0,20)" :key="entry.id">
          <div>
            <strong>{{ entry.code }} · {{ entry.name }}</strong>
            <small v-if="entry.region">{{ entry.region }}　统计起始日 {{ entry.statisticsStart ?? '待核' }}</small>
          </div>
          <button class="switch" v-if="kind==='regions'" @click="begin('store',entry)">新增门店</button>
          <button class="switch" v-else-if="!entry.statisticsStart" @click="begin('start',entry)">登记起始日</button>
          <button class="switch" v-if="kind==='stores'" @click="calendar=entry">营业日历</button>
          <button class="switch" v-if="kind==='stores'" @click="sources=entry">主来源</button>
        </li>
      </ul>
      <nav v-if="page || entries.length>20" aria-label="组织翻页">
        <button class="switch" :disabled="busy || !page" @click="load(kind,page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="busy || entries.length<=20" @click="load(kind,page+1)">下一页</button>
      </nav>
    </template>
  </div>
</template>
<style scoped>
.org { max-width:760px }
.workspace .org h2 { margin:24px 0 }
.org p { margin:16px 0 }
[role=status] { color:#403dcc }
nav { flex-wrap:wrap }
nav,.search,.actions { display:flex;align-items:center;gap:12px }
.search { width:100%;margin-top:16px }
.search input { margin:0;min-width:0 }
.edit { background:white;border:1px solid #e2e5f0;padding:24px;border-radius:12px;width:min(100%,520px) }
.edit label:first-child { margin-top:0 }
.actions { margin-top:24px }
.org form button { margin:0;padding:12px 18px;white-space:nowrap;width:auto }
[aria-pressed=true] { background:#514ee3;color:white }
li { justify-content:space-between;flex-wrap:wrap }
li small { display:block;color:#60677d;margin-top:4px }
</style>
