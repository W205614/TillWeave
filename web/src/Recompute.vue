<script setup lang="ts">
import { ref, onMounted, onUnmounted } from 'vue'
import { post, request, RequestError, type Scope } from './api'
import { stamp } from './report'

const { scope } = defineProps<{ scope: Scope }>()
const emit = defineEmits<{ expired: [] }>()
const states: Record<string,string> = {
  queued: '排队中', running: '正在重算', failed: '重算失败，请检查权限或联系管理员',
  succeeded: '重算完成', stale: '输入有变，等待重新计算'
}
type Publication = {
  version: string; store: string; source: string; start: string; end: string
  stale: boolean; job: string | null; state: string | null
}
const windows = ref<Publication[]>([])
const store = ref('')
const page = ref(0)
const busy = ref(false)
const error = ref('')
const path = 'companies/'+scope.company+'/recomputations'
const controller = new AbortController()
let timer: number

async function refresh(next = page.value, version?: string) {
  if (busy.value) return
  clearTimeout(timer)
  busy.value = true
  error.value = ''
  if (next !== page.value) windows.value = []
  try {
    if (version) await post(path+'/'+version)
    const query = new URLSearchParams({ page:String(next) })
    if (store.value) query.set('store',store.value)
    const data = await request<Publication[]>(path+'?'+query,{ signal:controller.signal })
    page.value = next
    windows.value = data
    if (data.some(w => w.state==='queued' || w.state==='running')) {
      timer = window.setTimeout(() => refresh(),2000)
    }
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) return emit('expired')
    error.value = '无法获取最新状态，请刷新重试'
  } finally {
    busy.value = false
  }
}
onMounted(() => refresh())
onUnmounted(() => {
  clearTimeout(timer)
  controller.abort()
})
</script>

<template>
  <div class="overview">
    <header><h2>窗口重算</h2><button class="switch" :disabled="busy" @click="refresh()">刷新</button></header>
    <label>选择门店
      <select v-model="store" :disabled="busy" @change="windows=[]; refresh(0)">
        <option value="">全部授权门店</option>
        <option v-for="s in scope.stores" :key="s.id" :value="s.id">{{ s.name }}</option>
      </select>
    </label>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!windows.length">{{ busy ? '正在加载…' : '尚无已发布的窗口' }}</p>
    <article class="panel" v-for="w in windows.slice(0,20)" :key="w.version">
      <header>
        <strong>{{ w.store }} · {{ w.source }}</strong>
        <button class="switch" :disabled="busy || w.state==='queued' || w.state==='running'"
                @click="refresh(page,w.version)">重算</button>
      </header>
      <div>{{ stamp(w.start) }} – {{ stamp(w.end).slice(-8) }} · 北京时间</div>
      <div :class="{gap:w.stale}">{{ w.stale ? '输入已变，需重算' : '当前输入已发布' }}</div>
      <div v-if="w.state" role="status">最近任务 · {{ states[w.state] }}</div>
      <details>
        <summary>查看编号</summary>
        版本 {{ w.version }}
        <div v-if="w.job">任务 {{ w.job }}</div>
      </details>
    </article>
    <header v-if="page || windows.length>20">
      <button class="switch" :disabled="busy || !page" @click="refresh(page-1)">上一页</button>
      第 {{ page+1 }} 页
      <button class="switch" :disabled="busy || windows.length<=20" @click="refresh(page+1)">下一页</button>
    </header>
  </div>
</template>

<style scoped>
select { font:inherit; padding:10px; border-radius:8px; border:1px solid #ccd1dc; max-width:100%; margin:0 0 20px 8px }
.panel div { color:#555c70; margin-top:8px; font-size:14px }
.panel div.gap { color:#934705 }
.panel [role=status] { color:#403dcc }
</style>
