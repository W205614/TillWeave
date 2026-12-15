<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { request, RequestError } from './api'

type Metric = { name:string; unit:string; formula:string; source:string; dimensions:string; limits:string }
type Directory = { definition:number; zone:string; metrics:Metric[] }
const { company, definition } = defineProps<{ company:string; definition:number }>()
const emit = defineEmits<{ expired: []; close: [] }>()
const dialog = ref<HTMLDialogElement>()
const directory = ref<Directory>()
const search = ref('')
const error = ref('')
const controller = new AbortController()
const visible = computed(() => directory.value?.metrics.filter(m =>
  [m.name,m.formula,m.source,m.dimensions].some(v => v.includes(search.value.trim()))))

onMounted(async () => {
  dialog.value?.showModal()
  try {
    const data = await request<Directory>(`companies/${company}/metrics`,{signal:controller.signal})
    if (data.definition !== definition) error.value = '指标口径已更新，请返回总览重新查询'
    else directory.value = data
  } catch (e) {
    if (controller.signal.aborted) return
    if (e instanceof RequestError && [401,403].includes(e.status)) emit('expired')
    else error.value = '暂时无法获取口径，请关闭后重试'
  }
})
onUnmounted(() => controller.abort())
</script>

<template>
  <dialog ref="dialog" aria-labelledby="guide" @close="emit('close')">
    <div class="head">
      <header>
        <h2 id="guide">指标中心</h2>
        <button class="switch" @click="dialog?.close()">返回总览</button>
      </header>
      <input autofocus type="search" v-model="search" placeholder="搜索指标、来源或维度" aria-label="查找指标">
      <small v-if="directory">口径 v{{ directory.definition }} · {{ directory.zone }} · 含开始时刻，不含结束时刻</small>
    </div>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-else-if="!directory">读取中…</p>
    <p v-else-if="!visible?.length">没有匹配的指标，请换个关键词。</p>
    <details v-for="m in visible" :key="m.name">
      <summary>{{ m.name }} <small>{{ m.unit }}</small></summary>
      <strong>{{ m.formula }}</strong>
      <dl>
        <dt>来源与时间</dt><dd>{{ m.source }}</dd>
        <dt>维度</dt><dd>{{ m.dimensions }}</dd>
        <dt>适用条件</dt><dd>{{ m.limits }}</dd>
      </dl>
    </details>
  </dialog>
</template>

<style scoped>
dialog { border:0; border-radius:14px; width:min(680px,95vw); max-width:100vw; height:min(760px,92dvh);
  padding:0 22px 22px; color:#191d31; overscroll-behavior:contain }
dialog::backdrop { background:#171b316e }
.head { position:sticky; top:0; background:white; padding:20px 0 14px }
input { margin:16px 0 12px }
details { border-top:1px solid #e4e6ee; color:inherit; font-size:15px }
summary { padding:16px 0; font-weight:600 }
small { margin-left:6px }
strong { color:#403dcc }
dl { display:grid; grid-template-columns:82px 1fr; gap:8px; margin-bottom:20px }
dt { color:#60677d }
dd { margin:0 }
@media(max-width:540px) { dialog { padding:0 14px 16px } }
</style>
