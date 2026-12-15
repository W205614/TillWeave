<script setup lang="ts">
import { onMounted, onUnmounted, ref, shallowRef, watch } from 'vue'
import { request, RequestError, type Store } from './api'
import { lostAccess, windowLabel, type Published, type WindowDirectory } from './report'

const props = defineProps<{ company:string; stores:Store[]; day:string; store:string }>()
const emit = defineEmits<{ close:[]; expired:[]; choose:[item:Published,store:string] }>()
const dialog = ref<HTMLDialogElement>()
const day = ref(props.day)
const store = ref(props.store)
const search = ref('')
const page = ref(0)
const data = shallowRef<WindowDirectory>()
const error = ref('')
const busy = ref(false)
const controller = new AbortController()

async function load(index=0) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  const query = new URLSearchParams({ q:search.value, page:String(index) })
  if (store.value) query.set('store',store.value)
  if (day.value) query.set('day',day.value)
  try {
    const result = await request<WindowDirectory>(`companies/${props.company}/overview/windows?${query}`,
      {signal:controller.signal})
    if (lostAccess(props.stores,result.authorized)) return emit('expired')
    data.value = result
    page.value = index
    dialog.value?.scrollTo(0,0)
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403,404].includes(e.status)) return emit('expired')
    error.value = e instanceof RequestError && e.status===400
      ? '请检查日期和来源关键字' : '暂时无法读取发布记录，请重试'
  } finally { busy.value = false }
}
watch([day,store,search],()=>{ data.value = undefined })
onMounted(() => { dialog.value?.showModal(); load() })
onUnmounted(() => controller.abort())
</script>

<template>
  <dialog ref="dialog" aria-labelledby="published" @close="emit('close')">
    <header>
      <h2 id="published">选择已发布时段</h2>
      <button class="switch" @click="dialog?.close()">返回总览</button>
    </header>
    <form class="controls expanded" @submit.prevent="load()">
      <label>营业日<input v-model="day" type="date" :disabled="busy"></label>
      <label>门店<select v-model="store" :disabled="busy">
        <option value="">全部授权门店</option>
        <option v-for="s in stores" :key="s.id" :value="s.id">{{ s.name }}</option>
      </select></label>
      <label>来源关键字<input v-model.trim="search" :disabled="busy" pattern="[A-Za-z0-9_\-]{1,80}" maxlength="80" placeholder="全部来源"></label>
      <button :disabled="busy">查找时段</button>
    </form>
    <button class="history" :disabled="busy" @click="day=''; load()">查全部日期</button>
    <small>北京时间 · 发布后仍需核对缺口</small>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="busy" role="status">正在读取发布记录…</p>
    <template v-else-if="data">
      <p v-if="!data.windows.length">未找到匹配时段，可查全部日期，或返回总览手动输入来源与起止时间查询。</p>
      <button class="option" v-for="item in data.windows"
              :key="[item.source,item.day,item.start,item.end].join('/')"
              @click="emit('choose',item,store)">
        <b>{{ item.source }}</b>
        <span>{{ item.day }} · {{ windowLabel(item) }}</span>
        <small>已发布 {{ item.stores }} 家</small>
      </button>
      <footer v-if="page || data.more">
        <button class="switch" :disabled="!page" @click="load(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="!data.more" @click="load(page+1)">下一页</button>
      </footer>
    </template>
  </dialog>
</template>

<style scoped>
dialog { border:0; border-radius:14px; width:min(760px,95vw); max-height:90dvh; padding:20px;
  color:#191d31; overscroll-behavior:contain; background:white }
dialog::backdrop { background:#171b316e }
.history { color:#403dcc; background:none; padding:14px 12px 14px 0 }
.option { display:flex; gap:8px 16px; align-items:center; width:100%; padding:14px;
  margin-top:8px; background:#f5f6fb; text-align:left; color:#191d31; flex-wrap:wrap; font-weight:400 }
.option:hover { background:#ebeaff }
.option b { color:#403dcc; margin-right:auto; overflow-wrap:anywhere }
footer { padding:16px 0 0; display:flex; flex-direction:row; justify-content:space-between; align-items:center }
@media(max-width:540px) {
  dialog { padding:14px }
  .option span { order:1; width:100% }
}
</style>
