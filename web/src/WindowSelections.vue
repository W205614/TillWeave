<script setup lang="ts">
import { computed, onUnmounted, ref } from 'vue'
import { postJson, request, RequestError, type Scope } from './api'
import { status, state, label, type Interval, type Window, type Details } from './daily'
import { shanghaiTime } from './report'

interface Review extends Pick<Details,'day'|'source'|'sourceVersion'|'calendarRevision'|'selectionVersion'|'status'|'windows'|'expected'> {
  collisions:Interval[]
}
interface Preview { complete:boolean; gaps:Interval[]; conflicts:Interval[] }

const { scope } = defineProps<{scope:Scope}>()
const emit = defineEmits<{expired:[]}>()
const store = ref(scope.stores[0]?.id ?? '')
const day = ref(shanghaiTime(new Date().toISOString()).slice(0,10))
const review = ref<Review>()
const selected = ref<string[]>([])
const reason = ref('')
const preview = ref<Preview>()
const busy = ref(false)
const error = ref('')
const saved = ref('')
const requestId = ref('')
const editable = computed(()=>review.value?.status==='OVERLAP' || review.value?.status==='REVIEW')
let active = true

function clear() {
  review.value = preview.value = undefined
  selected.value = []
  error.value = saved.value = reason.value = requestId.value = ''
}
function resetPreview() {
  preview.value = undefined
  requestId.value = ''
}
function span(range:Interval) {
  const first = Date.parse(review.value!.day+'T00:00:00+08:00')
  const start = Date.parse(range.start)
  return {left:(start-first)/864000+'%',width:(Date.parse(range.end)-start)/864000+'%'}
}
function list(windows:Window[]) {
  return windows.map(label).join('、') || '无'
}
async function run(mode:'read'|'preview'|'save') {
  if (busy.value) return
  busy.value = true
  error.value = saved.value = ''
  const path = 'companies/'+scope.company+'/stores/'+store.value+'/window-selections'
  try {
    if (mode==='read') clear()
    else {
      const r = review.value!
      const input = {day:r.day,source:r.source,sourceVersion:r.sourceVersion,calendarRevision:r.calendarRevision,
        selectionVersion:r.selectionVersion,candidates:r.windows.map(w=>w.version),selected:selected.value}
      try {
        if (mode==='preview') {
          const result = await postJson<Preview>(path+'/preview',input)
          if (active) {
            preview.value = result
            requestId.value = crypto.randomUUID()
          }
          return
        }
        const receipt = await postJson<{version:number}>(path,{requestId:requestId.value,input,reason:reason.value})
        if (!active) return
        clear()
        saved.value = '核定已保存 · 版本 '+receipt.version
      } catch(e) {
        if (!active) return
        if (!(e instanceof RequestError) || e.status!==409) throw e
        clear()
        error.value = '候选或配置已变化，请核对最新窗口后重新选择。'
      }
    }
    const next = await request<Review>(path+'?day='+day.value)
    if (active) review.value = next
  } catch(e) {
    if (!active) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) emit('expired')
    else error.value = requestId.value?'未能确认核定结果，请重试或重新查询。':'未能核对窗口，请重新查询。'
  } finally {
    busy.value = false
  }
}
onUnmounted(()=>{active=false})
</script>

