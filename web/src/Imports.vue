<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { post, request, RequestError, type Scope } from './api'
import { interval, preview, type Gap, type WindowFields } from './uploadPreview'
import { datasets, stamp } from './report'
import PendingDeliveries from './PendingDeliveries.vue'
import DeliveryReceipts from './DeliveryReceipts.vue'

const { scope } = defineProps<{ scope: Scope }>()
const emit = defineEmits<{ expired: [] }>()
const path = 'companies/'+scope.company+'/uploads'
const states: Record<string,string> = {
  queued:'排队中', running:'校验与发布中', waiting:'当次缺片', succeeded:'发布完成',
  rejected:'质检未通过', failed:'处理失败'
}
const reasons: Record<string,string> = {
  'window not ended':'受理时段尚未结束，请在结束后重新导出并提交',
  'header':'列名或顺序不正确', 'amount mismatch':'金额与清单不符', 'row count':'行数不符',
  'amount_fen':'金额必须按整数分填写', 'unknown SKU':'商品编码不存在',
  'store not authorized':'清单与所选门店不符', 'unlisted file':'文件未在清单内声明',
  'content conflict':'文件内容与已有分片冲突', 'revision conflict':'清单修订号冲突',
  'outside window':'事件超出营业窗口', 'invalid JSON':'清单不是有效 JSON',
  'authorization or input changed':'授权或输入已变化，请核对范围后重试',
  'processing failure':'服务处理失败，请联系管理员'
}
type Outcome = Partial<WindowFields> & { file?: string; row?: number; reason?: string; batch?: string; revision?: number
  deadline?: string; missing?: string[]; late?: boolean; delivery?: string; version?: string }
type Job = { id: string; store: string; state: string; created: string; result: Outcome | null }
type Ticket = { id: string; duplicate: boolean }
const selected = ref(scope.stores[0]?.id)
const store = computed(() => scope.stores.find(s => s.id === selected.value))
const jobs = ref<Job[]>([])
const more = ref(false)
const page = ref(0)
const input = ref<HTMLInputElement>()
const sending = ref(false)
const reading = ref(false)
const summary = ref<Awaited<ReturnType<typeof preview>>>()
const board = ref<InstanceType<typeof PendingDeliveries>>()
const target = ref<Gap>()
let origin:HTMLElement
const mismatch = computed(() => {
  const item = target.value
  const data = summary.value
  if (!data || !item) return ''
  if (data.window.source!==item.source || data.batch!==item.batch || data.revision!==item.revision) {
    return '来源、批次或修订与待补清单不符，请选择原清单'
  }
  return Array.from(input.value!.files!).some(file=>item.missing.includes(file.name))
    ? '' : '请至少选择一份待补分片'
})
const copyNote = ref<{id:string; text:string}>()
const loading = ref(false)
const message = ref('')
const error = ref('')
let timer: number
let pending: AbortController | undefined
let mounted = true

const templates = computed(() => {
  const csv = {
    'payment-1.csv':'order_id,payment_id,paid_at,amount_fen',
    'line-1.csv':'order_id,line_id,sku,quantity,amount_fen',
    'refund-1.csv':'order_id,refund_id,refunded_at,amount_fen',
    'inventory-1.csv':'sku,changed_at,available'
  }
  const manifest = {
    store:store.value?.code, source:'example', batch:'example-1', revision:1,
    start:'2026-12-08T18:00:00+08:00', end:'2026-12-08T20:00:00+08:00',
    deadline:'2026-12-08T20:15:00+08:00',
    files:Object.keys(csv).map(file => ({file,rows:0,amount_fen:file.startsWith('inventory') ? null : 0}))
  }
  return { 'manifest.json':JSON.stringify(manifest,null,2), ...csv }
})

function failed(e: unknown) {
  if (e instanceof RequestError) {
    if ([401,403,404].includes(e.status)) return emit('expired')
    if (e.status===400) return error.value = '请检查文件名、数量和大小，必须包含 manifest.json'
    if (e.status===413) return error.value = '文件过大，请分批上传'
    if (e.status===429) return error.value = '企业队列已满，请稍后重试'
  }
  error.value = '暂时无法确认任务状态，请刷新记录后再试'
}

