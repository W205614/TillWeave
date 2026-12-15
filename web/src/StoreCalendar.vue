<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, postJson, RequestError, type Store } from './api'
import { shanghaiTime } from './report'
import StaleWindows from './StaleWindows.vue'

const props = defineProps<{ company:string; store:Store }>()
const emit = defineEmits<{ back:[]; expired:[] }>()
interface Shift { opens:string; closes:string }
interface Calendar { revision:number; shifts:Shift[] }
const day = ref(shanghaiTime(new Date().toISOString()).slice(0,10))
const current = ref<Calendar>()
const shifts = ref<Shift[]>([])
const closed = ref(false)
const confirmation = ref('')
const message = ref('')
const error = ref('')
const busy = ref(false)
let active = true

function preview() {
  error.value = ''
  if (!closed.value) {
    let previous = Number.NEGATIVE_INFINITY
    for (const shift of shifts.value) {
      const start = Date.parse(shift.opens+'+08:00')
      const end = Date.parse(shift.closes+'+08:00')
      const midnight = Date.parse(day.value+'T00:00:00+08:00')
      if (start>=end || start<previous || end<=midnight || start>=midnight+86400000) {
        error.value = '每班须与所选日期相交，结束晚于开始。请按时间排序且不要重叠。'
        return
      }
      previous = end
    }
    if (!shifts.value.length) {
      error.value = '请添加班次或明确勾选停业。'
      return
    }
  }
  confirmation.value = crypto.randomUUID()
}

async function load(save=false) {
  if (busy.value) return
  busy.value = true
  message.value = error.value = ''
  const path = 'companies/'+props.company+'/organization/stores/'+props.store.id+'/calendar/'+day.value
  try {
    if (save) {
      const body = { revision:current.value!.revision, shifts:closed.value ? [] : shifts.value.map(s=>({
        opens:s.opens+'+08:00', closes:s.closes+'+08:00'
      })) }
      try {
        const result = await postJson<Calendar>(path+'?requestId='+confirmation.value,body)
        message.value = '已保存修订 '+result.revision
      } catch (e) {
        if (!(e instanceof RequestError) || e.status!==409) throw e
        error.value = '日历已变化，请核对最新班次后再提交。'
      }
      if (!active) return
    }
    current.value = undefined
    confirmation.value = ''
    if (!day.value) return
    const data = await request<Calendar>(path)
    if (!active) return
    current.value = data
    closed.value = data.revision>0 && !data.shifts.length
    shifts.value = data.shifts.map(s=>({opens:shanghaiTime(s.opens),closes:shanghaiTime(s.closes)}))
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = '未能确认日历，请重试。'
  } finally {
    busy.value = false
  }
}
onMounted(()=>load())
onUnmounted(()=>{active=false})
</script>

<template>
  <div class="calendar">
    <header><h2>营业日历</h2><button class="switch" :disabled="busy" @click="emit('back')">返回门店</button></header>
    <strong>{{ store.code }} · {{ store.name }}</strong>
    <label>营业日（北京时间）
      <input type="date" min="0001-01-01" max="9999-12-31" v-model="day" :disabled="busy || !!confirmation" @change="load()">
    </label>
    <p role="alert" v-if="error">{{ error }}</p>
    <p role="status" v-if="message">{{ message }}</p>
    <p v-if="busy">正在核对日历…</p>
    <button class="switch" v-else-if="!current" :disabled="!day" @click="load()">重新读取</button>
    <form v-if="current" @submit.prevent="confirmation ? load(true) : preview()">
      <strong>{{ !current.revision?'未配置':current.shifts.length?'已配置营业班次':'已确认停业' }} · 修订 {{ current.revision }}</strong>
      <p>保存将替换当天全部班次，使本店已发布窗口待重算。跨日班次请在涉及的每一天分别登记完整起止。</p>
      <template v-if="confirmation">
        <h3>{{ day }} · {{ closed?'确认停业':'确认营业班次' }}</h3>
        <p v-for="(shift,i) in closed ? [] : shifts" :key="i">
          {{ shift.opens.replace('T',' ') }} – {{ shift.closes.replace('T',' ') }}
        </p>
      </template>
      <template v-else>
        <label><input type="checkbox" v-model="closed"> 确认当天停业</label>
        <template v-if="!closed">
          <div class="shift" v-for="(shift,i) in shifts" :key="i">
            <label>开始 {{ i+1 }}<input v-model="shift.opens" step="1" required type="datetime-local"></label>
            <label>结束 {{ i+1 }}<input v-model="shift.closes" step="1" required type="datetime-local"></label>
            <button class="switch" type="button" @click="shifts.splice(i,1)">移除班次</button>
          </div>
          <button class="switch" type="button" @click="shifts.push({opens:'',closes:''})">添加班次</button>
        </template>
      </template>
      <div class="actions">
        <button type="submit" :disabled="busy">{{ confirmation?'确认保存':'核对变更' }}</button>
        <button v-if="confirmation" type="button" class="switch" :disabled="busy" @click="confirmation=''">返回修改</button>
      </div>
    </form>
    <StaleWindows v-if="current && !busy" :company="company" :store="store.id" @expired="emit('expired')"/>
  </div>
</template>
<style scoped>
.calendar { max-width:760px }
.calendar p { margin:12px 0 }
[role=status] { color:#403dcc }
form { background:white;border:1px solid #e2e5f0;border-radius:12px;width:100%;padding:18px;margin:16px 0 }
form button { margin:12px 0 0;padding:12px 16px;width:auto }
label { margin:12px 0 0 }
input { max-width:100%;min-width:0;padding:10px }
input[type=date] { width:220px }
input[type=checkbox] { display:inline-block;width:auto;margin:0 }
.shift,.actions { display:flex;gap:6px 12px;align-items:end;flex-wrap:wrap }
.shift label { flex:1 1 220px;min-width:0 }
</style>
