<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, shallowRef } from 'vue'
import { request, RequestError, type Scope, type Store } from './api'
import { lostAccess, stamp } from './report'
import { interval, type Gap } from './uploadPreview'
import DeliveryReceipts from './DeliveryReceipts.vue'

type Page = { authorized:Store[]; tasks:Gap[]; more:boolean }
const { scope, path, disabled } = defineProps<{ scope:Scope; path:string; disabled:boolean }>()
const emit = defineEmits<{ expired:[]; supplement:[task:Gap,origin:HTMLElement] }>()
const filters = ref({store:'',day:'',source:'',batch:'',status:''})
const result = shallowRef<Page>()
const tasks = computed(() => {
  if (!result.value) return []
  const stores = new Map(result.value.authorized.map(s=>[s.id,s]))
  return result.value.tasks.map(item => ({
    ...item, location:stores.get(item.store)!, receipt:item.job ? {id:item.job} : undefined
  }))
})
const busy = ref(false)
const error = ref('')
const page = ref(0)
let pending:AbortController|undefined
let applied = new URLSearchParams()

function apply() {
  applied = new URLSearchParams(Object.entries(filters.value).filter(([,value]) => value))
  load(0)
}

async function load(index:number):Promise<void> {
  pending?.abort()
  const controller = pending = new AbortController()
  applied.set('page',String(index))
  busy.value = true
  error.value = ''
  try {
    const data = await request<Page>(path+'/pending?'+applied,{signal:controller.signal})
    if (controller.signal.aborted) return
    if (lostAccess(scope.stores,data.authorized)) return emit('expired')
    if (index && !data.tasks.length) return load(0)
    result.value = data
    page.value = index
  } catch (e) {
    if (controller.signal.aborted) return
    result.value = undefined
    if (e instanceof RequestError && [401,403,404].includes(e.status)) return emit('expired')
    error.value = e instanceof RequestError && e.status===400
      ? '请核对日期、来源和批次格式' : '暂时无法查询待补数，请刷新重试'
  } finally {
    if (!controller.signal.aborted) busy.value = false
  }
}

function refresh() { load(page.value) }
defineExpose({refresh})
onMounted(refresh)
onUnmounted(() => pending?.abort())
</script>

<template>
  <section class="panel" aria-label="待补数" :aria-busy="busy">
    <header><h3>待补数</h3><button class="switch" :disabled="busy" @click="refresh">刷新待补数</button></header>
    <small>按交付截止排列 · 北京时间 · 仅查最新修订</small>
    <form @submit.prevent="apply">
      <label>营业日期<input v-model="filters.day" type="date"></label>
      <label>待补门店<select v-model="filters.store">
        <option value="">全部授权</option>
        <option v-for="s in scope.stores" :value="s.id" :key="s.id">{{ s.name }} · {{ s.code }}</option>
      </select></label>
      <label>来源<input v-model.trim="filters.source" placeholder="完整来源" maxlength="80"></label>
      <label>批次<input v-model.trim="filters.batch" placeholder="完整批次号" maxlength="80"></label>
      <label>交付状态<select v-model="filters.status">
        <option value="">全部待补</option><option value="overdue">已逾期</option><option value="open">未过截止</option>
      </select></label>
      <button>筛选待补数</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <small v-else-if="busy">正在核对缺片…</small>
    <template v-if="result">
      <p v-if="!result.tasks.length">当前条件下没有待补批次</p>
      <div class="task" v-for="item in tasks" :key="item.delivery">
        <div>
          <strong>{{ item.location.name }} · {{ item.location.code }} · {{ item.source }}</strong>
          <div>{{ item.batch }} · 修订 {{ item.revision }}</div>
          <small>{{ interval(item) }}</small>
        </div>
        <div>
          <span :class="{loss:item.overdue}">{{ item.overdue ? '已逾期' : '未过截止' }}</span>
          · 截止 {{ stamp(item.deadline) }}
          <div class="gap">缺少 {{ item.missing.join('、') }}</div>
          <DeliveryReceipts v-if="item.receipt" :path="path" :store="item.store" :job="item.receipt"
                            @expired="emit('expired')"/>
        </div>
        <button class="switch" :disabled="busy || disabled"
                @click="emit('supplement',item,$event.currentTarget as HTMLElement)">去补传</button>
      </div>
      <header v-if="page || result.more">
        <button class="switch" :disabled="busy || !page" @click="load(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="busy || !result.more" @click="load(page+1)">下一页</button>
      </header>
    </template>
  </section>
</template>

<style scoped>
form { display:grid; width:100%; grid-template-columns:repeat(auto-fit,minmax(min(145px,100%),1fr)); gap:10px; align-items:end; margin:14px 0 }
label,form button { margin:0; min-width:0 }
input,select,form button { display:block; width:100%; height:44px; font:inherit; padding:8px; border-radius:8px }
input,select { border:1px solid #c9cddd; background:white; margin-top:6px }
.task { display:grid; grid-template-columns:1fr 1fr auto; gap:12px; align-items:start; padding:12px 0; line-height:1.6; overflow-wrap:anywhere; border-top:1px solid #e2e5f0 }
@media(max-width:760px) { .task { grid-template-columns:1fr; gap:6px } }
</style>