async function refresh(next=page.value,updateBoard=true) {
  if (!selected.value || !mounted) return
  clearTimeout(timer)
  pending?.abort()
  const controller = pending = new AbortController()
  loading.value = true
  try {
    const data = await request<{jobs: Job[]; more:boolean}>(path+'?store='+selected.value+'&page='+next,
      { signal:controller.signal })
    if (controller.signal.aborted) return
    jobs.value = data.jobs
    page.value = next
    more.value = data.more
    if (data.jobs.some(j => j.state==='queued' || j.state==='running')) {
      timer = window.setTimeout(() => refresh(),2000)
    } else if (updateBoard) board.value?.refresh()
  } catch (e) {
    if (!controller.signal.aborted) failed(e)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}

async function inspect() {
  summary.value = undefined
  error.value = message.value = ''
  const files = Array.from(input.value?.files ?? [])
  if (!files.length) return
  reading.value = true
  try {
    summary.value = await preview(files)
  } catch (e) {
    error.value = e instanceof SyntaxError ? '清单不是有效 JSON' :
      e instanceof Error ? e.message : '无法读取文件，请重新选择'
  } finally {
    reading.value = false
  }
}

function conditions(result:Outcome) {
  const {store,source,start,end} = result
  if (!store || !source || !start || !end) return ''
  return '门店 '+store+' · 来源 '+source+' · '+interval({store,source,start,end})+'（北京时间）'
}

async function copy(id:string, result:Outcome) {
  try {
    await navigator.clipboard.writeText(conditions(result))
    copyNote.value = {id,text:'已复制'}
  } catch {
    copyNote.value = {id,text:'无法访问剪贴板，请手动复制上方条件'}
  }
}

function supplement(item:Gap,button:HTMLElement) {
  origin = button
  target.value = item
  selected.value = item.store
  switchStore()
  input.value?.focus()
}

async function cancel() {
  target.value = undefined
  switchStore()
  await nextTick()
  origin.focus()
}

function switchStore() {
  summary.value = copyNote.value = undefined
  jobs.value = []
  message.value = error.value = ''
  if (input.value) input.value.value = ''
  refresh(0,false)
}

async function send() {
  const files = input.value?.files
  if (!files?.length || !store.value || summary.value?.window.store!==store.value.code || mismatch.value || sending.value) return
  error.value = message.value = ''
  const form = new FormData()
  for (const file of files) form.append('files',file)
  sending.value = true
  try {
    const ticket = await post<Ticket>(path+'/'+store.value.id,form)
    if (!mounted) return
    message.value = (ticket.duplicate ? '内容重复，已复用任务 ' : '已受理，请查看处理结果 ')+ticket.id
    if (input.value) input.value.value = ''
    summary.value = target.value = undefined
    await refresh(0)
  } catch (e) {
    if (mounted) failed(e)
  } finally {
    sending.value = false
  }
}

onMounted(() => refresh(0,false))
onUnmounted(() => {
  mounted = false
  clearTimeout(timer)
  pending?.abort()
})
</script>

<template>
  <div class="overview">
    <h2>数据导入</h2>
    <p v-if="!store">暂无授权门店</p>
    <template v-else>
      <PendingDeliveries ref="board" :scope="scope" :path="path" :disabled="sending || reading || !!target"
                         @supplement="supplement" @expired="emit('expired')"/>
      <form class="panel import" @submit.prevent="send">
        <label>导入门店
          <select v-model="selected" :disabled="sending || reading || !!target" @change="switchStore">
            <option v-for="s in scope.stores" :key="s.id" :value="s.id">{{ s.name }} · {{ s.code }}</option>
          </select>
        </label>
        <div class="target" v-if="target">
          <b>补传 {{ target.source }} · {{ target.batch }} · 修订 {{ target.revision }}</b>
          <div>沿用原清单，缺少 {{ target.missing.join('、') }}</div>
          <button type="button" :disabled="sending || reading" @click="cancel">取消补传并返回</button>
        </div>
        <details v-else>
          <summary>下载空白模板与填写说明</summary>
          <p>时段结束后再导出终稿。修改批次号、来源、修订号和北京时间窗口。文件名须与清单一致，填写行数及金额合计（分）。零笔也要提交仅含表头的文件。未接入的库存请从清单移除。</p>
          <a v-for="(content,name) in templates" :key="name" :download="name"
             :href="'data:text/plain;charset=utf-8,'+encodeURIComponent(content+'\n')">{{ name }}</a>
        </details>
        <label>选择清单和分片
          <input type="file" multiple accept=".json,.csv" required ref="input" :disabled="sending || reading" @change="inspect">
        </label>
        <small>每次选择 manifest.json 和最多 8 个 UTF-8 CSV 文件。清单限 64 KiB，整批 CSV 共 16 MiB、10 万行。补传时沿用原清单。</small>
        <p v-if="reading">正在核对本地文件…</p>
        <div v-if="summary" class="preview" role="region" aria-label="提交前核对">
          <b>{{ summary.window.store }} · {{ summary.window.source }}</b>
          <div>{{ interval(summary.window) }}（北京时间）</div>
          <p role="alert" v-if="summary.window.store!==store.code">清单门店与选择不符，请重新选择。</p>
          <p v-else-if="mismatch" role="alert">{{ mismatch }}</p>
          <div v-for="part in summary.parts" :key="part.name" class="part">
            <b>{{ part.name }}</b>
            <span :class="{gap:part.actual!==part.control}">文件 {{ part.actual }}</span>
            <span>清单 {{ part.control }}</span>
          </div>
          <small>仅核对本次选择，金额未入账。请使用源端独立控制数，提交后以服务端质检为准。</small>
        </div>
        <button :disabled="sending || !!mismatch || summary?.window.store!==store.code">{{ sending ? '上传中…' : '提交导入' }}</button>
      </form>
      <p role="alert" v-if="error">{{ error }}</p>
      <p role="status" v-if="message">{{ message }}</p>
      <header>
        <h3>批次记录</h3>
        <button class="switch" :disabled="loading" @click="error=''; refresh()">刷新</button>
      </header>
      <p v-if="!jobs.length">{{ loading ? '加载中…' : '暂无上传记录' }}</p>
      <article class="panel" v-for="job in jobs" :key="job.id">
        <header><b>{{ job.store }} · {{ states[job.state] }}</b><small>{{ stamp(job.created) }}</small></header>
        <template v-if="job.result">
          <div v-if="job.result.batch">{{ job.result.batch }} · 修订 {{ job.result.revision }}
            <span v-if="job.result.late" class="gap"> · 超过截止时间</span>
          </div>
          <div v-if="conditions(job.result)" class="handoff">
            <div>{{ conditions(job.result) }}</div>
            <button class="switch" @click="copy(job.id,job.result)">复制查询条件</button>
            <small v-if="copyNote?.id===job.id" aria-live="polite">{{ copyNote.text }}</small>
          </div>
          <div v-if="job.result.missing?.length" class="gap">缺少 {{ job.result.missing.join('、') }}</div>
          <div v-if="job.result.reason" class="loss">
            <div v-if="job.state==='rejected' && job.result.file">
              {{ datasets[job.result.file.split('-')[0] as keyof typeof datasets] || '清单' }}校验失败，本次未入账
              <small v-if="job.result.deadline"> · 交付截止 {{ stamp(job.result.deadline) }}</small>
            </div>
            {{ job.result.file }} <span v-if="job.result.row">第 {{ job.result.row }} 行</span>
            {{ reasons[job.result.reason] || job.result.reason }}
          </div>
          <DeliveryReceipts v-if="job.result.delivery" :path="path" :job="job" :store="store.id"
                            @expired="emit('expired')"/>
        </template>
        <details>
          <summary>任务与版本</summary>
          任务 {{ job.id }}
          <div v-if="job.result?.delivery">交付 {{ job.result.delivery }} · 指标版本 {{ job.result.version }}</div>
        </details>
      </article>
      <header v-if="page || more">
        <button class="switch" :disabled="loading || !page" @click="refresh(page-1)">上一页</button>
        第 {{ page+1 }} 页
        <button class="switch" :disabled="loading || !more" @click="refresh(page+1)">下一页</button>
      </header>
    </template>
  </div>
</template>

<style scoped>
.import { width:100%; margin-top:16px }
.import label { margin-top:0 }
.import input,select { font:inherit; width:100%; margin:8px 0; padding:10px; border-radius:8px; border:1px solid #ccd1dc }
.import input { padding:14px; background:#f6f7ff; border:1px dashed #8684ca }
.target { overflow-wrap:anywhere; margin-bottom:12px }
.import button { margin-top:16px; max-width:260px; display:block }
.import details { margin:8px 0 16px }
.import a { display:inline-block; padding:10px 14px 10px 0; color:#403dcc }
.import p,[role=status] { margin:6px 0; color:#403dcc }
.preview { margin-top:14px; font-variant-numeric:tabular-nums }
.preview small { display:block; margin-top:10px }
.preview p[role=alert] { color:#ac332e }
.part { display:grid; grid-template-columns:1fr 1fr 1fr; gap:4px; padding:10px 0; border-bottom:1px solid #e2e5f0; font-size:14px }
.handoff button { margin:8px 10px 0 0 }
@media(max-width:980px) { .part { grid-template-columns:1fr } }
article div { margin-top:8px }
article details { margin-top:6px }
</style>