<template>
  <div class="decisions">
    <h2>核定重叠窗口</h2>
    <form class="filters" @submit.prevent="run('read')" @input="clear">
      <label>核定门店
        <select v-model="store" required :disabled="busy">
          <option v-for="s in scope.stores" :key="s.id" :value="s.id">{{ s.code }} · {{ s.name }}</option>
        </select>
      </label>
      <label>核定日期（北京时间）
        <input type="date" v-model="day" required min="0002-01-01" max="9999-12-31" :disabled="busy">
      </label>
      <button :disabled="busy || !store">核对覆盖</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="saved" role="status">{{ saved }}</p>
    <article v-if="review">
      <strong>{{ review.day }}　{{ status[review.status] }}</strong>
      <p>主来源 {{ review.source ?? '未配置' }} · 版本 {{ review.sourceVersion ?? '—' }}　日历修订 {{ review.calendarRevision ?? '—' }}</p>
      <p v-if="review.selectionVersion">原核定版本 {{ review.selectionVersion }}</p>
      <p>营业时间 {{ review.expected.map(label).join('、') || '—' }}</p>
      <p v-if="review.collisions.length">交叉区间 {{ review.collisions.map(label).join('、') }}</p>
      <form v-if="editable" @submit.prevent="run(preview?.complete?'save':'preview')">
        <small>从上到下依次为营业时间、各候选窗口和交叉区间。</small>
        <div class="timeline" aria-hidden="true">
          <div class="hours"><span v-for="hour in ['0','6','12','18','24']" :key="hour">{{ hour }}</span></div>
          <div class="track"><i v-for="r in review.expected" :key="r.start" :style="span(r)" /></div>
          <div class="track" v-for="w in review.windows" :key="w.version">
            <i :class="{selected:selected.includes(w.version)}" :style="span(w)" />
          </div>
          <div class="track"><i class="collision" v-for="r in review.collisions" :key="r.start" :style="span(r)" /></div>
        </div>
        <label v-for="w in review.windows" :key="w.version" class="window">
          <input v-model="selected" :value="w.version" type="checkbox" @change="resetPreview"
            :disabled="busy || w.state!=='ELIGIBLE'">
          {{ label(w) }} · {{ state[w.state] }}
        </label>
        <label>核定理由
          <textarea v-model.trim="reason" :disabled="busy" required maxlength="500" @input="resetPreview"></textarea>
        </label>
        <div v-if="preview" class="check">
          <p>纳入 {{ list(review.windows.filter(w=>selected.includes(w.version))) }}</p>
          <p>排除 {{ list(review.windows.filter(w=>!selected.includes(w.version))) }}</p>
          <p>剩余缺段 {{ preview.gaps.map(label).join('、') || '无' }}</p>
          <p>仍然交叉 {{ preview.conflicts.map(label).join('、') || '无' }}</p>
          <strong v-if="preview.complete">核定只改变全天汇总范围，保留全部原始交付与窗口。</strong>
        </div>
        <button :disabled="busy || !reason">{{ preview?.complete?'确认核定':'预览核定' }}</button>
      </form>
      <p v-for="w in editable?[]:review.windows" :key="w.version">
        {{ label(w) }} · {{ w.selected?'已纳入':review.status==='COMPLETE'?'已排除':state[w.state] }}
      </p>
    </article>
  </div>
</template>
<style scoped>
.decisions { max-width:760px }
form { width:100% }
.filters { display:flex;gap:12px;flex-wrap:wrap;align-items:end }
.filters label { flex:1;min-width:184px;margin:0 }
select,textarea { width:100%;margin-top:9px;background:white;padding:13px;border:1px solid #c9cddd;border-radius:9px;font:inherit }
textarea { min-height:80px }
form button { width:auto;margin:12px 0 0;padding:14px 20px }
article { background:white;border:1px solid #e2e5f0;border-radius:12px;padding:18px;margin:18px 0 }
article p { margin:10px 0 }
.window { display:flex;align-items:center;gap:8px;margin:12px 0 }
.window input { margin:0;width:18px;height:18px;flex:none }
.timeline { margin:18px 0 }
.hours { display:flex;justify-content:space-between;color:#5d6477;font-size:13px }
.track { position:relative;height:8px;margin-top:6px;border-radius:4px;background:#eef0f6 }
.track i { position:absolute;height:100%;border-radius:4px;background:#929cc2 }
.track:first-of-type + .track i { background:#4a5268 }
.track i.selected { background:#5148d9 }
.track i.collision { background:#ce6612 }
.check { background:#f5f6fb;padding:12px;border-radius:9px }
[role=status] { color:#403dcc }
@media(max-width:600px) {
  form button { width:100% }
  article { padding:14px;font-size:14px }
  .window { font-size:14px }
}
</style>
