<script setup lang="ts">
import { ref, onMounted, onUnmounted } from 'vue'
import { request, RequestError, type Scope } from './api'
import { money, shanghaiTime, type Published } from './report'

import { status, state, label, type Window, type Details } from './daily'

const props = defineProps<{scope:Scope;store?:string;day?:string;snapshot?:Details}>()
const emit = defineEmits<{ expired:[]; back:[]; choose:[item:Published,store:string] }>()
const day = ref(props.day || shanghaiTime(new Date().toISOString()).slice(0,10))
const location = ref(props.store || props.scope.stores[0]?.id || '')
const data = ref(props.snapshot)
const busy = ref(false)
const error = ref('')
let active = true
async function load() {
  if (busy.value || !location.value) return
  busy.value = true
  error.value = ''
  data.value = undefined
  try {
    const query = new URLSearchParams({day:day.value,store:location.value})
    const details = await request<Details>('companies/'+props.scope.company+'/overview/daily?'+query)
    if (active) data.value = details
  } catch(e) {
    if (!active) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = '未能读取日报，请重新查询。'
  } finally {
    busy.value = false
  }
}
function inspect(w:Window) {
  const d = data.value!
  emit('choose',{source:d.source!,day:d.day,start:shanghaiTime(w.start).slice(11),
    end:shanghaiTime(w.end).slice(11),stores:1},d.store.id)
}
onMounted(()=>{ if (!props.snapshot) load() })
onUnmounted(() => {active=false})
</script>

<template>
  <div class="daily">
    <header>
      <h2>门店日报</h2>
      <button class="switch" @click="emit('back')">返回</button>
    </header>
    <p v-if="snapshot">此处保留报表快照。查看时段会核对当前权限并展示最新发布数据。</p>
    <form v-else @submit.prevent="load" @input="data=undefined">
      <label>日报日期（北京时间）
        <input v-model="day" type="date" min="0002-01-01" max="9999-12-31" :disabled="busy" required>
      </label>
      <label>日报门店
        <select v-model="location" :disabled="busy" required>
          <option v-for="shop in scope.stores" :key="shop.id" :value="shop.id">{{ shop.code }} · {{ shop.name }}</option>
        </select>
      </label>
      <button :disabled="busy || !location">查询</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="busy">读取中…</p>
    <article v-else-if="data">
      <strong>{{ data.day }}　{{ data.store.code }} · {{ data.store.name }}</strong>
      <p>当日区域 {{ data.region?.name ?? '待核' }}　日历修订 {{ data.calendarRevision ?? '待核' }}　<span>统计起始日 {{ data.statisticsStart ?? '待核' }}</span></p>
      <p>主来源 {{ data.source ?? '未配置' }} <span v-if="data.sourceVersion">· 版本 {{ data.sourceVersion }}</span></p>
      <div class="result" :class="{complete:data.status==='COMPLETE'}">
        <strong>{{ status[data.status] }}</strong>
        <span v-if="data.selectionVersion"> · 核定版本 {{ data.selectionVersion }}</span>
        <div v-if="data.net!==null">
          全天净销售 <strong>{{ money(data.net) }}</strong>
          <small>支付 {{ money(data.paid) }}　退款 {{ money(data.refund) }}</small>
        </div>
        <div v-else>全天净销售 —</div>
      </div>
      <dl>
        <dt>应营业</dt><dd>{{ data.expected.map(label).join('、') || '—' }}</dd>
        <dt>可用区间</dt><dd>{{ data.covered.map(label).join('、') || '—' }}</dd>
        <dt>缺少区间</dt><dd>{{ data.gaps.map(label).join('、') || '—' }}</dd>
      </dl>
      <h3>主来源窗口</h3>
      <p v-if="!data.windows.length">无已发布窗口</p>
      <ul>
        <li v-for="w in data.windows" :key="w.version">
          <div>{{ label(w) }}<small>{{ w.selected?'已纳入':data.selectionVersion && data.status==='COMPLETE'?'已排除':state[w.state] }}</small></div>
          <button class="switch" @click="inspect(w)">查看时段</button>
        </li>
      </ul>
    </article>
    <p v-else>{{ location?'条件已修改，请查询。':'没有可查看的门店。' }}</p>
  </div>
</template>
<style scoped>
.daily { max-width:760px }
.workspace .daily h2 { margin:22px 0 }
form { display:flex;gap:12px;flex-wrap:wrap;align-items:end;width:100%;margin:16px 0 }
label { min-width:184px;flex:1;margin:0 }
select { width:100%;background:white;padding:13px;border:1px solid #c9cddd;border-radius:9px;margin-top:9px;font:inherit }
form button { width:auto;margin:0;padding:14px 20px }
article { background:white;border:1px solid #e2e5f0;border-radius:12px;padding:20px }
article p { margin:8px 0;font-size:14px }
article p span { display:inline-block }
.result { margin:16px 0;background:#fff5df;padding:16px;color:#845105;border-radius:8px }
.complete { background:#eeedff;color:#403dcc }
small { display:block;margin-top:4px }
dl { display:grid;grid-template-columns:6em 1fr;font-size:15px;gap:10px }
dd { margin:0;font-variant-numeric:tabular-nums }
li { justify-content:space-between;flex-wrap:wrap;padding:14px }
@media(max-width:600px) {
  form button { width:100% }
  article { padding:14px }
  dl { font-size:14px;grid-template-columns:5em 1fr }
  li { padding:12px;gap:8px;font-size:14px }
}
</style>
