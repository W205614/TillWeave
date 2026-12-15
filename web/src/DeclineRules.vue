<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue'
import { request, post, RequestError } from './api'

interface Rule { id:string; effectiveOn:string; dropBps:number; minOrders:number }
interface Schedule { today:string; earliest:string; rules:Rule[] }
const props = defineProps<{company:string}>()
const emit = defineEmits<{ expired:[] }>()
const path = 'companies/'+props.company+'/decline-rules'
const schedule = ref<Schedule>()
const date = ref('')
const percent = ref(20)
const minimum = ref(30)
const error = ref('')
const saved = ref('')
const busy = ref(false)
let active = true

async function load(save = false) {
  busy.value = true
  error.value = saved.value = ''
  try {
    const result = save ? await post<Schedule>(path,new URLSearchParams({
      previous:schedule.value!.rules[0]!.id, effectiveOn:date.value,
      dropBps:String(Math.round(percent.value*100)),minOrders:String(minimum.value)
    })) : await request<Schedule>(path)
    if (!active) return
    if (save) saved.value = '已安排新规则，'+date.value+' 起生效'
    schedule.value = result
    date.value = result.earliest
    percent.value = result.rules[0]!.dropBps / 100
    minimum.value = result.rules[0]!.minOrders
  } catch (e) {
    if (!active) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = e instanceof RequestError && e.status===409
      ? '规则或已发布窗口发生变化，请刷新后核对最新生效日。'
      : '未能确认规则，请刷新核对。'
  } finally {
    busy.value = false
  }
}
onMounted(() => load())
onUnmounted(() => { active = false })
</script>

<template>
  <div class="overview">
    <header><h2>净销售下降告警</h2><button class="switch" :disabled="busy" @click="load()">刷新规则</button></header>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="saved" role="status">{{ saved }}</p>
    <template v-if="schedule">
      <p>适用于本企业全部门店。与上周同一营业时段比较，两期须可比且基准净销售为正。</p>
      <div class="panel">
        <div v-for="(rule,i) in schedule.rules" :key="rule.id" class="rule">
          <strong>{{ rule.effectiveOn > schedule.today ? '待生效' : i && schedule.rules[i-1]!.effectiveOn <= schedule.today ? '历史' : '当前' }}</strong>
          <span>{{ rule.effectiveOn === '0001-01-01' ? '初始规则' : rule.effectiveOn+' 起' }}</span>
          下降 ≥ {{ rule.dropBps/100 }}% · 基准 ≥ {{ rule.minOrders }} 单
        </div>
      </div>
      <h2>安排新规则</h2>
      <form @submit.prevent="load(true)">
        <label>生效营业日（北京时间）<input v-model="date" type="date" required :min="schedule.earliest" max="9999-12-31"></label>
        <label>下降幅度下限（%）<input v-model.number="percent" type="number" min="0.01" max="100" step="0.01" required></label>
        <label>基准支付订单下限<input v-model.number="minimum" type="number" min="1" max="2147483647" required></label>
        <p>只可追加到最新规则及已发布窗口之后。请核对日期与门槛，保存后无法直接覆盖。</p>
        <button :disabled="busy" type="submit">保存生效安排</button>
      </form>
    </template>
  </div>
</template>
<style scoped>
.rule {display:flex;flex-wrap:wrap;gap:6px 16px;padding:10px 0}
.rule strong,[role=status] {color:#403dcc}
form p {margin-bottom:0;font-size:14px}
</style>
