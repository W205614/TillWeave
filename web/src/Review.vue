<script setup lang="ts">
import { onMounted, onUnmounted, nextTick, ref } from 'vue'
import { request, RequestError } from './api'
import { money, stamp } from './report'

interface Observation { start:string; state:string; version:string|null; net:string|null; change:string|null }
interface Review {
  version:number; evidence:number; definition:number; effectiveAt:string
  originalNet:string; updatedNet:string|null
  nextDay:Observation; nextWeek:Observation; firstComplete:Observation|null
}
const {company,alert,version,revision,focus} = defineProps<{
  company:string; alert:string; version:number; revision:number; focus?:string
}>()
const emit = defineEmits<{expired:[]; refresh:[]}>()
const result = ref<Review>()
const panel = ref<HTMLElement>()
const error = ref('')
const controller = new AbortController()
const reasons:Record<string,string> = {
  before_effective:'窗口始于措施生效前，不计入观察',waiting:'等待发布',
  incomplete:'数据不全或不可比',stale:'输入变化，等待重算',complete:'完整'
}
onMounted(async () => {
  try {
    result.value = await request<Review>(
      `companies/${company}/declines/${alert}/review?version=${version}&revision=${revision}`,
      {signal:controller.signal})
    if (focus==='day' || focus==='week') {
      await nextTick()
      panel.value?.querySelector('.target')?.scrollIntoView({block:'center'})
    }
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = '复盘数据已变化或暂不可用。'
  }
})
onUnmounted(() => controller.abort())
</script>
<template>
  <div class="review" ref="panel">
    <strong>措施复盘</strong>
    <p v-if="error" role="alert">{{ error }}<button class="switch" @click="emit('refresh')">刷新总览</button></p>
    <p v-else-if="!result">读取观察窗口…</p>
    <template v-else>
      <div>措施 #{{ result.version }} · 生效 {{ stamp(result.effectiveAt) }} 北京时间</div>
      <div>原证据 #{{ result.evidence }} · 当日净销售 {{ money(result.originalNet) }} · 最新 {{ money(result.updatedNet) }}</div>
      <div class="observation" :class="{target:(focus==='day' && o===result.nextDay) || (focus==='week' && o===result.nextWeek)}"
           v-for="(o,label) in {'次日观察':result.nextDay,'下周同日':result.nextWeek}" :key="label">
        <strong>{{ label }} · {{ reasons[o.state] }}</strong>
        <div>{{ stamp(o.start) }} 起 · 同一营业时段</div>
        <div v-if="o.net!==null">{{ money(o.net) }} · 较当日最新净销售 {{ money(o.change) }}</div>
        <details v-if="o.version"><summary>观察版本</summary>口径 v{{ result.definition }} · {{ o.version }}</details>
      </div>
      <div>生效后首个完整时段 · {{ result.firstComplete
        ? stamp(result.firstComplete.start)+' 起 '+money(result.firstComplete.net) : '等待完整数据' }}</div>
      <small>只展示同期变化，不能据此推算措施净收益。</small>
    </template>
  </div>
</template>
<style scoped>
.review {margin:14px 0;padding:16px;border-radius:10px;background:#f4f6fc}
.observation.target {border-left:3px solid #514ee3;padding-left:10px}
.observation {padding:12px 0;border-top:1px solid #dfe3f1;margin-top:10px}
small {display:block;margin-top:8px}
</style>
